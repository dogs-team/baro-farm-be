package com.barofarm.ai.recipe.service;

import com.barofarm.ai.ingredient.service.IngredientAliases;
import com.barofarm.ai.recipe.document.RecipeDocument;
import com.barofarm.ai.recipe.schema.RecipeChoice.Ingredient;
import com.barofarm.ai.recipe.schema.RecipeChoice.IngredientState;
import com.barofarm.ai.recipe.schema.RecipeInterpretation.CartProduct;
import java.util.List;
import java.util.function.Predicate;

/** 확인된 장바구니 전체와 원문의 검색용 재료명을 비교해 미확인 상태를 좁힌다. */
public final class CartIngredientMatcher {
    private CartIngredientMatcher() { }

    public static Ingredient resolve(Ingredient item, RecipeDocument source, List<CartProduct> cart,
                                     boolean canAssignOwnedSku, Predicate<RecipeDocument.Evidence> userCondition,
                                     IngredientAliases aliases) {
        String quote = item.sourceText();
        if (!source.hasIndexedQuote(quote)) {
            return item;
        }
        var entries = source.ingredientEvidence().stream().filter(e -> quote.equals(e.quote())).toList();
        if (entries.size() != 1) {
            return item;
        }
        var entry = entries.getFirst();
        if (entry.key() == null || entry.key().isBlank() || userCondition.test(entry)) {
            return item;
        }
        var matches = cart.stream().filter(p -> aliases.matches(entry.key(), p.normalizedIngredientName())).toList();
        if (matches.isEmpty()) {
            return new Ingredient(quote, "", IngredientState.NOT_FOUND_IN_CART, entry.key());
        }
        var eligible = matches.stream().filter(p -> p.confirmedFor(entry.key(), aliases))
            .filter(p -> source.usableCartProduct(quote, p.rawName(), aliases)).toList();
        if (canAssignOwnedSku && eligible.size() == 1) {
            return new Ingredient(quote, eligible.getFirst().productId(), IngredientState.IN_CART, "");
        }
        return item;
    }
}
