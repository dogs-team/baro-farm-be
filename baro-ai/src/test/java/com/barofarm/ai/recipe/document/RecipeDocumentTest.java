package com.barofarm.ai.recipe.document;

import static org.assertj.core.api.Assertions.assertThat;

import com.barofarm.ai.ingredient.service.IngredientAliases;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class RecipeDocumentTest {
    @Test
    @DisplayName("한 단계에 연어와 양파가 함께 나오면 횟감이라고 명시한 연어에만 용도 제한을 적용한다")
    void rawFishAppliesOnlyToExplicitQuote() {
        RecipeDocument recipe = salad(List.of(
            new RecipeDocument.StepEvidence(1, "연어", "횟감용 연어"),
            new RecipeDocument.StepEvidence(1, "양파", "양파")));

        assertThat(recipe.requiresRawFish("연어 100g", IngredientAliases.EMPTY)).isTrue();
        assertThat(recipe.requiresRawFish("양파 반 개", IngredientAliases.EMPTY)).isFalse();
    }

    @Test
    @DisplayName("단계의 재료 근거가 연어뿐이면 인용한 단어 밖에 적힌 횟감 표시도 연어에 적용한다")
    void singleIngredientCanUseWholeStep() {
        RecipeDocument recipe = salad(List.of(new RecipeDocument.StepEvidence(1, "연어", "연어")));

        assertThat(recipe.requiresRawFish("연어 100g", IngredientAliases.EMPTY)).isTrue();
        assertThat(recipe.suitableProduct("연어 100g", "연어", IngredientAliases.EMPTY)).isFalse();
        assertThat(recipe.usableCartProduct("연어 100g", "연어", IngredientAliases.EMPTY)).isTrue();
    }

    private RecipeDocument salad(List<RecipeDocument.StepEvidence> evidence) {
        return new RecipeDocument("R", "연어 샐러드", "연어 100g, 양파 반 개",
            List.of("횟감용 연어와 양파를 썬다."), "local", "시험", "mfds", "abc", 1, null, null, "ko-v2",
            List.of("연어", "양파"), List.of("연어", "양파"), List.of(
                new RecipeDocument.Evidence("연어", "연어 100g", "INGREDIENT"),
                new RecipeDocument.Evidence("양파", "양파 반 개", "INGREDIENT")), evidence);
    }
}
