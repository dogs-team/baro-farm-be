package com.barofarm.ai.recipe.selection;

import com.barofarm.ai.ingredient.IngredientAliases;
import com.barofarm.ai.recipe.selection.Interpretation.CartProduct;
import com.barofarm.ai.recipe.selection.PurchaseGroup.PurchaseMatch;
import com.barofarm.ai.recipe.source.RecipeSource;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** 장바구니와 레시피 원문에서 추천을 결정할 때 유스케이스가 사용하는 계약. */
public interface RecipeSelection {
    Optional<Interpretation> interpret(List<CartProduct> cart, List<String> messages);

    Optional<Choice> choose(List<CartProduct> cart, List<String> messages, Interpretation intent,
                            List<RecipeSource> candidates,
                            boolean fullyClassifiedCart);

    Optional<Choice> choose(List<CartProduct> cart, List<String> messages, Interpretation intent,
                            List<RecipeSource> candidates, boolean fullyClassifiedCart, IngredientAliases aliases);

    Map<String, List<PurchaseMatch>> confirmPurchases(List<PurchaseGroup> groups, List<String> messages,
                                                     List<String> recipeSteps);
}
