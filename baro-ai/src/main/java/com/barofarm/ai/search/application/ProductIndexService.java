package com.barofarm.ai.search.application;

import com.barofarm.ai.common.ingredient.delta.ProductAliasChanges;
import com.barofarm.ai.search.application.dto.product.ProductIndexRequest;
import com.barofarm.ai.search.domain.ProductDocument;
import com.barofarm.ai.search.infrastructure.elasticsearch.ProductSearchRepository;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * 상품 색인 서비스.
 *
 * Elasticsearch 상품 인덱스(`product`)에 상품 문서를 쓰고 지웁니다. 키워드 검색은
 * {@link ProductSearchService}, 자동완성은 {@link ProductAutocompleteService}가 담당합니다.
 *
 * <p><b>인덱스가 하나다.</b> 2026-09-08까지는 자동완성 전용 인덱스(`product-autocomplete`)에도
 * 같은 상품명을 함께 썼는데, Elasticsearch에는 트랜잭션이 없어 두 번의 쓰기 중 하나만 성공할 수
 * 있었습니다 — 자동완성에는 뜨는데 검색에는 없는 상품이 남을 수 있었다는 뜻입니다. 자동완성을
 * 상품 문서의 `productName.ac` 서브필드로 옮겨 그 경우를 없앴습니다.
 *
 * <p>기존 색인의 벡터 필드는 상품을 갱신할 때 보존한다. 재료명 추출은 상품 문서를 저장한 뒤 수행한다.
 */
@Service
public class ProductIndexService {

    /** 메인 상품 검색 Elasticsearch 레포지토리 */
    private final ProductSearchRepository repository;

    private final ProductIngredientIndexer ingredients;

    private ProductAliasChanges aliasChanges;

    @Autowired
    void setAliasChanges(ProductAliasChanges changes) {
        this.aliasChanges = changes;
    }

    public ProductIndexService(
        ProductSearchRepository repository,
        ProductIngredientIndexer ingredients
    ) {
        this.repository = repository;
        this.ingredients = ingredients;
    }

    /**
     * 상품 여러 개를 Elasticsearch 상품 인덱스에 묶음으로 색인합니다.
     * 같은 상품 ID가 묶음 안에 두 번 있으면 뒤의 것이 이깁니다(ES가 같은 ID를 덮어씁니다) — 이벤트 순서가 곧 최종 상태입니다.
     *
     * @param requests 색인할 상품 정보 목록 (빈 목록이면 아무것도 하지 않는다)
     * @return 저장된 ProductDocument 목록 (입력 순서)
     */
    public List<ProductDocument> indexProducts(List<ProductIndexRequest> requests) {
        if (requests == null || requests.isEmpty()) {
            return List.of();
        }

        Map<UUID, ProductDocument> indexed = loadIndexed(requests);

        List<ProductDocument> docs = new ArrayList<>(requests.size());
        for (ProductIndexRequest request : requests) {
            ProductDocument previous = indexed.get(request.productId());

            Instant updatedAt = request.updatedAt() != null ? request.updatedAt() : Instant.now();

            ProductDocument document = new ProductDocument(
                request.productId(),
                request.productName(),
                request.productCategoryId(),
                request.productCategoryCode(),
                request.productCategoryName(),
                request.price(),
                request.status(),
                updatedAt,
                request.description(),
                previous == null ? null : previous.getVector());
            document.assignShoppingCategory(request.productCategoryPathCodes(), request.productShelfCode(),
                request.categoryResolved());
            document.retainSourceFrom(previous);
            docs.add(document);
        }

        // 상품을 먼저 저장하고, 재료명이 아직 평가되지 않은 상품의 판매명과 매대로 추출을 요청한다.
        List<ProductDocument> saved = new ArrayList<>(requests.size());
        repository.saveAll(docs).forEach(saved::add);
        ingredients.enrich(saved);
        if (aliasChanges != null) {
            aliasChanges.record(requests.stream().map(ProductIndexRequest::productId).distinct().toList());
        }
        return saved;
    }

    /**
     * 이번 묶음의 상품 ID로 이미 색인된 문서를 한 번에 읽습니다.
     * 이 조회가 실패하면 쓰기 전에 멈춘다. 가격 변경 이벤트만으로 기존 출처를 복원할 수 없기 때문이다.
     */
    private Map<UUID, ProductDocument> loadIndexed(List<ProductIndexRequest> requests) {
        List<UUID> ids = requests.stream().map(ProductIndexRequest::productId).distinct().toList();
        Map<UUID, ProductDocument> indexed = new HashMap<>();
        repository.findAllById(ids).forEach(doc -> indexed.put(doc.getProductId(), doc));
        return indexed;
    }

    /**
     * 상품 삭제 요청을 처리합니다 (Kafka Consumer에서 호출).
     *
     * @param productId 삭제할 상품 ID
     */
    public void deleteProduct(UUID productId) {
        if (aliasChanges == null) {
            repository.deleteById(productId);
        } else {
            aliasChanges.delete(productId, () -> repository.deleteById(productId));
        }
    }
}
