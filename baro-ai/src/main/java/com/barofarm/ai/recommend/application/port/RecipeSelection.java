package com.barofarm.ai.recommend.application.port;

import com.barofarm.ai.common.ingredient.IngredientAliases;
import com.barofarm.ai.recommend.domain.RecipeSource;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** 장바구니와 레시피 원문에서 추천을 결정할 때 유스케이스가 사용하는 계약. */
public interface RecipeSelection {
    Optional<Interpretation> interpret(List<CartProduct> cart, List<String> messages);

    Optional<Choice> choose(List<CartProduct> cart, List<String> messages, Interpretation intent,
                            List<RecipeSource> candidates,
                            boolean fullyClassifiedCart);

    Optional<Choice> choose(List<CartProduct> cart, List<String> messages, Interpretation intent,
                            List<RecipeSource> candidates, boolean fullyClassifiedCart, IngredientAliases aliases);

    Map<String, List<PurchaseMatch>> confirmPurchases(List<PurchaseGroup> groups, List<String> messages,
                                                     List<String> recipeSteps);

    /** 대화가 새 요리 추천인지, 직전 레시피에 관한 질문인지, 처리 범위 밖인지 구분한다. */
    enum Intent { RECOMMEND, CURRENT_RECIPE, OUT_OF_SCOPE }

    /** 상품 색인에 검색용 재료명이 있는지 나타낸다. KNOWN인 상품만 원문 검색에 쓴다. */
    enum ItemState { KNOWN, UNKNOWN }

    /** 검색한 원문 중 조건에 맞는 요리가 있는지 나타낸다. NO_MATCH도 유효한 모델 응답이다. */
    enum Status { MATCH, NO_MATCH }

    /** 원문 재료의 보유 상태. 장바구니에서 확인, 집에 보유, 장바구니에 없음, 판단 보류로 구분한다. */
    enum IngredientState { IN_CART, AT_HOME, NOT_FOUND_IN_CART, UNCERTAIN }

    /** INDEX는 저장된 검색용 재료명, NAME은 구매 후보 판매명 인용, NONE은 미확인이다. */
    enum EvidenceField { NAME, NONE, INDEX }

    /**
     * 상품 색인에서 읽은 모델 입력.
     *
     * @param productId 판정 결과를 실제 상품과 대조할 ID
     * @param rawName 인용을 검증할 원래 판매명
     * @param category 상품을 식별할 때 참고하는 쇼핑 분류명
     */
    record CartProduct(String productId, String rawName, String category,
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
    record Item(@JsonProperty(required = true) String productId,
                       @JsonProperty(required = true) ItemState state,
                       @JsonProperty(required = true) String term,
                       @JsonProperty(required = true) EvidenceField evidenceField,
                       @JsonProperty(required = true) String evidence) { }

    /**
     * 부족 재료 하나의 구매 판정 입력.
     *
     * @param ingredientId 이번 요청에서 검색 결과와 판정을 연결하는 키(예: m1)
     * @param searchTerm 손질 조건을 반영한 상품 검색어
     * @param candidates 이 검색어로 찾은 판매 가능 식품
     */
    record PurchaseGroup(String ingredientId, String searchTerm, List<CartProduct> candidates) { }

    /** 판매명 인용을 확인한 구매 후보. productId를 원래 검색 결과에 대조해 상품 카드를 만든다. */
    record PurchaseMatch(@JsonProperty(required = true) String productId,
                                @JsonProperty(required = true) EvidenceField evidenceField,
                                @JsonProperty(required = true) String evidence) { }

    /** 사용자 발화에서 인용한 재료 표기와 검색에 쓸 재료명을 연결한다. */
    record ConditionEvidence(String key, String quote) { }

    /**
     * 장바구니 상품 해석과 사용자가 대화에서 지정한 조건.
     *
     * @param intent 이 발화에서 요청한 작업
     * @param items 입력 상품마다 하나씩 대응하는 재료 판정
     * @param excludedIngredients 요리에서 빼 달라고 한 재료
     * @param homeIngredients 사용자가 집에 있다고 밝힌 재료
     * @param requiredIngredients 요리에 넣어 달라고 한 재료. 집에 있는지는 별도로 확인한다.
     * @param excludedTools 사용자가 쓰고 싶지 않다고 한 조리 도구
     * @param conditionEvidence 발화의 재료 표기가 검색명과 다를 때 확인할 인용
     */
    record Interpretation(@JsonProperty(required = true) Intent intent,
                                 @JsonProperty(required = true) List<Item> items,
                                 @JsonProperty(required = true) List<String> excludedIngredients,
                                 @JsonProperty(required = true) List<String> homeIngredients,
                                 @JsonProperty(required = true) List<String> requiredIngredients,
                                 @JsonProperty(required = true) List<String> excludedTools,
                                 List<ConditionEvidence> conditionEvidence) {
        public Interpretation(Intent intent, List<Item> items, List<String> excluded, List<String> home,
                              List<String> required, List<String> tools) {
            this(intent, items, excluded, home, required, tools, List.of());
        }

        /** 식별한 상품에서 제외 재료를 빼고 원문 검색에 쓸 재료명을 등장 순서대로 한 번씩 반환한다. */
        public List<String> cartTerms() {
            return items.stream().filter(i -> i.state() == ItemState.KNOWN && !excludedIngredients.contains(i.term()))
                .map(Item::term).distinct().toList();
        }
    }

    /**
     * 레시피 원문에 적힌 재료 한 가지와 장바구니를 대조한 결과.
     *
     * @param sourceText 분량과 손질 표현까지 포함한 재료 원문의 인용
     * @param cartId IN_CART로 확인한 장바구니 상품 ID. 다른 상태에서는 빈 문자열
     * @param state 장바구니와 집 재료를 고려한 보유 상태
     * @param searchTerm 부족 재료의 구매 후보를 찾는 검색어. 검색을 보류하면 빈 문자열
     * @param purchaseFormQuote 구매 시 손질 상태를 지정한 사용자 발화의 인용
     */
    record Ingredient(String sourceText, String cartId, IngredientState state, String searchTerm,
                             String purchaseFormQuote) {
        /** 검증을 마친 재료를 만든다. 구매 형태 인용은 검증 후 비운다. */
        public Ingredient(String sourceText, String cartId, IngredientState state, String searchTerm) {
            this(sourceText, cartId, state, searchTerm, "");
        }
    }

    /**
     * 검색한 원문 중 모델이 고른 요리와 선택 근거. NO_MATCH에서는 식별자·목록·답변을 비운다.
     *
     * @param status 원문 선택 성공 또는 조건에 맞는 후보 없음
     * @param recipeId 선택한 원문의 ID
     * @param stepNumbers 답변의 근거가 되는 원문 단계 번호(1부터 시작)
     * @param answer 사용자에게 보여 줄 답변
     * @param ingredients 선택한 원문의 재료별 장바구니 대조 결과
     */
    record Choice(Status status, String recipeId, List<Integer> stepNumbers,
                         String answer, List<Ingredient> ingredients) { }
}
