package com.barofarm.ai.recipe.schema;

import com.barofarm.ai.ingredient.service.IngredientAliases;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 사용자 요청에서 확인한 요리 조건과 장바구니 상품별 재료를 검색에 전달한다.
 *
 * @param intent 사용자가 요리 추천을 요청했는지 여부
 * @param items 모델 응답에서는 빈 목록, 검증 후에는 판매 가능한 상품별 재료 판정
 * @param excludedIngredients 요리에서 빼 달라고 한 재료
 * @param homeIngredients 사용자가 집에 있다고 밝힌 재료
 * @param requiredIngredients 요리에 넣어 달라고 한 재료. 집에 있는지는 별도로 확인한다.
 * @param excludedTools 사용자가 쓰고 싶지 않다고 한 조리 도구
 * @param semanticQuery '얼큰한 국물'처럼 사용자가 원하는 요리를 설명한 문구. 없으면 빈 문자열
 * @param conditionEvidence 검색용 재료명과 사용자가 실제로 쓴 표현을 연결한 목록
 */
public record RecipeInterpretation(@JsonProperty(required = true) Intent intent,
                             @JsonProperty(required = true) List<Item> items,
                             @JsonProperty(required = true) List<String> excludedIngredients,
                             @JsonProperty(required = true) List<String> homeIngredients,
                             @JsonProperty(required = true) List<String> requiredIngredients,
                             @JsonProperty(required = true) List<String> excludedTools,
                             List<ConditionEvidence> conditionEvidence,
                             @JsonProperty(required = true) String semanticQuery) {
    public RecipeInterpretation(Intent intent, List<Item> items, List<String> excluded, List<String> home,
                          List<String> required, List<String> tools, List<ConditionEvidence> evidence) {
        this(intent, items, excluded, home, required, tools, evidence, "");
    }

    public RecipeInterpretation(Intent intent, List<Item> items, List<String> excluded, List<String> home,
                          List<String> required, List<String> tools) {
        this(intent, items, excluded, home, required, tools, List.of());
    }

    /** 같은 재료명은 한 번만 남긴다. '계란'과 '달걀'처럼 이름이 다르면 여기서는 둘 다 남긴다. */
    public List<String> cartTerms() {
        Set<String> terms = new LinkedHashSet<>();
        for (Item item : items) {
            if (item.state() == ItemState.KNOWN && !excludedIngredients.contains(item.term())) {
                terms.add(item.term());
            }
        }
        return terms.stream().toList();
    }

    public enum Intent { RECOMMEND, OUT_OF_SCOPE }

    /** 상품 색인에 검색용 재료명이 있는지 나타낸다. KNOWN인 상품만 원문 검색에 쓴다. */
    public enum ItemState { KNOWN, UNKNOWN }

    /**
     * 레시피를 고르는 모델에는 상품 ID, 판매명과 쇼핑 분류만 상품 정보로 보낸다.
     * 재료명은 {@link #indexedItem()}으로 따로 전달하고 상품별 판정 근거는 서버에서만 확인한다.
     *
     * @param productId 판정 결과를 실제 상품과 대조할 ID
     * @param rawName 요리에 맞는 용도의 상품인지 확인할 때 쓰는 판매명
     * @param category 상품의 쇼핑 분류명
     * @param normalizedIngredientName 상품 검색용으로 저장한 재료명
     * @param proof 재료명을 정할 때 사용한 판매명, 분류와 인용 문구 등. 기록이 없으면 null
     */
    public record CartProduct(String productId, String rawName, String category,
                              @JsonIgnore String normalizedIngredientName,
                              @JsonIgnore IngredientAliases.ProductProof proof) {
        public CartProduct(String productId, String rawName, String category, String name) {
            this(productId, rawName, category, name, null);
        }

        public boolean confirmedFor(String name, IngredientAliases aliases) {
            return aliases.productConfirmed(name, productId, normalizedIngredientName, proof);
        }

        public CartProduct(String productId, String rawName, String category) {
            this(productId, rawName, category, null);
        }

        /** 상품 색인에 재료명이 없으면 판매명으로 추측하지 않고 UNKNOWN으로 남긴다. */
        public Item indexedItem() {
            if (normalizedIngredientName == null || normalizedIngredientName.isBlank()) {
                return new Item(productId, ItemState.UNKNOWN, "", EvidenceField.NONE, "");
            }
            return new Item(productId, ItemState.KNOWN, normalizedIngredientName, EvidenceField.INDEX,
                normalizedIngredientName);
        }
    }

    /**
     * 장바구니 상품 한 개에 대한 재료 판정.
     *
     * @param productId 입력 상품의 ID
     * @param state 재료를 식별했으면 KNOWN
     * @param term 원문을 찾을 일반 재료명. UNKNOWN이면 빈 문자열
     * @param evidenceField 인용한 필드. UNKNOWN이면 NONE
     * @param evidence 상품 색인에 저장한 검색용 재료명. UNKNOWN이면 빈 문자열
     */
    public record Item(@JsonProperty(required = true) String productId,
                       @JsonProperty(required = true) ItemState state,
                       @JsonProperty(required = true) String term,
                       @JsonProperty(required = true) EvidenceField evidenceField,
                       @JsonProperty(required = true) String evidence) { }

    /** '다진 마늘'이라고 요청한 경우 검색할 이름은 '마늘', 사용자가 쓴 문구는 '다진 마늘'이다. */
    public record ConditionEvidence(String key, String quote) { }
}
