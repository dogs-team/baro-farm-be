package com.barofarm.ai.search.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.barofarm.ai.search.application.dto.product.ProductIndexRequest;
import com.barofarm.ai.search.domain.ProductDocument;
import com.barofarm.ai.search.infrastructure.elasticsearch.ProductSearchRepository;
import java.time.Instant;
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
        when(repository.saveAll(anyList())).thenAnswer(inv -> inv.getArgument(0));
        when(repository.findAllById(anyList())).thenReturn(List.of());
        service = new ProductIndexService(repository, mock(ProductIngredientIndexer.class));
    }

    @Test
    @DisplayName("신규 상품에는 벡터를 만들지 않고 이름이 바뀐 상품의 기존 벡터는 보존한다")
    void preservesStoredVectorWhenIndexing() {
        UUID id = UUID.randomUUID();
        when(repository.findAllById(anyList())).thenReturn(List.of(indexed(id, "사과", new float[] {9f}, "")));

        var saved = service.indexProducts(List.of(named(id, "햇사과"), request("배")));

        assertThat(saved.getFirst().getVector()).containsExactly(9f);
        assertThat(saved.getLast().getVector()).isNull();
        verify(repository).saveAll(anyList());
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
        verify(repository, never()).saveAll(anyList());
    }

    @Test
    @DisplayName("indexProducts — updatedAt이 없는 이벤트만 현재 시각으로 채운다")
    void indexProducts_updatedAtFallback() {
        Instant sent = Instant.parse("2026-09-01T00:00:00Z");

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
