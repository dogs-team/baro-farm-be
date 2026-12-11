package com.barofarm.ai.recipe.schema;

import com.barofarm.ai.ingredient.service.IngredientAliases;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;

/**
 * 장바구니 상품 해석과 사용자가 대화에서 지정한 조건.
 *
 * @param intent 이 발화에서 요청한 작업
 * @param items 입력 상품마다 하나씩 대응하는 재료 판정
 * @param excludedIngredients 요리에서 빼 달라고 한 재료
 * @param homeIngredients 사용자가 집에 있다고 밝힌 재료
 * @param requiredIngredients 요리에 넣어 달라고 한 재료. 집에 있는지는 별도로 확인한다.
 * @param excludedTools 사용자가 쓰고 싶지 않다고 한 조리 도구
 * @param purchaseTarget 단순 구매 조회에서 사용자가 말한 대상 재료
 * @param conditionEvidence 발화의 재료 표기가 검색명과 다를 때 확인할 인용
 */
public record RecipeInterpretation(@JsonProperty(required = true) Intent intent,
                             @JsonProperty(required = true) List<Item> items,
                             @JsonProperty(required = true) List<String> excludedIngredients,
                             @JsonProperty(required = true) List<String> homeIngredients,
                             @JsonProperty(required = true) List<String> requiredIngredients,
                             @JsonProperty(required = true) List<String> excludedTools,
                             List<ConditionEvidence> conditionEvidence,
                             @JsonProperty(required = true) String purchaseTarget) {
    public RecipeInterpretation(Intent intent, List<Item> items, List<String> excluded, List<String> home,
                          List<String> required, List<String> tools, List<ConditionEvidence> evidence) {
        this(intent, items, excluded, home, required, tools, evidence, "");
    }

    public RecipeInterpretation(Intent intent, List<Item> items, List<String> excluded, List<String> home,
                          List<String> required, List<String> tools) {
        this(intent, items, excluded, home, required, tools, List.of());
    }

    @JsonIgnore
    public boolean isIngredientLookup() {
        return intent == Intent.MISSING_INGREDIENTS || intent == Intent.PURCHASE_INGREDIENT;
    }

    /** 식별한 상품에서 제외 재료를 빼고 원문 검색에 쓸 재료명을 등장 순서대로 한 번씩 반환한다. */
    public List<String> cartTerms() {
        return items.stream().filter(i -> i.state() == ItemState.KNOWN && !excludedIngredients.contains(i.term()))
            .map(Item::term).distinct().toList();
    }

    /** 대화가 새 요리 추천인지, 직전 레시피에 관한 질문인지, 처리 범위 밖인지 구분한다. */
    public enum Intent {
        RECOMMEND, CURRENT_RECIPE, MISSING_INGREDIENTS, PURCHASE_INGREDIENT, ANOTHER_RECIPE, OUT_OF_SCOPE
    }

    /** 상품 색인에 검색용 재료명이 있는지 나타낸다. KNOWN인 상품만 원문 검색에 쓴다. */
    public enum ItemState { KNOWN, UNKNOWN }

    /**
     * 상품 색인에서 읽은 모델 입력.
     *
     * @param productId 판정 결과를 실제 상품과 대조할 ID
     * @param rawName 인용을 검증할 원래 판매명
     * @param category 상품을 식별할 때 참고하는 쇼핑 분류명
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

        public Item indexedItem() {
            if (normalizedIngredientName == null || normalizedIngredientName.isBlank()) {
                return new Item(productId, ItemState.UNKNOWN, "", EvidenceField.NONE, "");
            }
            return new Item(productId, ItemState.KNOWN, normalizedIngredientName, EvidenceField.INDEX,
                normalizedIngredientName);
        }

        /** 판매명에 인용문이 그대로 들어 있고 모델이 근거 필드를 NAME으로 지정했을 때만 참이다. */
        public boolean containsQuote(EvidenceField field, String quote) {
            return field == EvidenceField.NAME && quote != null && !quote.isBlank()
                && rawName != null && rawName.contains(quote);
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

    /** 사용자 발화에서 인용한 재료 표기와 검색에 쓸 재료명을 연결한다. */
    public record ConditionEvidence(String key, String quote) { }
}
