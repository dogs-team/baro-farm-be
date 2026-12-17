package com.barofarm.ai.recipe.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.barofarm.ai.ingredient.service.IngredientAliases;
import com.barofarm.ai.recipe.document.RecipeDocument;
import com.barofarm.ai.recipe.schema.RecipeChoice;
import com.barofarm.ai.recipe.schema.RecipeChoice.Ingredient;
import com.barofarm.ai.recipe.schema.RecipeChoice.IngredientState;
import com.barofarm.ai.recipe.schema.RecipeChoice.Status;
import com.barofarm.ai.recipe.schema.RecipeInterpretation;
import com.barofarm.ai.recipe.schema.RecipeInterpretation.CartProduct;
import com.barofarm.ai.recipe.schema.RecipeInterpretation.Intent;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class SingleTurnChoiceTest {
    @ParameterizedTest
    @CsvSource({
        "R, 1, 감자 1개, 오븐, true",
        "X, 1, 감자 1개, 오븐, false",
        "R, 2, 감자 1개, 오븐, false",
        "R, 1, 감자 9개, 오븐, false",
        "R, 1, 감자 1개, 찜기, false"
    })
    @DisplayName("원문 ID와 단계와 인용이 일치하고 제외한 도구를 쓰지 않을 때만 선택을 허용한다")
    void validatesEvidence(String id, int step, String quote, String tool, boolean accepted) {
        var potato = new CartProduct("A", "햇감자", "감자", "감자");
        var intent = new RecipeInterpretation(Intent.RECOMMEND, List.of(potato.indexedItem()),
            List.of(), List.of(), List.of(), List.of(tool));
        var source = new RecipeDocument("R", "감자찜", "감자 1개", List.of("찜기에 감자를 찐다."),
            "local", "시험", "mfds", "abc", 1, null, null, "recipe-ko-v3", List.of("감자"), List.of(),
            List.of(new RecipeDocument.Evidence("감자", "감자 1개", "INGREDIENT")), List.of());
        var choice = new RecipeChoice(Status.MATCH, id, List.of(step), "감자를 찐다.",
            List.of(new Ingredient(quote, "A", IngredientState.IN_CART, "")));

        var result = RecipeChoiceValidator.validate(choice, intent, List.of(source), List.of(tool + " 없이"),
            List.of(potato), true, IngredientAliases.EMPTY);

        assertThat(result.filter(value -> value.status() == Status.MATCH).isPresent()).isEqualTo(accepted);
    }
}
