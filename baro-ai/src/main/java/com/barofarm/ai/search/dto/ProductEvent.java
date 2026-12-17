package com.barofarm.ai.search.dto;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** 쇼핑 서비스가 보낸 상품 변경 이벤트 중 검색 문서를 갱신할 때 필요한 값을 담는다. */
public record ProductEvent(
    ProductEventType type,
    ProductEventData data) {

    /** 생성과 수정은 상품 문서를 덮어쓰고, 삭제는 같은 상품 ID의 문서를 제거한다. */
    public enum ProductEventType {
        PRODUCT_CREATED,
        PRODUCT_UPDATED,
        PRODUCT_DELETED
    }

    /** 이벤트의 {@code updatedAt}은 쇼핑 서비스가 이벤트를 발행한 시각이다. */
    public record ProductEventData(
        UUID productId,
        String productName,
        UUID productCategoryId,
        String productCategoryCode,
        String productCategoryName,
        Long price,
        String status,
        Instant updatedAt,
        List<String> productCategoryPathCodes,
        String productShelfCode,
        Boolean categoryResolved) {
        public ProductEventData(UUID productId, String productName, UUID productCategoryId,
            String productCategoryCode, String productCategoryName, Long price,
            String status, Instant updatedAt) {
            this(productId, productName, productCategoryId, productCategoryCode, productCategoryName,
                price, status, updatedAt, null, null, null);
        }
    }
}
