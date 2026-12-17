package com.barofarm.ai.recipe.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.barofarm.ai.ingredient.service.IngredientAliases;
import com.barofarm.ai.recipe.document.RecipeDocument;
import com.barofarm.ai.recipe.schema.RecipeChoice.Ingredient;
import com.barofarm.ai.recipe.schema.RecipeChoice.IngredientState;
import com.barofarm.ai.recipe.schema.RecipeChoice.Status;
import com.barofarm.ai.recipe.schema.RecipeInterpretation;
import com.barofarm.ai.recipe.schema.RecipeInterpretation.CartProduct;
import com.barofarm.ai.recipe.schema.RecipeInterpretation.Intent;
import com.barofarm.ai.recipe.schema.SourceSelection;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class CartIngredientMatcherTest {
    private final RecipeDocument salad = new RecipeDocument("R", "연어 샐러드", "양파 반 개, 감자 1개, 횟감용 연어 100g",
        List.of("재료를 썰어 섞는다."), "local", "시험", "mfds", "abc", 1, null, null, "ko-v2",
        List.of("양파", "감자", "연어"), List.of(), List.of(
            new RecipeDocument.Evidence("양파", "양파 반 개", "INGREDIENT"),
            new RecipeDocument.Evidence("감자", "감자 1개", "INGREDIENT"),
            new RecipeDocument.Evidence("연어", "횟감용 연어 100g", "INGREDIENT")), List.of());
    private final CartProduct potato = new CartProduct("P", "햇감자", "감자", "감자");
    private final CartProduct grilled = new CartProduct("G", "구이용 연어", "생선", "연어");
    private final CartProduct fresh = new CartProduct("F", "횟감용 연어", "생선", "연어");
    private final Ingredient unknown = new Ingredient("횟감용 연어 100g", "", IngredientState.UNCERTAIN, "");
    private final IngredientAliases dictionary = new IngredientAliases(1, List.of());

    @Test
    @DisplayName("같은 연어라도 가열용만 있으면 미확인 상태를 유지하고 구매 검색어를 만들지 않는다")
    void incompatibleProductIsNotMissing() {
        assertThat(resolveSalmon(List.of(grilled))).isEqualTo(unknown);
    }

    @Test
    @DisplayName("두 상품 중 횟감으로 쓸 수 있는 상품이 하나면 그 상품 ID를 연결한다")
    void selectsOnlyUsableProduct() {
        assertThat(resolveSalmon(List.of(grilled, fresh)))
            .isEqualTo(new Ingredient(unknown.sourceText(), "F", IngredientState.IN_CART, ""));
    }

    @Test
    @DisplayName("사용할 수 있는 상품이 둘이면 임의로 하나를 고르지 않는다")
    void multipleUsableProductsRemainUncertain() {
        var another = new CartProduct("A", "생식용 연어", "생선", "연어");
        assertThat(resolveSalmon(List.of(fresh, another))).isEqualTo(unknown);
    }

    private Ingredient resolveSalmon(List<CartProduct> cart) {
        return CartIngredientMatcher.resolve(unknown, salad, cart, entry -> false, dictionary);
    }

    @Test
    @DisplayName("보유 재료와 부족한 필수 재료를 먼저 담고 나머지 재료는 뒤에 붙인다")
    void requiredIngredientPrecedesRemainingIngredients() {
        var intent = new RecipeInterpretation(Intent.RECOMMEND, List.of(potato.indexedItem()),
            List.of(), List.of(), List.of("연어"), List.of());
        var selection = new SourceSelection(Status.MATCH, "R", List.of(1), "감자를 쓸 수 있어요.");

        var choice = RecipeChoiceValidator.fromSource(selection, intent, List.of(salad),
            List.of("연어는 꼭 넣어 줘"), List.of(potato), true, dictionary).orElseThrow();

        assertThat(choice.ingredients()).containsExactly(
            new Ingredient("감자 1개", "P", IngredientState.IN_CART, ""),
            new Ingredient("횟감용 연어 100g", "", IngredientState.NOT_FOUND_IN_CART, "연어"),
            new Ingredient("양파 반 개", "", IngredientState.NOT_FOUND_IN_CART, "양파"));
    }

    @Test
    @DisplayName("쓸 수 있는 장바구니 상품이 없을 때 사전 적용 여부에 따라 검증 실패와 선택 보류를 구분한다")
    void distinguishesRejectedChoiceFromNoMatch() {
        var intent = new RecipeInterpretation(Intent.RECOMMEND, List.of(grilled.indexedItem()),
            List.of(), List.of(), List.of(), List.of());
        var selection = new SourceSelection(Status.MATCH, "R", List.of(1), "연어 샐러드예요.");

        assertThat(RecipeChoiceValidator.fromSource(selection, intent, List.of(salad), List.of(),
            List.of(grilled), true, IngredientAliases.EMPTY)).isEmpty();
        assertThat(RecipeChoiceValidator.fromSource(selection, intent, List.of(salad), List.of(),
            List.of(grilled), true, dictionary)).contains(RecipeChoiceValidator.NO_MATCH);
    }
}
