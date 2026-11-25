package com.barofarm.ai.recommend.application.dto;

import com.barofarm.ai.recommend.domain.RecipeSource;
import java.util.List;

/**
 * 장바구니 추천과 후속 질문에 공통으로 반환하는 레시피 응답.
 *
 * @param reason 추천 성공 여부와 보류·실패 사유
 * @param recipeName 선택한 원문의 제목
 * @param ownedIngredients 원문 재료와 일치하는 장바구니 재료명(중복 제외)
 * @param missingCoreIngredients 기존 응답의 부족 핵심 재료 목록. 원문에 주재료 구분이 없어 빈 목록으로 둔다.
 * @param missingRecommendations 부족 재료 중 실제로 권할 상품을 찾은 항목
 * @param instructions 원문의 전체 조리 단계를 번호순으로 연결한 본문
 * @param source 출처 정보. 원문을 선택하지 못하면 null
 * @param ingredients 제공처의 분량과 표기를 보존한 재료표 전문
 * @param ingredientMatches 개별 원문 재료와 보유 상태의 대조 결과
 * @param evidenceSteps 답변의 근거로 선택한 원문 조리 단계
 * @param answer 사용자 질문에 대한 답변 또는 추천을 제공하지 못한 이유
 */
public record RecipeRecommendResponse(
    RecipeRecommendReason reason,
    String recipeName,
    List<String> ownedIngredients,
    List<String> missingCoreIngredients,
    List<IngredientRecommendResponse> missingRecommendations,
    String instructions,
    Source source,
    String ingredients,
    List<IngredientMatch> ingredientMatches,
    List<EvidenceStep> evidenceSteps,
    String answer
) {
    /** 화면에 표시할 원문 출처. recipeId는 후속 질문에서 같은 요리를 다시 읽는 키이며 servingCount는 제공처가 명시한 경우에만 채운다. */
    public record Source(String recipeId, String sourceKind, String url, String credit, Integer servingCount) {
        /** 색인된 원문에서 식별자, 제공처, 주소, 출처 표기와 기준 인분을 옮긴다. */
        public static Source from(RecipeSource recipe) {
            return new Source(recipe.recipeId(), recipe.sourceKind(), recipe.sourceUrl(),
                recipe.sourceCredit(), recipe.servingCount());
        }
    }

    /**
     * 화면에서 재료별 보유·구매 상태를 표시하는 항목.
     *
     * @param sourceText 분량을 포함한 원문 재료 구절
     * @param cartId 장바구니에서 확인한 상품 ID. 해당 상품이 없으면 빈 문자열
     * @param state 원문 재료의 보유 상태 코드
     * @param searchTerm 부족한 재료를 구매하기 위한 검색어. 검색을 보류하면 빈 문자열
     */
    public record IngredientMatch(String sourceText, String cartId, String state, String searchTerm) { }
    /** 답변의 근거가 된 원문 조리 단계. number는 1부터 시작하고 text는 그 번호의 원문이다. */
    public record EvidenceStep(int number, String text) { }

    /** 원문이 없을 때 목록은 비우고, 화면에 표시할 사유 메시지를 answer에 담는다. */
    public static RecipeRecommendResponse empty(RecipeRecommendReason reason) {
        return new RecipeRecommendResponse(reason, "", List.of(), List.of(), List.of(), "",
            null, "", List.of(), List.of(), reason.message());
    }
}
