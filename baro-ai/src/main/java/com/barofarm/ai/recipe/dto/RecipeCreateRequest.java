package com.barofarm.ai.recipe.dto;

import java.util.List;

public record RecipeCreateRequest(String title, String ingredientsText, List<String> steps) {
    public RecipeCreateRequest {
        if (title == null || title.isBlank() || ingredientsText == null || ingredientsText.isBlank()
            || steps == null || steps.isEmpty() || steps.stream().anyMatch(step -> step == null || step.isBlank())) {
            throw new IllegalArgumentException("제목, 재료표와 각 조리 단계를 입력해 주세요.");
        }
    }
}
