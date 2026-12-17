package com.barofarm.ai.search.dto;

import com.barofarm.ai.search.document.ProductDocument;
import java.util.UUID;

/** 검색 결과 한 건에 표시할 상품명과 카테고리, 판매 가격(원)을 상품 ID와 함께 반환한다. */
public record ProductSummaryResponse(
    UUID productId,
    String productName,
    String productCategoryName,
    Long price
) {

    public static ProductSummaryResponse from(ProductDocument product) {
        return new ProductSummaryResponse(
            product.getProductId(),
            product.getProductName(),
            product.getProductCategoryName(),
            product.getPrice()
        );
    }
}
