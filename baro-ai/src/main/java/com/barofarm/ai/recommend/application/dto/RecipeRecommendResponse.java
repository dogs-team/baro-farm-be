package com.barofarm.ai.recommend.application.dto;

import com.barofarm.ai.recommend.domain.RecipeSource;
import java.util.List;

/** 기존 쇼핑 응답에 선택한 원문과 재료별 대조 결과를 함께 제공한다. */
public record RecipeRecommendResponse(
    RecipeRecommendReason reason,
    String recipeName,
    List<String> ownedIngredients,
    List<String> missingCoreIngredients,
    List<IngredientRecommendResponse> missingRecommendations,
    String instructions,
    Source source,
    String ingredients,
    List<IngredientMatch> ingredientMatches,
    List<EvidenceStep> evidenceSteps,
    String answer
) {
    public record Source(String recipeId, String sourceKind, String url, String credit, Integer servingCount) {
        public static Source from(RecipeSource recipe) {
            return new Source(recipe.recipeId(), recipe.sourceKind(), recipe.sourceUrl(),
                recipe.sourceCredit(), recipe.servingCount());
        }
    }

    public record IngredientMatch(String sourceText, String cartId, String state, String searchTerm) { }
    public record EvidenceStep(int number, String text) { }

    public static RecipeRecommendResponse empty(RecipeRecommendReason reason) {
        return new RecipeRecommendResponse(reason, "", List.of(), List.of(), List.of(), "",
            null, "", List.of(), List.of(), reason.message());
    }
}
