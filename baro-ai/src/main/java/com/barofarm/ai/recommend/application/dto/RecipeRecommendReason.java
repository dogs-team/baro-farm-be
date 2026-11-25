package com.barofarm.ai.recommend.application.dto;

/** 정상 추천과 보류, 외부 서비스 실패를 구분하는 코드. */
public enum RecipeRecommendReason {
    OK(""),
    EMPTY_CART("장바구니에 요리할 재료를 먼저 담아 주세요."),
    NO_ELIGIBLE_ITEMS("사용할 수 있는 장바구니 상품을 확인하지 못했어요."),
    /** 색인 시점에 재료명을 추출하던 이전 방식의 응답 코드. 과거 평가 기록을 해석할 때 쓰인다. */
    INGREDIENTS_NOT_INDEXED("색인에 상품 재료명이 없어요."),
    NO_IDENTIFIED_INGREDIENT("담은 상품에서 요리에 쓸 재료를 확인하지 못했어요."),
    NO_RECIPE_MATCH("장바구니 재료와 겹치는 레시피를 찾지 못했어요."),
    NO_CONDITION_MATCH("이번 장바구니에서 쓸 재료와 요청 조건을 함께 만족하는 요리를 확인하지 못했어요."),
    GENERATION_FAILED("이번에는 원문에 근거한 답변을 만들지 못했어요."),
    UPSTREAM_ERROR("지금은 장바구니나 레시피를 조회할 수 없어요. 잠시 후 다시 시도해 주세요.");

    /** 추천 결과가 비었을 때 응답의 answer에 넣을 사용자 안내 문구. */
    private final String message;

    /** 응답 코드에 대응하는 사용자 안내 문구를 연결한다. */
    RecipeRecommendReason(String message) {
        this.message = message;
    }

    /** 화면에 보여 줄 안내 문구를 반환한다. OK는 원문 기반 답변을 별도로 채우므로 빈 문자열이다. */
    public String message() {
        return message;
    }
}
