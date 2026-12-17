package com.barofarm.ai.recipe.dto;

import com.barofarm.ai.recipe.document.RecipeDocument;
import java.util.List;
import java.util.UUID;

/**
 * 추천 결과와 판단 근거를 담는다. 구매할 상품을 찾지 못한 경우에도 부족한 재료는 ingredientMatches에 남는다.
 *
 * @param reason 추천 성공 여부와 보류·실패 사유
 * @param recipeName 선택한 원문의 제목
 * @param ownedIngredients 원문 재료와 일치하는 장바구니 재료명(중복 제외)
 * @param missingCoreIngredients 원문에서 주재료와 부재료를 구별할 수 없어 항상 빈 목록
 * @param missingRecommendations 부족 재료 중 실제로 권할 상품을 찾은 항목
 * @param instructions 원문의 전체 조리 단계를 번호순으로 연결한 본문
 * @param source 출처 정보. 원문을 선택하지 못하면 null
 * @param ingredients 제공처의 분량과 표기를 보존한 재료표 전문
 * @param ingredientMatches 개별 원문 재료와 보유 상태의 대조 결과
 * @param evidenceSteps 답변의 근거로 선택한 원문 조리 단계
 * @param answer 모델이 작성한 추천 이유. 추천할 수 없으면 서버가 그 이유를 안내한다.
 * @param cartUsed 이 요리에 쓸 수 있는 장바구니 재료명. 같은 재료를 다른 이름으로 담았으면 먼저 나온 이름만 표시한다.
 * @param cartUnused 이름을 확인했지만 요리에 쓰지 않는 장바구니 재료. 사용자가 빼 달라고 한 재료도 포함한다.
 * @param unknownItemIds 상품을 조회할 수 없거나 재료명을 모르는 장바구니 항목의 ID. 상품 ID와 구분한다.
 * @param verifiedConditions 사용자 요청에서 모델이 추출하고 서버가 확인한 필수 재료, 제외 재료와 제외 도구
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
    String answer,
    List<String> cartUsed,
    List<String> cartUnused,
    List<UUID> unknownItemIds,
    List<String> verifiedConditions
) {
    /** 화면에 표시할 원문 출처. recipeId는 공공 원문 식별자이며 servingCount는 제공처가 명시한 경우에만 채운다. */
    public record Source(String recipeId, String sourceKind, String url, String credit, Integer servingCount) {
        public static Source from(RecipeDocument recipe) {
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

    /** 추천할 수 없는 이유를 answer에 담는다. */
    public static RecipeRecommendResponse empty(RecipeRecommendReason reason) {
        return empty(reason, List.of());
    }

    public static RecipeRecommendResponse empty(RecipeRecommendReason reason, List<UUID> unknown) {
        return new RecipeRecommendResponse(reason, "", List.of(), List.of(), List.of(), "",
            null, "", List.of(), List.of(), reason.message(), List.of(), List.of(), unknown, List.of());
    }
}
