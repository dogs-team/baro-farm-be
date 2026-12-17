package com.barofarm.ai.search.service;

import com.barofarm.ai.ingredient.service.ProductAliasChanges;
import com.barofarm.ai.search.document.ProductDocument;
import com.barofarm.ai.search.dto.ProductIndexRequest;
import com.barofarm.ai.search.repository.ProductSearchRepository;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/** 상품 변경을 검색과 자동완성이 함께 읽는 상품 문서에 반영한다. */
@Service
public class ProductIndexService {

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

    /** 같은 상품 ID가 반복되면 나중에 받은 정보가 남도록 입력 순서대로 저장한다. */
    public List<ProductDocument> indexProducts(List<ProductIndexRequest> requests) {
        if (requests == null || requests.isEmpty()) {
            return List.of();
        }

        List<UUID> productIds = requests.stream().map(ProductIndexRequest::productId).distinct().toList();
        Map<UUID, ProductDocument> existingById = loadIndexed(productIds);
        List<ProductDocument> documents = new ArrayList<>(requests.size());
        for (ProductIndexRequest request : requests) {
            documents.add(buildDocument(request, existingById.get(request.productId())));
        }

        // 재료명 추출이 실패해도 상품명으로는 검색할 수 있게 먼저 저장한다.
        List<ProductDocument> saved = new ArrayList<>(requests.size());
        repository.saveAll(documents).forEach(saved::add);
        ingredients.enrich(saved);
        if (aliasChanges != null) {
            aliasChanges.record(productIds);
        }
        return saved;
    }

    /** 가격 변경 요청에는 벡터와 도매 자료의 출처가 없어 기존 문서를 읽지 못하면 저장을 중단한다. */
    private Map<UUID, ProductDocument> loadIndexed(List<UUID> productIds) {
        Map<UUID, ProductDocument> existingById = new HashMap<>();
        for (ProductDocument product : repository.findAllById(productIds)) {
            existingById.put(product.getProductId(), product);
        }
        return existingById;
    }

    private ProductDocument buildDocument(ProductIndexRequest request, ProductDocument previous) {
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
        return document;
    }

    public void deleteProduct(UUID productId) {
        if (aliasChanges == null) {
            repository.deleteById(productId);
        } else {
            aliasChanges.delete(productId, () -> repository.deleteById(productId));
        }
    }
}
