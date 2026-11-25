package com.barofarm.ai.recommend.application.dto;

import com.barofarm.ai.search.application.dto.product.ProductSummaryResponse;
import java.util.List;

/**
 * 원문 재료 한 가지에 대해 판매명 근거를 확인한 구매 후보.
 *
 * @param ingredientName 분량을 포함한 원문 재료 구절
 * @param products 이 재료에 대해 검증한 구매 후보 상품. 상품 검색 순서를 유지한다.
 */
public record IngredientRecommendResponse(
    String ingredientName,
    List<ProductSummaryResponse> products
) {}
