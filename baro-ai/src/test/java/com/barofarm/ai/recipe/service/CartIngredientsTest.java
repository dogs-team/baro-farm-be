package com.barofarm.ai.recipe.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.barofarm.ai.ingredient.service.IngredientAliases;
import com.barofarm.ai.recipe.dto.CartItemInfo;
import com.barofarm.ai.recipe.schema.RecipeInterpretation;
import com.barofarm.ai.recipe.schema.RecipeInterpretation.CartProduct;
import com.barofarm.ai.recipe.schema.RecipeInterpretation.Intent;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class CartIngredientsTest {
    @Test
    @DisplayName("계란과 달걀 상품을 모두 남기고 장바구니 응답에서 처음 나온 이름으로만 검색한다")
    void keepsBothProductsAndSearchesOncePerIngredient() {
        var eggs = new CartItemInfo(UUID.randomUUID(), UUID.randomUUID(), "계란 10구");
        var anotherPack = new CartItemInfo(UUID.randomUUID(), UUID.randomUUID(), "달걀 6구");
        var bundle = new CartItemInfo(UUID.randomUUID(), UUID.randomUUID(), "혼합 꾸러미");
        var firstProduct = new CartProduct(eggs.productId().toString(), eggs.productName(), "축산", "계란");
        var secondProduct = new CartProduct(anotherPack.productId().toString(), anotherPack.productName(), "축산", "달걀");
        var unidentified = new CartProduct(bundle.productId().toString(), bundle.productName(), "기타");
        var aliases = new IngredientAliases(1, List.of(List.of("계란", "달걀")));

        var ingredients = CartIngredients.from(List.of(eggs, anotherPack, bundle),
            List.of(secondProduct, unidentified, firstProduct), aliases);

        assertThat(ingredients.identifiedProducts()).containsExactly(firstProduct, secondProduct);
        assertThat(ingredients.ingredientNames()).containsExactly("계란");
        assertThat(ingredients.unidentifiedCartItemIds()).containsExactly(bundle.itemId());
    }

    @Test
    @DisplayName("달걀을 제외하면 계란은 검색에서 빠지지만 미사용 재료로 표시할 수 있게 남긴다")
    void excludedAliasFiltersOnlySearchNames() {
        var eggs = new CartItemInfo(UUID.randomUUID(), UUID.randomUUID(), "계란");
        var potato = new CartItemInfo(UUID.randomUUID(), UUID.randomUUID(), "감자");
        var products = List.of(
            new CartProduct(eggs.productId().toString(), "계란", "축산", "계란"),
            new CartProduct(potato.productId().toString(), "감자", "채소", "감자"));
        var aliases = new IngredientAliases(1, List.of(List.of("계란", "달걀")));
        var basket = CartIngredients.from(List.of(eggs, potato), products, aliases);
        var request = new RecipeInterpretation(Intent.RECOMMEND, List.of(), List.of("달걀"),
            List.of(), List.of(), List.of());

        assertThat(basket.searchableIngredientNames(request)).containsExactly("감자");
        assertThat(basket.ingredientNames()).containsExactly("계란", "감자");
    }
}
