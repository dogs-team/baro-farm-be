package com.barofarm.ai.search.dto;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

/**
 * 쇼핑 서비스의 상품 목록 응답에서 재색인에 필요한 정보만 읽는다.
 * @param id 상품을 다시 색인할 때 기존 검색 문서를 찾는 ID
 * @param updatedAt 검색 점수가 같은 상품끼리 최신순으로 정렬할 때 쓰는 상품 수정 시각
 */
public record CatalogProduct(
    UUID id,
    String productName,
    UUID categoryId,
    String categoryCode,
    String categoryName,
    Long price,
    String productStatus,
    LocalDateTime updatedAt,
    String description,
    List<String> productCategoryPathCodes,
    String productShelfCode,
    Boolean categoryResolved) {
    @SuppressWarnings("checkstyle:ParameterNumber")
    public CatalogProduct(UUID id, String productName, UUID categoryId,
        String categoryCode, String categoryName, Long price,
        String productStatus, LocalDateTime updatedAt, String description) {
        this(id, productName, categoryId, categoryCode, categoryName,
            price, productStatus, updatedAt, description, null, null, null);
    }
}
