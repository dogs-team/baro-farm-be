package com.barofarm.ai.search.application;

import com.barofarm.ai.common.ingredient.delta.ProductAliasChanges;
import com.barofarm.ai.embedding.application.ProductEmbeddingService;
import com.barofarm.ai.search.application.dto.product.ProductIndexRequest;
import com.barofarm.ai.search.domain.ProductDocument;
import com.barofarm.ai.search.infrastructure.elasticsearch.ProductSearchRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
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
 * <p>상품명이 같으면 기존 임베딩을 재사용한다. 재료명 추출은 상품 문서를 저장한 뒤 수행한다.
 */
@Slf4j
@Service
public class ProductIndexService {

    /** 메인 상품 검색 Elasticsearch 레포지토리 */
    private final ProductSearchRepository repository;

    /** 상품명 텍스트 기반 768차원 dense_vector 임베딩 생성 서비스 */
    private final ProductEmbeddingService productEmbeddingService;

    /** 색인할 때 상품 벡터를 재사용했는지 새로 만들었는지 세는 지표 */
    private final MeterRegistry meterRegistry;
    private final ProductIngredientIndexer ingredients;

    private ProductAliasChanges aliasChanges;

    @Autowired
    void setAliasChanges(ProductAliasChanges changes) {
        this.aliasChanges = changes;
    }

    public ProductIndexService(
        ProductSearchRepository repository,
        ProductEmbeddingService productEmbeddingService,
        MeterRegistry meterRegistry,
        ProductIngredientIndexer ingredients
    ) {
        this.repository = repository;
        this.productEmbeddingService = productEmbeddingService;
        this.meterRegistry = meterRegistry;
        this.ingredients = ingredients;
    }

    /** 기존 상품 벡터의 재사용 여부를 기록한다. */
    private void countEnrichment(String kind, boolean reused) {
        Counter.builder("product.index.enrichment")
            .tag("kind", kind)
            .tag("result", reused ? "reused" : "recomputed")
            .description("색인 시 상품 벡터를 재사용했는지 새로 만들었는지")
            .register(meterRegistry)
            .increment();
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

        // 1. 이미 색인된 문서를 읽어 무엇이 바뀌었는지 본다
        // 원상품명이 바뀌었거나 기존 벡터가 없을 때만 임베딩한다.
        Map<UUID, ProductDocument> indexed = loadIndexed(requests);

        // 2. 상품명이 바뀐(혹은 벡터가 비어 있는) 상품만 골라 임베딩을 묶음으로 만든다
        List<Integer> toEmbed = new ArrayList<>();
        for (int i = 0; i < requests.size(); i++) {
            if (!canReuseVector(requests.get(i), indexed.get(requests.get(i).productId()))) {
                toEmbed.add(i);
            }
        }

        Map<Integer, float[]> freshVectors = embedChanged(requests, toEmbed);

        // 3. 새 문서에 벡터를 넣고 이전 문서에서 재사용할 수 있는 값을 옮긴다.
        List<ProductDocument> docs = new ArrayList<>(requests.size());
        for (int i = 0; i < requests.size(); i++) {
            ProductIndexRequest request = requests.get(i);
            ProductDocument previous = indexed.get(request.productId());

            float[] vector;
            if (canReuseVector(request, previous)) {
                vector = previous.getVector();
                countEnrichment("embedding", true);
            } else {
                vector = freshVectors.get(i);
                if (vector == null) {
                    log.error("Product embedding failed. productId={} — 벡터 없이 색인합니다", request.productId());
                }
                countEnrichment("embedding", false);
            }

            // 정렬 2순위인 updatedAt에는 이벤트가 실어 보낸 값을 그대로 씁니다. 색인 시각을 넣으면
            // 임베딩 호출에 걸린 시간만큼 상품마다 제각각 밀려 순서가 흔들립니다.
            // 다만 이 값은 baro-shopping이 이벤트를 내보낸 시각이지 상품이 바뀐 시각은 아닙니다.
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
                vector);
            document.assignShoppingCategory(request.productCategoryPathCodes(), request.productShelfCode(),
                request.categoryResolved());
            document.retainSourceFrom(previous);
            docs.add(document);
        }

        // 4. 상품을 먼저 저장하고, 재료명이 아직 평가되지 않은 상품의 판매명과 매대로 추출을 요청한다.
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
     * 이미 만들어 둔 임베딩 벡터를 그대로 써도 되는지 판정합니다.
     *
     * 임베딩은 상품명만 보고 만들어지므로 이름이 같으면 결과도 같습니다. 지난번에 만들지 못해 비어 있었다면
     * 이번 이벤트가 다시 시도할 기회이므로 재사용하지 않습니다.
     */
    private boolean canReuseVector(ProductIndexRequest request, ProductDocument previous) {
        return previous != null
            && request.productName() != null
            && request.productName().equals(previous.getProductName())
            && previous.getVector() != null
            && previous.getVector().length > 0;
    }

    /**
     * 새로 만들어야 하는 상품만 모아 임베딩을 한 번에 요청하고, 결과를 원래 자리(묶음 안 인덱스)로 되돌립니다.
     */
    private Map<Integer, float[]> embedChanged(List<ProductIndexRequest> requests, List<Integer> positions) {
        if (positions.isEmpty()) {
            return Map.of();
        }

        List<String> names = positions.stream()
            .map(i -> requests.get(i).productName())
            .toList();
        List<float[]> vectors = productEmbeddingService.embedProducts(names);

        Map<Integer, float[]> byPosition = new HashMap<>();
        for (int i = 0; i < positions.size(); i++) {
            byPosition.put(positions.get(i), i < vectors.size() ? vectors.get(i) : null);
        }
        return byPosition;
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
