package com.barofarm.ai.search.service;

import com.barofarm.ai.common.llm.LlmCallKind;
import com.barofarm.ai.common.llm.LlmGateway;
import com.barofarm.ai.ingredient.prompt.IngredientPrompts;
import com.barofarm.ai.ingredient.service.IngredientNames;
import com.barofarm.ai.search.document.ProductDocument;
import com.barofarm.ai.search.document.ProductDocument.IngredientNormalization;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.elasticsearch.core.ElasticsearchOperations;
import org.springframework.data.elasticsearch.core.query.ScriptType;
import org.springframework.data.elasticsearch.core.query.UpdateQuery;
import org.springframework.data.elasticsearch.core.query.UpdateResponse;
import org.springframework.stereotype.Service;

/** 상품명과 카테고리에서 레시피 재료명을 추출해 검색 문서에 추가한다. */
@Service
public class ProductIngredientIndexer {
    private static final Logger LOG = LoggerFactory.getLogger(ProductIngredientIndexer.class);
    private static final int MODEL_BATCH_SIZE = 16;

    private final ElasticsearchOperations operations;
    private final LlmGateway gateway;
    private final ObjectMapper json;
    private final MeterRegistry meters;

    public ProductIngredientIndexer(ElasticsearchOperations operations, LlmGateway gateway, ObjectMapper json,
                                    MeterRegistry meters) {
        this.operations = operations;
        this.gateway = gateway;
        this.json = json;
        this.meters = meters;
    }

    public record Extracted(String id, String key, String evidence) { }
    public record Batch(List<Extracted> items) { }

    /** 같은 상품을 여러 번 저장했다면 마지막에 저장한 판매명과 분류로만 재료명을 추출한다. */
    public void enrich(List<ProductDocument> products) {
        var latestById = new LinkedHashMap<UUID, ProductDocument>();
        for (var product : products) {
            latestById.put(product.getProductId(), product);
        }

        var pending = new ArrayList<ProductDocument>();
        for (var product : latestById.values()) {
            if (product.getIngredientNormalization() != null) {
                count("reused", 1);
            } else if (needsExtraction(product)) {
                pending.add(product);
            } else {
                count("missing_input", 1);
            }
        }
        for (int start = 0; start < pending.size(); start += MODEL_BATCH_SIZE) {
            int end = Math.min(start + MODEL_BATCH_SIZE, pending.size());
            enrichBatch(pending.subList(start, end));
        }
    }

    private boolean needsExtraction(ProductDocument product) {
        String name = product.getProductName();
        String category = product.getProductCategoryName();
        return name != null && !name.isBlank()
            && category != null && !category.isBlank();
    }

    private void enrichBatch(List<ProductDocument> products) {
        // 모델이 답변 순서를 바꿔도 원래 상품을 찾을 수 있도록 요청마다 상품에 순번을 붙인다.
        var productsByNumber = new LinkedHashMap<String, ProductDocument>();
        var inputs = new ArrayList<Map<String, String>>();
        for (int i = 0; i < products.size(); i++) {
            String number = Integer.toString(i);
            var product = products.get(i);
            productsByNumber.put(number, product);
            inputs.add(Map.of("id", number, "판매명", product.getProductName(), "분류", product.getProductCategoryName()));
        }

        String prompt = IngredientPrompts.EXTRACT_NAMES + "\n" + IngredientPrompts.EXTRACT_PRODUCT
            + json.valueToTree(inputs);
        var answer = gateway.call(LlmCallKind.BATCH, prompt, Batch.class);
        if (answer.isEmpty()) {
            count("no_response", products.size());
            return;
        }
        List<Extracted> items = answer.get().items();
        if (!hasOneAnswerPerProduct(productsByNumber, items)) {
            count("invalid_index", products.size());
            return;
        }
        for (Extracted item : items) {
            count(saveAnswer(productsByNumber.get(item.id()), item), 1);
        }
    }

    /** 순번이 빠지거나 겹치면 상품과 답변을 잘못 연결할 수 있어 이번 요청의 답변을 모두 버린다. */
    private boolean hasOneAnswerPerProduct(Map<String, ProductDocument> productsByNumber, List<Extracted> items) {
        if (items == null || items.size() != productsByNumber.size()) {
            return false;
        }
        var unanswered = new HashSet<>(productsByNumber.keySet());
        for (Extracted item : items) {
            if (item == null || !unanswered.remove(item.id())) {
                return false;
            }
        }
        return true;
    }

    private void count(String outcome, int products) {
        meters.counter("baro.product.ingredient", "outcome", outcome).increment(products);
    }

    private String saveAnswer(ProductDocument product, Extracted item) {
        if (!hasValidEvidence(item, product.getProductName())) {
            return "invalid_quote";
        }
        try {
            String name = IngredientNames.name(item.key());
            if (!name.isEmpty()
                && IngredientNames.accepts(name, product.getProductName(), product.getProductCategoryName())) {
                return saveIfCurrent(product, new Extracted(item.id(), name, item.evidence()));
            } else {
                // 재료명을 찾지 못한 경우도 기록해 가격만 바뀔 때 모델에 다시 묻지 않는다.
                return saveIfCurrent(product, new Extracted(item.id(), "", ""));
            }
        } catch (RuntimeException failure) {
            // 한 상품의 저장 실패로 나머지 상품의 답변까지 잃지 않도록 계속 처리한다.
            LOG.warn("상품 재료 색인 보류 productId={}", product.getProductId(), failure);
            return "save_failed";
        }
    }

    private boolean hasValidEvidence(Extracted item, String productName) {
        String name = item.key();
        String quote = item.evidence();
        if (name == null || quote == null || !name.equals(name.strip())) {
            return false;
        }
        if (name.isEmpty()) {
            return quote.isEmpty();
        }
        return !quote.isBlank() && productName.contains(quote);
    }

    /** 모델 응답을 기다리는 사이 상품명이나 분류가 바뀌면 이전 상품 정보로 추출한 재료명을 저장하지 않는다. */
    private String saveIfCurrent(ProductDocument product, Extracted result) {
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
        var response = operations.update(query, operations.getIndexCoordinatesFor(ProductDocument.class));
        if (response.getResult() == UpdateResponse.Result.NOOP) {
            return "product_changed";
        }
        if (response.getResult() != UpdateResponse.Result.UPDATED) {
            return "save_failed";
        }
        return result.key().isEmpty() ? "unidentified" : "saved";
    }
}
