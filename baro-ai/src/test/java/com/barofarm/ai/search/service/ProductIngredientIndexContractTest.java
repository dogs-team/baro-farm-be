package com.barofarm.ai.search.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.barofarm.ai.common.llm.LlmGateway;
import com.barofarm.ai.search.document.ProductDocument;
import com.barofarm.ai.search.dto.ProductIndexRequest;
import com.barofarm.ai.search.repository.ProductSearchRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.data.elasticsearch.core.ElasticsearchOperations;
import org.springframework.data.elasticsearch.core.convert.ElasticsearchCustomConversions;
import org.springframework.data.elasticsearch.core.convert.MappingElasticsearchConverter;
import org.springframework.data.elasticsearch.core.document.Document;
import org.springframework.data.elasticsearch.core.mapping.IndexCoordinates;
import org.springframework.data.elasticsearch.core.mapping.SimpleElasticsearchMappingContext;
import org.springframework.data.elasticsearch.core.query.UpdateQuery;

/** 재색인 후 상품 문서에 재료명과 판매명에서 찾은 근거가 함께 남는 조건을 확인한다. */
class ProductIngredientIndexContractTest {
    private static final String LISTING = "손질 꽁치 3마리";
    private static final Map<String, String> EVIDENCE = Map.of(
        "version", ProductDocument.IngredientNormalization.VERSION, "key", "꽁치", "evidence", "꽁치", "form", "INGREDIENT");
    private final UUID sku = UUID.randomUUID();
    private ProductIndexService index;
    private MappingElasticsearchConverter converter;

    @BeforeEach
    void indexPreviouslyNormalizedSaury() {
        var mapping = new SimpleElasticsearchMappingContext();
        mapping.setSimpleTypeHolder(new ElasticsearchCustomConversions(List.of()).getSimpleTypeHolder());
        converter = new MappingElasticsearchConverter(mapping);
        converter.afterPropertiesSet();

        var previous = Document.create();
        previous.put("productId", sku.toString());
        previous.put("productName", LISTING);
        previous.put("productCategoryCode", "FISH");
        previous.put("productCategoryName", "생선");
        previous.put("productCategoryPathCodes", List.of("FOOD", "FISH"));
        previous.put("productShelfCode", "FISH");
        previous.put("categoryResolved", true);
        previous.put("recipeIngredientName", "생선");
        previous.put("price", 1000L);
        previous.put("normalizedIngredientName", "꽁치");
        previous.put("ingredientNormalization", EVIDENCE);

        var repository = mock(ProductSearchRepository.class);
        when(repository.findAllById(anyList())).thenReturn(List.of(converter.read(ProductDocument.class, previous)));
        when(repository.saveAll(anyList())).thenAnswer(invocation -> invocation.getArgument(0));
        index = new ProductIndexService(repository, mock(ProductIngredientIndexer.class));
    }

    @Test
    @DisplayName("가격만 바꾸면 새 가격과 기존 꽁치 검색명·근거가 함께 저장된다")
    void priceChangeKeepsSearchNameAndEvidence() {
        Document stored = update(LISTING, "FISH", "생선");
        assertThat(stored).containsEntry("price", 2100L)
            .containsEntry("normalizedIngredientName", "꽁치")
            .containsEntry("ingredientNormalization", EVIDENCE);
    }

    @Test
    @DisplayName("같은 매대에서 판매명을 고등어로 바꾸면 이전 꽁치 검색명·근거가 사라진다")
    void renamedProductDropsOldSearchNameAndEvidence() {
        Document stored = update("고등어 2마리", "FISH", "생선");
        assertThat(stored.get("normalizedIngredientName")).isNull();
        assertThat(stored.get("ingredientNormalization")).isNull();
    }

    @Test
    @DisplayName("판매명이 그대로여도 매대가 바뀌면 재추출 전까지 이전 검색명·근거가 사라진다")
    void categoryChangeDropsOldSearchNameAndEvidence() {
        Document stored = update(LISTING, "PROCESSED", "가공식품");
        assertThat(stored.get("normalizedIngredientName")).isNull();
        assertThat(stored.get("ingredientNormalization")).isNull();
    }

    @Test
    @DisplayName("모델이 같은 순번에 두 번 답하면 두 상품 모두 재료명을 저장하지 않는다")
    void duplicateNumberRejectsWholeBatch() {
        var updates = extractIngredients("""
            {"items":[{"id":"0","key":"꽁치","evidence":"꽁치"},
                      {"id":"0","key":"","evidence":""}]}
            """);

        assertThat(updates).isEmpty();
    }

    @Test
    @DisplayName("모델이 순서를 바꿔 답해도 판매명에 없는 문구를 인용한 상품만 건너뛴다")
    void invalidQuoteSkipsOnlyItsProduct() {
        var updates = extractIngredients("""
            {"items":[{"id":"1","key":"꽁치","evidence":"꽁치"},
                      {"id":"0","key":"","evidence":""}]}
            """);

        assertThat(updates).containsOnlyKeys(sku.toString());
        assertThat(updates.get(sku.toString())).isEqualTo(Map.of(
            "version", ProductDocument.IngredientNormalization.VERSION, "key", "", "evidence", "", "form", "UNKNOWN"));
    }

    private Map<String, Object> extractIngredients(String answer) {
        var response = new ChatResponse(List.of(new Generation(new AssistantMessage(answer))));
        var client = ChatClient.create(prompt -> response);
        var gateway = new LlmGateway(client, mock(ChatClient.class), new SimpleMeterRegistry());
        var operations = mock(ElasticsearchOperations.class);
        var coordinates = IndexCoordinates.of("products");
        when(operations.getIndexCoordinatesFor(ProductDocument.class)).thenReturn(coordinates);
        var updates = new HashMap<String, Object>();
        when(operations.update(any(UpdateQuery.class), eq(coordinates))).thenAnswer(invocation -> {
            UpdateQuery query = invocation.getArgument(0);
            updates.put(query.getId(), query.getParams().get("value"));
            return null;
        });

        var indexer = new ProductIngredientIndexer(operations, gateway, new ObjectMapper());
        var saury = new ProductDocument(sku, LISTING, null, "FISH", "생선", 1000L, "ON_SALE", Instant.now(), null, null);
        var mackerel = new ProductDocument(UUID.randomUUID(), "고등어 2마리", null, "FISH", "생선",
            1000L, "ON_SALE", Instant.now(), null, null);
        indexer.enrich(List.of(saury, mackerel));
        return updates;
    }

    private Document update(String name, String shelf, String category) {
        var request = new ProductIndexRequest(sku, name, null, shelf, category, 2100L, "ON_SALE",
            Instant.parse("2026-12-07T00:00:00Z"), null, List.of("FOOD", shelf), shelf, true);
        var stored = Document.create();
        converter.write(index.indexProducts(List.of(request)).getFirst(), stored);
        return stored;
    }
}
