package com.barofarm.ai.recipe.dto;

import com.barofarm.ai.search.dto.ProductSummaryResponse;
import java.util.List;

/**
 * 레시피에 필요하지만 장바구니에 없는 재료 한 가지와 그 재료로 쓸 수 있는 상품 목록.
 *
 * @param ingredientName 분량을 포함한 원문 재료 구절
 * @param products 이 재료에 대해 검증한 구매 후보 상품. 상품 검색 순서를 유지한다.
 */
public record IngredientRecommendResponse(
    String ingredientName,
    List<ProductSummaryResponse> products
) {}
