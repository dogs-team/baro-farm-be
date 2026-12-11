package com.barofarm.ai.search.dto;

import com.barofarm.ai.search.document.ProductDocument;
import java.util.UUID;

/**
 * 목록에 상품 하나를 보여줄 때 쓰는 공통 응답 항목입니다. 화면의 "상품 카드" 한 장에 해당합니다.
 *
 * @param productId           상품 고유 식별자
 * @param productName         상품 명칭
 * @param productCategoryName 카테고리 표시명 (예: "채소", "과일")
 * @param price               판매 가격 (원)
 */
public record ProductSummaryResponse(
    UUID productId,
    String productName,
    String productCategoryName,
    Long price
) {

    /**
     * 색인된 상품 문서를 응답 항목으로 바꿉니다. 추천 경로가 Elasticsearch 문서를 직접 받아 쓸 때 씁니다.
     */
    public static ProductSummaryResponse from(ProductDocument product) {
        return new ProductSummaryResponse(
            product.getProductId(),
            product.getProductName(),
            product.getProductCategoryName(),
            product.getPrice()
        );
    }
}
