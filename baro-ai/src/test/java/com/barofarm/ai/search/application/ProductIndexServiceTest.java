package com.barofarm.ai.search.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.barofarm.ai.embedding.application.ProductEmbeddingService;
import com.barofarm.ai.search.application.dto.product.ProductIndexRequest;
import com.barofarm.ai.search.domain.ProductDocument;
import com.barofarm.ai.search.infrastructure.elasticsearch.ProductSearchRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.elasticsearch.core.convert.ElasticsearchCustomConversions;
import org.springframework.data.elasticsearch.core.convert.MappingElasticsearchConverter;
import org.springframework.data.elasticsearch.core.document.Document;
import org.springframework.data.elasticsearch.core.mapping.SimpleElasticsearchMappingContext;

/**
 * 묶음 색인이 임베딩 1회 · 저장 1회로 끝나는지, 벡터를 못 만든 상품도 색인에서 빠지지 않는지,
 * 그리고 **상품명이 그대로면 외부 AI를 다시 부르지 않는지**를 고정한다.
 *
 * 가격만 바뀐 도매 상품은 같은 원상품명의 벡터와 원본 수집 출처을 이어받는다.
 */
class ProductIndexServiceTest {

    private ProductSearchRepository repository;
    private ProductEmbeddingService embeddingService;
    private ProductIndexService service;

    @Test
    @DisplayName("색인 시각은 기존 밀리초 표기와 도매 원본의 초 단위 표기를 모두 읽는다")
    void readsProductDatesWithAndWithoutMilliseconds() {
        MappingElasticsearchConverter converter = documentConverter();

        Document existing = Document.create();
        existing.put("updatedAt", "2026-07-30T15:00:00.123Z");
        Document wholesale = Document.create();
        wholesale.put("updatedAt", "2026-07-31T00:00:00+09:00");

        assertThat(converter.read(ProductDocument.class, existing).getUpdatedAt())
            .isEqualTo(Instant.parse("2026-07-30T15:00:00.123Z"));
        assertThat(converter.read(ProductDocument.class, wholesale).getUpdatedAt())
            .isEqualTo(Instant.parse("2026-07-30T15:00:00Z"));
    }

    @BeforeEach
    void setUp() {
        repository = mock(ProductSearchRepository.class);
        embeddingService = mock(ProductEmbeddingService.class);
        when(repository.saveAll(anyList())).thenAnswer(inv -> inv.getArgument(0));
        when(repository.findAllById(anyList())).thenReturn(List.of());
        service = new ProductIndexService(repository, embeddingService, new SimpleMeterRegistry(), mock(ProductIngredientIndexer.class));
    }

    @Test
    @DisplayName("indexProducts — 상품 3개면 임베딩 1회 · 재료명 생성 0회 · saveAll 1회")
    void indexProducts_batchesEmbeddingAndSaves() {
        List<ProductIndexRequest> requests = List.of(request("사과"), request("배"), request("감귤"));
        when(embeddingService.embedProducts(List.of("사과", "배", "감귤")))
            .thenReturn(List.of(new float[] {1f}, new float[] {2f}, new float[] {3f}));

        List<ProductDocument> saved = service.indexProducts(requests);

        verify(embeddingService, times(1)).embedProducts(anyList());
        verify(repository, times(1)).saveAll(anyList());
        assertThat(saved).hasSize(3);
        assertThat(saved.get(1).getVector()).containsExactly(2f);
    }

    @Test
    @DisplayName("indexProducts — 벡터를 못 만든 상품은 vector=null로 색인되고 나머지는 정상이다")
    void indexProducts_keepsProductWithoutVector() {
        List<ProductIndexRequest> requests = List.of(request("사과"), request("배"));
        when(embeddingService.embedProducts(anyList())).thenReturn(Arrays.asList(new float[] {1f}, null));

        List<ProductDocument> saved = service.indexProducts(requests);

        assertThat(saved).hasSize(2);
        assertThat(saved.get(0).getVector()).containsExactly(1f);
        assertThat(saved.get(1).getVector()).isNull();
        assertThat(saved.get(1).getProductName()).isEqualTo("배");
    }

    @Test
    @DisplayName("indexProducts — 상품명이 그대로면 벡터를 재사용하며 재료명을 생성하지 않는다")
    void indexProducts_reusesEnrichmentWhenNameUnchanged() {
        UUID productId = UUID.randomUUID();
        ProductIndexRequest priceChanged =
            new ProductIndexRequest(productId, "사과", null, "AGRI_X", "과일", 2000L, "ON_SALE", Instant.now(), null);
        when(repository.findAllById(anyList())).thenReturn(List.of(
            indexed(productId, "사과", new float[] {9f}, "판매자가 남긴 사과 설명")));

        List<ProductDocument> saved = service.indexProducts(List.of(priceChanged));

        verify(embeddingService, never()).embedProducts(anyList());
        assertThat(saved.get(0).getVector()).containsExactly(9f);
        // 바뀐 값(가격)은 새 이벤트 것으로 들어간다
        assertThat(saved.get(0).getPrice()).isEqualTo(2000L);
    }

    @Test
    @DisplayName("indexProducts — 상품명이 바뀌면 새 이름으로 임베딩한다")
    void indexProducts_recomputesWhenNameChanged() {
        UUID productId = UUID.randomUUID();
        ProductIndexRequest renamed =
            new ProductIndexRequest(productId, "햇사과", null, "AGRI_X", "과일", 1000L, "ON_SALE", Instant.now(), null);
        when(repository.findAllById(anyList())).thenReturn(List.of(
            indexed(productId, "사과", new float[] {9f}, "판매자가 남긴 사과 설명")));
        when(embeddingService.embedProducts(List.of("햇사과"))).thenReturn(List.of(new float[] {1f}));

        List<ProductDocument> saved = service.indexProducts(List.of(renamed));

        verify(embeddingService, times(1)).embedProducts(List.of("햇사과"));
        assertThat(saved.get(0).getVector()).containsExactly(1f);
    }

    @Test
    @DisplayName("indexProducts — 상품명이 같으면 벡터가 없는 상품만 다시 임베딩한다")
    void indexProducts_retriesOnlyTheMissingValue() {
        UUID noVector = UUID.randomUUID();
        UUID withVector = UUID.randomUUID();
        when(repository.findAllById(anyList())).thenReturn(List.of(
            indexed(noVector, "사과", null, "판매자가 남긴 사과 설명"),
            indexed(withVector, "배", new float[] {9f}, "")));
        when(embeddingService.embedProducts(List.of("사과"))).thenReturn(List.of(new float[] {1f}));

        List<ProductDocument> saved =
            service.indexProducts(List.of(named(noVector, "사과"), named(withVector, "배")));

        // 벡터가 없던 "사과"만 임베딩을 다시 만든다 — "배"는 벡터가 있으므로 그대로 쓴다
        verify(embeddingService, times(1)).embedProducts(List.of("사과"));
        assertThat(saved.get(0).getVector()).containsExactly(1f);
        assertThat(saved.get(1).getVector()).containsExactly(9f);
    }

    @Test
    @DisplayName("indexProducts — 카테고리만 바뀌면 임베딩을 재사용하고 재료명은 비워 둔다")
    void indexProducts_reusesVectorWhenCategoryChanged() {
        UUID productId = UUID.randomUUID();
        // 임베딩은 원상품명만 사용한다.
        ProductIndexRequest recategorized = new ProductIndexRequest(
            productId, "한라봉", null, "AGRI_FRUIT", "제철 과일", 1000L, "ON_SALE", Instant.now(), null);
        when(repository.findAllById(anyList())).thenReturn(List.of(new ProductDocument(
            productId, "한라봉", null, "AGRI_X", "채소", 1000L, "ON_SALE", Instant.now(), "이전 설명", new float[] {9f})));

        List<ProductDocument> saved = service.indexProducts(List.of(recategorized));

        verify(embeddingService, never()).embedProducts(anyList());
        assertThat(saved.get(0).getVector()).containsExactly(9f);
    }

    @Test
    @DisplayName("indexProducts — 일부만 바뀌었으면 바뀐 상품만 임베딩에 넣고 결과가 뒤섞이지 않는다")
    void indexProducts_embedsOnlyChangedProducts() {
        UUID unchanged = UUID.randomUUID();
        UUID changed = UUID.randomUUID();
        when(repository.findAllById(anyList())).thenReturn(List.of(
            indexed(unchanged, "사과", new float[] {9f}, "판매자가 남긴 사과 설명")));
        when(embeddingService.embedProducts(List.of("배"))).thenReturn(List.of(new float[] {2f}));

        List<ProductDocument> saved =
            service.indexProducts(List.of(named(unchanged, "사과"), named(changed, "배")));

        verify(embeddingService, times(1)).embedProducts(List.of("배"));
        assertThat(saved.get(0).getVector()).containsExactly(9f);
        assertThat(saved.get(1).getVector()).containsExactly(2f);
    }

    @Test
    @DisplayName("도매 상품의 기존 색인을 못 읽으면 출처를 덮어쓰기 전에 실패한다")
    void indexProducts_doesNotOverwriteUnknownProvenance() {
        when(repository.findAllById(anyList())).thenThrow(new IllegalStateException("ES 조회 실패"));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.indexProducts(List.of(request("사과"))))
            .isInstanceOf(IllegalStateException.class);
        verify(repository, never()).saveAll(anyList());
    }

    @Test
    @DisplayName("indexProducts — 빈 목록이면 아무 외부 호출도 하지 않는다")
    void indexProducts_emptyDoesNothing() {
        assertThat(service.indexProducts(List.of())).isEmpty();
        verify(embeddingService, never()).embedProducts(anyList());
        verify(repository, never()).saveAll(anyList());
    }

    @Test
    @DisplayName("indexProducts — updatedAt이 없는 이벤트만 현재 시각으로 채운다")
    void indexProducts_updatedAtFallback() {
        Instant sent = Instant.parse("2026-09-01T00:00:00Z");
        when(embeddingService.embedProducts(anyList())).thenReturn(Arrays.asList(null, null));

        List<ProductDocument> saved = service.indexProducts(List.of(
            new ProductIndexRequest(UUID.randomUUID(), "사과", null, "C", "과일", 1000L, "ON_SALE", sent, null),
            new ProductIndexRequest(UUID.randomUUID(), "배", null, "C", "과일", 1000L, "ON_SALE", null, null)));

        assertThat(saved.get(0).getUpdatedAt()).isEqualTo(sent);
        assertThat(saved.get(1).getUpdatedAt()).isAfter(sent);
    }

    @Test
    @DisplayName("판매 가격 변경 후 수집 출처만 이어받고 서버가 만들던 재료명은 색인에서 제외한다")
    void keepsOnlySourceProvenanceForTheSameListing() {
        UUID id = UUID.randomUUID();
        Document imported = Document.create();
        imported.put("productId", id.toString());
        imported.put("productName", "골든에그 4kg");
        imported.put("productCategoryCode", "WHOLESALE");
        imported.put("productCategoryName", "채소");
        imported.put("listedItem", "감자");
        imported.put("purchaseMatchName", "감자");
        imported.put("sourceHash", "catalog-revision");
        imported.put("sourceRow", 17);
        when(repository.findAllById(anyList()))
            .thenReturn(List.of(documentConverter().read(ProductDocument.class, imported)));
        ProductIndexRequest priceOnly = new ProductIndexRequest(
            id, "골든에그 4kg", null, "WHOLESALE", "채소", 2400L, "ON_SALE", Instant.now(), null);
        ProductIndexRequest renamed = new ProductIndexRequest(
            id, "햇양파 4kg", null, "WHOLESALE", "채소", 2400L, "ON_SALE", Instant.now(), null);

        ProductDocument same = service.indexProducts(List.of(priceOnly)).get(0);
        assertThat(same.getPrice()).isEqualTo(2400L);
        Document stored = Document.create();
        documentConverter().write(same, stored);
        assertThat(stored).doesNotContainKeys("purchaseMatchName", "listedItem", "ingredientName");
        assertThat(same.getSourceHash()).isEqualTo("catalog-revision");
        assertThat(same.getSourceRow()).isEqualTo(17);

        ProductDocument changed = service.indexProducts(List.of(renamed)).get(0);
        assertThat(changed.getSourceHash()).isNull();
        assertThat(changed.getSourceRow()).isNull();
    }

    @Test
    @DisplayName("새 상품을 색인하면 원상품명을 저장하고 구매용 재료명은 쓰지 않는다")
    void newProductIndexContainsRawNameWithoutPurchaseIdentity() {
        when(embeddingService.embedProducts(anyList())).thenReturn(List.of(new float[] {1f}));
        ProductDocument product = service.indexProducts(List.of(request("제주 햇감자 1kg"))).get(0);
        Document stored = Document.create();
        documentConverter().write(product, stored);

        assertThat(stored).containsEntry("productName", "제주 햇감자 1kg")
            .doesNotContainKey("purchaseMatchName");
    }

    private static MappingElasticsearchConverter documentConverter() {
        SimpleElasticsearchMappingContext context = new SimpleElasticsearchMappingContext();
        context.setSimpleTypeHolder(new ElasticsearchCustomConversions(List.of()).getSimpleTypeHolder());
        MappingElasticsearchConverter converter = new MappingElasticsearchConverter(context);
        converter.afterPropertiesSet();
        return converter;
    }

    @Test
    @DisplayName("가격 갱신 시 재료명과 원문 근거를 보존하고 판매명 변경 시 이전 근거를 폐기한다")
    void priceUpdateKeepsIngredientEvidenceButRenamingInvalidatesIt() {
        UUID id = UUID.randomUUID();
        var input = new ProductIndexRequest(id, "강원도 찰옥수수 5개입", null, "CORN", "옥수수",
            2000L, "ON_SALE", Instant.now(), null);
        var renamed = new ProductIndexRequest(id, "옥수수전분 1kg", null, "STARCH", "전분",
            2000L, "ON_SALE", Instant.now(), null);
        var converter = documentConverter();
        var previous = Document.create();
        previous.put("productId", id.toString());
        previous.put("productName", input.productName());
        previous.put("price", 1000L);
        previous.put("productCategoryCode", "CORN");
        previous.put("productCategoryName", "옥수수");
        var normalization = java.util.Map.of("version", ProductDocument.IngredientNormalization.VERSION,
            "key", "옥수수", "evidence", "찰옥수수", "form", "INGREDIENT");
        previous.put("ingredientNormalization", normalization);
        when(repository.findAllById(anyList())).thenReturn(List.of(converter.read(ProductDocument.class, previous)));

        var afterPriceUpdate = Document.create();
        converter.write(service.indexProducts(List.of(input)).getFirst(), afterPriceUpdate);
        assertThat(afterPriceUpdate.get("ingredientNormalization")).isEqualTo(normalization);

        var afterRename = Document.create();
        converter.write(service.indexProducts(List.of(renamed)).getFirst(), afterRename);
        assertThat(afterRename.get("ingredientNormalization")).isNotEqualTo(normalization);
    }

    private static ProductIndexRequest request(String name) {
        return named(UUID.randomUUID(), name);
    }

    private static ProductIndexRequest named(UUID productId, String name) {
        return new ProductIndexRequest(productId, name, null, "AGRI_X", "과일", 1000L, "ON_SALE", Instant.now(), null);
    }

    private static ProductDocument indexed(UUID productId, String name, float[] vector, String description) {
        return new ProductDocument(
            productId, name, null, "AGRI_X", "과일", 1000L, "ON_SALE", Instant.now(), description, vector);
    }
}
