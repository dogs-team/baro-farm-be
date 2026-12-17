package com.barofarm.ai.search.dto;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * 상품 변경 이벤트와 쇼핑 서비스의 재색인 응답을 같은 형식으로 저장하기 위한 요청이다.
 * @param updatedAt 이벤트 발행 시각 또는 재색인 시 상품 수정 시각. 값이 없으면 색인할 때의 시각을 쓴다.
 * @param productCategoryPathCodes 상위 분류로 검색해도 하위 매대의 상품을 찾기 위한 분류 코드 목록
 * @param price 가격 범위 검색에 쓰는 판매가(원)
 */
public record ProductIndexRequest(
    UUID productId,
    String productName,
    UUID productCategoryId,
    String productCategoryCode,
    String productCategoryName,
    Long price,
    String status,
    Instant updatedAt,
    String description,
    List<String> productCategoryPathCodes,
    String productShelfCode,
    Boolean categoryResolved) {
    @SuppressWarnings("checkstyle:ParameterNumber")
    public ProductIndexRequest(UUID productId, String productName, UUID productCategoryId,
        String productCategoryCode, String productCategoryName, Long price,
        String status, Instant updatedAt, String description) {
        this(productId, productName, productCategoryId, productCategoryCode, productCategoryName,
            price, status, updatedAt, description, null, null, null);
    }
}
