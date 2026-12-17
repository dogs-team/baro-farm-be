package com.barofarm.ai.recipe.schema;

import java.util.List;

/** 모델이 고른 레시피의 ID와 추천 이유, 근거로 사용한 조리 단계 번호를 받는다. */
public record SourceSelection(
    RecipeChoice.Status status,
    String recipeId,
    List<Integer> stepNumbers,
    String answer
) { }
