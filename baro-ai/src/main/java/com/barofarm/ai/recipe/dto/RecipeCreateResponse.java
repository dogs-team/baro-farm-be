package com.barofarm.ai.recipe.dto;

import java.util.List;

public record RecipeCreateResponse(String recipeId, List<String> ingredientKeys, List<String> stepIngredientKeys) { }
