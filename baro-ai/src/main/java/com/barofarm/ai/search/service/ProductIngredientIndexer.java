package com.barofarm.ai.search.service;

import com.barofarm.ai.common.llm.LlmCallKind;
import com.barofarm.ai.common.llm.LlmGateway;
import com.barofarm.ai.ingredient.prompt.IngredientPrompts;
import com.barofarm.ai.ingredient.service.IngredientNames;
import com.barofarm.ai.search.document.ProductDocument;
import com.barofarm.ai.search.document.ProductDocument.IngredientNormalization;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.elasticsearch.core.ElasticsearchOperations;
import org.springframework.data.elasticsearch.core.query.ScriptType;
import org.springframework.data.elasticsearch.core.query.UpdateQuery;
import org.springframework.stereotype.Service;

/** 상품을 먼저 게시하고, 같은 판매명과 분류를 가리키는 문서에만 추출 결과를 붙인다. */
@Service
public class ProductIngredientIndexer {
    private static final Logger LOG = LoggerFactory.getLogger(ProductIngredientIndexer.class);
    private final ElasticsearchOperations operations;
    private final LlmGateway gateway;
    private final ObjectMapper json;

    public ProductIngredientIndexer(ElasticsearchOperations operations, LlmGateway gateway, ObjectMapper json) {
        this.operations = operations;
        this.gateway = gateway;
        this.json = json;
    }

    public record Extracted(String id, String key, String evidence) { }
    public record Batch(List<Extracted> items) { }

    public void enrich(List<ProductDocument> products) {
        var pending = new LinkedHashMap<UUID, ProductDocument>();
        for (var product : products) {
            pending.put(product.getProductId(), product);
        }
        var inputs = pending.values().stream().filter(p -> p.getIngredientNormalization() == null)
            .filter(p -> p.getProductName() != null && !p.getProductName().isBlank()
                && p.getProductCategoryName() != null && !p.getProductCategoryName().isBlank()).toList();
        for (int i = 0; i < inputs.size(); i += 16) {
            enrichBatch(inputs.subList(i, Math.min(i + 16, inputs.size())));
        }
    }

    private void enrichBatch(List<ProductDocument> products) {
        // 모델에는 묶음 안의 순번만 보내고 상품 ID는 로컬에서 대조한다.
        var batch = new LinkedHashMap<String, ProductDocument>();
        for (int i = 0; i < products.size(); i++) {
            batch.put(Integer.toString(i), products.get(i));
        }
        var inputs = batch.entrySet().stream().map(row -> Map.of("id", row.getKey(),
            "판매명", row.getValue().getProductName(), "분류", row.getValue().getProductCategoryName())).toList();
        String prompt = IngredientPrompts.EXTRACT_NAMES + "\n" + IngredientPrompts.EXTRACT_PRODUCT
            + json.valueToTree(inputs);
        gateway.call(LlmCallKind.BATCH, prompt, Batch.class).ifPresent(answer -> {
            if (answer.items() == null || answer.items().size() != batch.size()
                || answer.items().stream()
                .filter(Objects::nonNull).map(Extracted::id).distinct()
                    .filter(batch::containsKey).count() != batch.size()) {
                return;
            }
            for (var value : answer.items()) {
                var product = batch.get(value.id());
                if (value.key() != null && value.evidence() != null
                    && value.key().equals(value.key().strip())
                    && (value.key().isEmpty() ? value.evidence().isEmpty()
                    : !value.evidence().isBlank() && product.getProductName().contains(value.evidence()))) {
                    try {
                        String key = IngredientNames.name(value.key());
                        boolean usable = !key.isEmpty() && IngredientNames.accepts(key, product.getProductName(),
                            product.getProductCategoryName());
                        saveIfCurrent(product, new Extracted(value.id(), usable ? key : "",
                            usable ? value.evidence() : ""));
                    } catch (RuntimeException failure) {
                        LOG.warn("상품 재료 색인 보류 productId={}", product.getProductId(), failure);
                    }
                }
            }
        });
    }

    private void saveIfCurrent(ProductDocument product, Extracted result) {
        var fields = new HashMap<String, Object>();
        fields.put("name", product.getProductName());
        fields.put("category", product.getProductCategoryName());
        fields.put("code", product.getProductCategoryCode());
        fields.put("value", Map.of("version", IngredientNormalization.VERSION,
            "key", result.key(), "evidence", result.evidence(),
            "form", result.key().isEmpty() ? "UNKNOWN" : IngredientNames.form(result.key())));
        var query = UpdateQuery.builder(product.getProductId().toString())
            .withScriptType(ScriptType.INLINE).withLang("painless").withScript("""
                if (ctx._source.productName == params.name
                    && ctx._source.productCategoryName == params.category
                    && ctx._source.productCategoryCode == params.code) {
                    ctx._source.ingredientNormalization = params.value;
                    if (params.value.key.isEmpty()) {
                        ctx._source.remove('normalizedIngredientName');
                    } else {
                        ctx._source.normalizedIngredientName = params.value.key;
                    }
                } else { ctx.op = 'none'; }
                """).withParams(fields).build();
        operations.update(query, operations.getIndexCoordinatesFor(ProductDocument.class));
    }
}
