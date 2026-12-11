package com.barofarm.ai.recipe.service;

import com.barofarm.ai.ingredient.service.AliasChangeSignal;
import com.barofarm.ai.ingredient.service.IngredientExtractionService;
import com.barofarm.ai.recipe.document.RecipeDocument;
import com.barofarm.ai.recipe.dto.RecipeCreateRequest;
import com.barofarm.ai.recipe.dto.RecipeCreateResponse;
import com.barofarm.ai.recipe.exception.RecipeErrorCode;
import com.barofarm.ai.recipe.repository.RegisteredRecipeRepository;
import com.barofarm.exception.CustomException;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class RecipeRegistrationService {
    private final IngredientExtractionService extraction;
    private final RegisteredRecipeRepository recipes;
    private final AliasChangeSignal signal;

    public RecipeCreateResponse create(UUID author, RecipeCreateRequest request) {
        IngredientExtractionService.Result ingredients;
        try {
            ingredients = extraction.extract(request.ingredientsText(), request.steps());
        } catch (IllegalArgumentException failure) {
            throw new CustomException(RecipeErrorCode.INGREDIENT_EXTRACTION_FAILED);
        }

        String id = RecipeDocument.USER_PREFIX + UUID.randomUUID();
        var recipe = new RecipeDocument(id, request.title(), request.ingredientsText(), request.steps(),
            null, "사용자 등록", "USER", null, 0, null, null, "recipe-ko-v3",
            ingredients.ingredientKeys(), ingredients.stepIngredientKeys(),
            ingredients.ingredientEvidence(), ingredients.stepIngredientEvidence());
        recipes.create(author, recipe);
        signal.changed();
        return new RecipeCreateResponse(id, recipe.ingredientKeys(), recipe.stepIngredientKeys());
    }
}
