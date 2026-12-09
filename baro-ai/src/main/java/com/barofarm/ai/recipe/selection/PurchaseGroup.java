package com.barofarm.ai.recipe.selection;

import com.barofarm.ai.recipe.selection.Interpretation.CartProduct;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;

/**
 * 부족 재료 하나의 구매 판정 입력.
 *
 * @param ingredientId 이번 요청에서 검색 결과와 판정을 연결하는 키(예: m1)
 * @param searchTerm 손질 조건을 반영한 상품 검색어
 * @param candidates 이 검색어로 찾은 판매 가능 식품
 */
public record PurchaseGroup(String ingredientId, String searchTerm, List<CartProduct> candidates) {

    /** 판매명 인용을 확인한 구매 후보. productId를 원래 검색 결과에 대조해 상품 카드를 만든다. */
    public record PurchaseMatch(@JsonProperty(required = true) String productId,
                                @JsonProperty(required = true) EvidenceField evidenceField,
                                @JsonProperty(required = true) String evidence) { }
}
