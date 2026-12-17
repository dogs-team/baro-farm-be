package com.barofarm.ai.recipe.service;

import com.barofarm.ai.ingredient.service.IngredientNames;
import com.barofarm.ai.recipe.schema.RecipeInterpretation;
import com.barofarm.ai.recipe.schema.RecipeInterpretation.CartProduct;
import com.barofarm.ai.recipe.schema.RecipeInterpretation.ConditionEvidence;
import com.barofarm.ai.recipe.schema.RecipeInterpretation.Item;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;

/** 모델이 해석한 조건을 사용자 문장과 대조하고 검색에 쓸 재료명을 정리한다. */
final class RecipeInterpretationValidator {
    private RecipeInterpretationValidator() { }

    /** 장바구니 상품은 서버가 채운다. 모델이 상품을 추가하거나 사용자가 말하지 않은 재료나 도구를 넣으면 거절한다. */
    static Optional<RecipeInterpretation> fromModel(RecipeInterpretation raw, List<String> messages,
            List<Item> indexedItems) {
        if (raw == null || raw.items() == null || !raw.items().isEmpty()) {
            return Optional.empty();
        }
        if (!validConditions(raw, messages)) {
            return Optional.empty();
        }
        return Optional.of(normalize(raw, messages, indexedItems));
    }

    /** 상품 수가 같아도 ID나 순서가 다르면 잘못된 장바구니로 추천할 수 있어 선택 전에 목록 전체를 비교한다. */
    static Optional<RecipeInterpretation> beforeChoice(RecipeInterpretation interpretation, List<String> messages,
            List<CartProduct> cart) {
        if (interpretation == null || interpretation.items() == null || interpretation.items().size() != cart.size()) {
            return Optional.empty();
        }
        if (!validConditions(interpretation, messages)) {
            return Optional.empty();
        }
        List<Item> indexedItems = cart.stream().map(CartProduct::indexedItem).toList();
        if (!indexedItems.equals(interpretation.items())) {
            return Optional.empty();
        }
        return Optional.of(normalize(interpretation, messages, indexedItems));
    }

    private static boolean validConditions(RecipeInterpretation request, List<String> messages) {
        List<ConditionEvidence> evidence = request.conditionEvidence();
        return request.intent() != null
            && validIngredients(request.excludedIngredients(), messages, evidence)
            && validTools(request.excludedTools(), messages)
            && validIngredients(request.homeIngredients(), messages, evidence)
            && validIngredients(request.requiredIngredients(), messages, evidence);
    }

    /** 빈 목록은 조건이 없다는 뜻이다. 목록 자체가 누락되거나 같은 값이 두 번 들어오면 응답을 거절한다. */
    private static boolean missingOrRepeated(List<String> terms) {
        return terms == null || new HashSet<>(terms).size() != terms.size();
    }

    private static boolean validTools(List<String> tools, List<String> messages) {
        if (missingOrRepeated(tools)) {
            return false;
        }
        for (String tool : tools) {
            if (messages.stream().noneMatch(message -> RecipeConditionText.toolMention(message, tool))) {
                return false;
            }
        }
        return true;
    }

    private static boolean validIngredients(List<String> terms, List<String> messages,
            List<ConditionEvidence> evidence) {
        if (missingOrRepeated(terms)) {
            return false;
        }
        for (String term : terms) {
            if (RecipeConditionText.blank(term) || !supportedCondition(term, messages, evidence)) {
                return false;
            }
        }
        return true;
    }

    /** 모델이 재료의 출처로 제시한 문구가 모두 틀리면, 요청에 재료명이 있어도 그 조건을 거절한다. */
    private static boolean supportedCondition(String term, List<String> messages, List<ConditionEvidence> evidence) {
        if (evidence == null) {
            return mentionsIngredient(messages, term);
        }
        boolean hasCitation = false;
        for (ConditionEvidence citation : evidence) {
            if (citation == null || !term.equals(citation.key())) {
                continue;
            }
            hasCitation = true;
            if (validCitation(term, citation.quote(), messages)) {
                return true;
            }
        }
        return !hasCitation && mentionsIngredient(messages, term);
    }

    private static boolean mentionsIngredient(List<String> messages, String ingredient) {
        return messages.stream().anyMatch(message -> RecipeConditionText.contains(message, ingredient));
    }

    private static boolean validCitation(String term, String quote, List<String> messages) {
        if (RecipeConditionText.blank(quote)) {
            return false;
        }
        // '토마토 케첩'을 인용해 생토마토를 제외하면 다른 요리까지 빠진다. 원물과 가공품을 구별한다.
        String expectedForm = IngredientNames.form(IngredientNames.name(term));
        if (!expectedForm.equals(IngredientNames.form(quote))) {
            return false;
        }
        return mentionsIngredient(messages, quote);
    }

    /** 검색에는 통일한 재료명을 쓰고, 원문 선택 전에 다시 검증할 수 있도록 사용자가 쓴 표현도 남긴다. */
    private static RecipeInterpretation normalize(RecipeInterpretation request, List<String> messages,
            List<Item> indexedItems) {
        List<ConditionEvidence> evidence = normalizedCitations(request.conditionEvidence());
        List<String> excluded = normalizeIngredientNames(request.excludedIngredients(), messages, evidence);
        List<String> home = normalizeIngredientNames(request.homeIngredients(), messages, evidence);
        List<String> required = normalizeIngredientNames(request.requiredIngredients(), messages, evidence);

        String preference = verifiedPreference(request.semanticQuery(), messages);
        return new RecipeInterpretation(request.intent(), indexedItems, excluded, home, required,
            request.excludedTools(), evidence, preference);
    }

    private static List<ConditionEvidence> normalizedCitations(List<ConditionEvidence> citations) {
        List<ConditionEvidence> result = new ArrayList<>();
        if (citations == null) {
            return result;
        }
        for (ConditionEvidence citation : citations) {
            if (citation != null) {
                String key = IngredientNames.name(citation.key());
                result.add(new ConditionEvidence(key, citation.quote()));
            }
        }
        return result;
    }

    /** 사용자가 쓰지 않은 선호 문구는 검색에서 뺀다. 확인한 필수·제외 조건은 그대로 쓴다. */
    private static String verifiedPreference(String preference, List<String> messages) {
        if (preference == null) {
            return "";
        }
        for (String message : messages) {
            if (message.contains(preference)) {
                return preference;
            }
        }
        return "";
    }

    /** '다진 마늘'을 '마늘'로 검색하더라도 선택 전에 다시 검증할 수 있도록 원래 표현을 남긴다. */
    private static List<String> normalizeIngredientNames(List<String> terms, List<String> messages,
            List<ConditionEvidence> evidence) {
        List<String> normalizedNames = new ArrayList<>();
        for (String term : terms) {
            String key = IngredientNames.name(term);
            normalizedNames.add(key);
            if (key.equals(term)) {
                continue;
            }
            if (messages.stream().anyMatch(message -> RecipeConditionText.mentions(message, term))) {
                evidence.add(new ConditionEvidence(key, term));
            }
        }
        return normalizedNames.stream().distinct().toList();
    }
}
