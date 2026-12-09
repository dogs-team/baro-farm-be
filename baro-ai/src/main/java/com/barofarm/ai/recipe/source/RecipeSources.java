package com.barofarm.ai.recipe.source;

import com.barofarm.ai.ingredient.IngredientAliases;
import java.util.List;
import java.util.Optional;

public interface RecipeSources {
    List<RecipeSource> search(List<String> cart, List<String> excluded, List<String> required,
                              String excludedRecipeId, IngredientAliases aliases);

    Optional<RecipeSource> findById(String recipeId);

    List<RecipeSource> search(List<String> cart, List<String> excluded, List<String> required, String excludedRecipeId);
}
