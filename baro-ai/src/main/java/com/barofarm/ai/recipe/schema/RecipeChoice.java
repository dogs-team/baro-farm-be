package com.barofarm.ai.recipe.schema;

import java.util.List;

/**
 * 검색한 원문 중 모델이 고른 요리와 선택 근거. NO_MATCH에서는 식별자·목록·답변을 비운다.
 *
 * @param status 원문 선택 성공 또는 조건에 맞는 후보 없음
 * @param recipeId 선택한 원문의 ID
 * @param stepNumbers 답변의 근거가 되는 원문 단계 번호(1부터 시작)
 * @param answer 사용자에게 보여 줄 답변
 * @param ingredients 선택한 원문의 재료별 장바구니 대조 결과
 */
public record RecipeChoice(Status status, String recipeId, List<Integer> stepNumbers,
                     String answer, List<Ingredient> ingredients) {

    /** 검색한 원문 중 조건에 맞는 요리가 있는지 나타낸다. NO_MATCH도 유효한 모델 응답이다. */
    public enum Status { MATCH, NO_MATCH }

    /** 원문 재료의 보유 상태. 장바구니에서 확인, 집에 보유, 장바구니에 없음, 판단 보류로 구분한다. */
    public enum IngredientState { IN_CART, AT_HOME, NOT_FOUND_IN_CART, UNCERTAIN }

    /**
     * 레시피 원문에 적힌 재료 한 가지와 장바구니를 대조한 결과.
     *
     * @param sourceText 분량과 손질 표현까지 포함한 재료 원문의 인용
     * @param cartId IN_CART로 확인한 장바구니 상품 ID. 다른 상태에서는 빈 문자열
     * @param state 장바구니와 집 재료를 고려한 보유 상태
     * @param searchTerm 부족 재료의 구매 후보를 찾는 검색어. 검색을 보류하면 빈 문자열
     * @param purchaseFormQuote 구매 시 손질 상태를 지정한 사용자 발화의 인용
     */
    public record Ingredient(String sourceText, String cartId, IngredientState state, String searchTerm,
                             String purchaseFormQuote) {
        /** 검증을 마친 재료를 만든다. 구매 형태 인용은 검증 후 비운다. */
        public Ingredient(String sourceText, String cartId, IngredientState state, String searchTerm) {
            this(sourceText, cartId, state, searchTerm, "");
        }
    }
}
