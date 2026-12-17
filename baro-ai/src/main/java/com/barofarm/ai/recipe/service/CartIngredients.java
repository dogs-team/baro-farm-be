package com.barofarm.ai.recipe.service;

import com.barofarm.ai.ingredient.service.IngredientAliases;
import com.barofarm.ai.recipe.document.RecipeDocument;
import com.barofarm.ai.recipe.dto.CartItemInfo;
import com.barofarm.ai.recipe.schema.RecipeInterpretation;
import com.barofarm.ai.recipe.schema.RecipeInterpretation.CartProduct;
import com.barofarm.ai.recipe.schema.RecipeInterpretation.ItemState;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** 장바구니에서 재료명을 확인한 상품을 모아 레시피 검색과 사용 여부 판정에 쓴다. */
record CartIngredients(
    List<CartProduct> identifiedProducts,
    List<String> ingredientNames,
    List<UUID> unidentifiedCartItemIds,
    IngredientAliases ingredientAliases
) {
    static CartIngredients from(List<CartItemInfo> items, List<CartProduct> cartProducts,
            IngredientAliases ingredientAliases) {
        Map<String, CartProduct> identifiedById = new HashMap<>();
        for (CartProduct product : cartProducts) {
            if (product.indexedItem().state() == ItemState.KNOWN) {
                identifiedById.put(product.productId(), product);
            }
        }

        List<CartProduct> identifiedProducts = new ArrayList<>();
        List<String> ingredientNames = new ArrayList<>();
        List<UUID> unidentifiedCartItemIds = new ArrayList<>();
        // 품절 등으로 상품 조회에서 빠진 항목도 응답에 남기기 위해 원래 장바구니를 순회한다.
        for (CartItemInfo item : items) {
            CartProduct product = identifiedById.get(String.valueOf(item.productId()));
            if (product == null) {
                unidentifiedCartItemIds.add(item.itemId());
                continue;
            }
            identifiedProducts.add(product);
            String name = product.normalizedIngredientName();
            // 사전에서 계란과 달걀이 같은 재료라면 장바구니에 먼저 나온 이름만 검색에 쓴다.
            if (!containsSameIngredient(name, ingredientNames, ingredientAliases)) {
                ingredientNames.add(name);
            }
        }
        return new CartIngredients(identifiedProducts, ingredientNames, unidentifiedCartItemIds, ingredientAliases);
    }

    private static boolean containsSameIngredient(String name, List<String> ingredients,
            IngredientAliases ingredientAliases) {
        for (String ingredient : ingredients) {
            if (ingredientAliases.matches(name, ingredient)) {
                return true;
            }
        }
        return false;
    }

    /** 사전에서 계란과 달걀이 같은 재료라면 '계란은 필수, 달걀은 제외'를 만족할 요리는 없다. */
    List<String> searchableIngredientNames(RecipeInterpretation intent) {
        List<String> excluded = intent.excludedIngredients();
        for (String required : intent.requiredIngredients()) {
            if (containsSameIngredient(required, excluded, ingredientAliases)) {
                return List.of();
            }
        }

        // 제외한 재료도 미사용 목록에 표시해야 하므로 원래 목록은 보존한다.
        List<String> remaining = new ArrayList<>();
        for (String name : ingredientNames) {
            if (!containsSameIngredient(name, excluded, ingredientAliases)) {
                remaining.add(name);
            }
        }
        return List.copyOf(remaining);
    }

    /** 검색 순위를 유지하면서 실제 장바구니 상품을 하나라도 쓸 수 있는 요리만 남긴다. */
    List<RecipeDocument> usableRecipes(List<RecipeDocument> searchResults, RecipeInterpretation intent) {
        List<RecipeDocument> candidates = new ArrayList<>();
        for (RecipeDocument recipe : searchResults) {
            if (RecipeChoiceValidator.conflictsWithConditions(recipe, intent, ingredientAliases)) {
                continue;
            }
            if (!usedIngredientNames(recipe).isEmpty()) {
                candidates.add(recipe);
            }
        }
        return List.copyOf(candidates);
    }

    /** 동의어는 레시피에 쓰인 이름 대신 장바구니에서 먼저 나온 이름으로 표시한다. */
    List<String> usedIngredientNames(RecipeDocument recipe) {
        if (recipe.ingredientEvidence() == null) {
            return List.of();
        }
        List<String> usedIngredients = new ArrayList<>();
        for (String name : ingredientNames) {
            if (canUseIngredient(name, recipe)) {
                usedIngredients.add(name);
            }
        }
        return List.copyOf(usedIngredients);
    }

    private boolean canUseIngredient(String name, RecipeDocument recipe) {
        for (RecipeDocument.Evidence evidence : recipe.ingredientEvidence()) {
            if (!ingredientAliases.matches(name, evidence.key())) {
                continue;
            }
            if (!recipe.hasIndexedQuote(evidence.quote())) {
                continue;
            }
            if (hasUsableProduct(evidence, recipe)) {
                return true;
            }
        }
        return false;
    }

    /** 같은 생선도 가열 전용 상품은 횟감으로 쓸 수 없다. 일치하는 상품 중 하나라도 용도에 맞으면 된다. */
    private boolean hasUsableProduct(RecipeDocument.Evidence evidence, RecipeDocument recipe) {
        for (CartProduct product : identifiedProducts) {
            if (!ingredientAliases.matches(evidence.key(), product.normalizedIngredientName())) {
                continue;
            }
            if (!product.confirmedFor(evidence.key(), ingredientAliases)) {
                continue;
            }
            if (recipe.usableCartProduct(evidence.quote(), product.rawName(), ingredientAliases)) {
                return true;
            }
        }
        return false;
    }
}
