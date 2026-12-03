package com.barofarm.ai.recommend.application.dto;

import com.barofarm.ai.search.application.dto.product.ProductSummaryResponse;
import java.util.List;

/** 원문 재료 한 가지에 대해 판매명 근거를 확인한 구매 후보. */
public record IngredientRecommendResponse(
    String ingredientName,
    List<ProductSummaryResponse> products
) {}
