package com.barofarm.ai.recommend.application.port;

import com.barofarm.ai.common.ingredient.IngredientAliases;
import com.barofarm.ai.recommend.domain.RecipeSource;
import java.util.List;
import java.util.Optional;

public interface RecipeSources {
    List<RecipeSource> search(List<String> cart, List<String> excluded, List<String> required,
                              String excludedRecipeId, IngredientAliases aliases);

    Optional<RecipeSource> findById(String recipeId);

    List<RecipeSource> search(List<String> cart, List<String> excluded, List<String> required, String excludedRecipeId);
}
