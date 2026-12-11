package com.barofarm.ai.recipe.service;

import com.barofarm.ai.ingredient.service.IngredientAliases;
import com.barofarm.ai.recipe.document.RecipeDocument;
import com.barofarm.ai.recipe.schema.RecipeChoice.Ingredient;
import com.barofarm.ai.recipe.schema.RecipeChoice.IngredientState;
import com.barofarm.ai.recipe.schema.RecipeInterpretation;
import com.barofarm.ai.recipe.schema.RecipeInterpretation.CartProduct;
import com.barofarm.ai.recipe.schema.RecipeInterpretation.Intent;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

/** 현재 원문에 기록된 재료와 보유 근거를 대조한 결과. 특정 재료 질문에서는 그 재료만 구매 검색에 사용한다. */
public record CurrentRecipeIngredients(List<Ingredient> all, List<Ingredient> requested, String answer) {
    public static CurrentRecipeIngredients lookup(RecipeDocument source, RecipeInterpretation intent,
                                                   List<CartProduct> cart, boolean complete,
                                                   IngredientAliases aliases) {
        var evidence = source.ingredientEvidence();
        List<Ingredient> all = evidence == null ? List.of() : evidence.stream().map(RecipeDocument.Evidence::quote)
            .filter(Objects::nonNull).filter(q -> !q.isBlank() && source.ingredientsText().contains(q)).distinct()
            .map(quote -> resolve(quote, source, intent, cart, complete, aliases)).toList();
        if (intent.intent() == Intent.PURCHASE_INGREDIENT) {
            String target = intent.purchaseTarget();
            var requested = all.stream().filter(item -> source.ingredientKey(item.sourceText())
                .filter(key -> aliases.matches(key, target)).isPresent()).toList();
            String answer = requested.isEmpty() ? "이 요리의 재료표에서 " + target + " 재료를 확인할 수 없어요."
                : requested.stream().map(CurrentRecipeIngredients::describe).collect(Collectors.joining(" "));
            return new CurrentRecipeIngredients(all, requested, answer);
        }
        String answer = all.stream().filter(i -> i.state() == IngredientState.NOT_FOUND_IN_CART
            || i.state() == IngredientState.UNCERTAIN).map(CurrentRecipeIngredients::describe)
            .collect(Collectors.joining(" "));
        if (answer.isEmpty()) {
            answer = all.isEmpty() ? "보유 여부를 확인할 재료 근거가 없어요." : "대조한 재료는 모두 보유하고 있어요.";
        }
        return new CurrentRecipeIngredients(all, all, answer);
    }

    private static Ingredient resolve(String quote, RecipeDocument source, RecipeInterpretation intent,
                                      List<CartProduct> cart, boolean complete, IngredientAliases aliases) {
        if (source.ingredientKey(quote).filter(key -> intent.homeIngredients().stream()
            .anyMatch(home -> aliases.matches(key, home))).isPresent()) {
            return new Ingredient(quote, "", IngredientState.AT_HOME, "");
        }
        var unknown = new Ingredient(quote, "", IngredientState.UNCERTAIN, "");
        return complete ? CartIngredientMatcher.resolve(unknown, source, cart, true, entry -> false, aliases)
            : unknown;
    }

    private static String describe(Ingredient item) {
        String explanation = switch (item.state()) {
            case NOT_FOUND_IN_CART -> "장바구니에 없어요.";
            case IN_CART -> "이미 장바구니에 있어요.";
            case AT_HOME -> "집에 있다고 알려주셨어요.";
            case UNCERTAIN -> "보유 여부를 확인할 수 없어요.";
        };
        return "‘" + item.sourceText() + "’ " + explanation;
    }
}
