package com.barofarm.ai.search.indexing;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * `product-events` 토픽으로 들어오는 상품 변경 이벤트 중 이 모듈이 읽는 필드만 담습니다.
 *
 * <p>발행하는 쪽(`baro-shopping`)의 클래스를 직접 쓰지 않고 같은 모양을 여기 따로 두는 것은 이 저장소의
 * 방식입니다 — 모듈끼리 패키지를 공유하지 않기 위해서입니다. 상류가 필드를 더 보내도 Kafka 역직렬화기가
 * 모르는 필드를 무시하므로 수신에 지장이 없습니다.
 *
 * @param type 이벤트 종류 (생성·수정·삭제)
 * @param data 어떤 상품에 대한 사건인지. 값이 비어 온 레코드(tombstone)에서는 {@code null}일 수 있다
 */
public record ProductEvent(
    ProductEventType type,
    ProductEventData data) {

    /** 생성과 수정은 상품 문서를 덮어쓰고, 삭제는 같은 상품 ID의 문서를 제거한다. */
    public enum ProductEventType {
        PRODUCT_CREATED,
        PRODUCT_UPDATED,
        PRODUCT_DELETED
    }

    /**
     * 색인에 필요한 상품 속성입니다.
     *
     * @param productId 같은 문서를 갱신하거나 삭제할 상품 ID
     * @param productName 검색과 재료명 추출에 사용하는 판매명
     * @param productCategoryId 쇼핑 서비스의 카테고리 ID
     * @param productCategoryCode 검색 필터에 사용하는 분류 코드
     * @param productCategoryName 화면에 표시하는 분류명
     * @param price 판매 가격(원)
     * @param status 상품 노출 여부를 판단할 판매 상태
     * @param updatedAt 상류가 이벤트를 내보낸 시각. 상품이 바뀐 시각이 아니라 발행 시각이다
     */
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
