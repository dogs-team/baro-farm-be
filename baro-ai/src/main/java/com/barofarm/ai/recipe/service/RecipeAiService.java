package com.barofarm.ai.recipe.service;

import com.barofarm.ai.common.llm.LlmCallKind;
import com.barofarm.ai.common.llm.LlmGateway;
import com.barofarm.ai.ingredient.prompt.IngredientPrompts;
import com.barofarm.ai.ingredient.service.IngredientAliases;
import com.barofarm.ai.recipe.document.RecipeDocument;
import com.barofarm.ai.recipe.prompt.RecipePrompts;
import com.barofarm.ai.recipe.schema.RecipeChoice;
import com.barofarm.ai.recipe.schema.RecipeInterpretation;
import com.barofarm.ai.recipe.schema.RecipeInterpretation.CartProduct;
import com.barofarm.ai.recipe.schema.RecipeInterpretation.Intent;
import com.barofarm.ai.recipe.schema.RecipeInterpretation.Item;
import com.barofarm.ai.recipe.schema.SourceSelection;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** 사용자 요청을 해석하고, 검색한 후보 중 요리 한 편과 추천 이유를 모델에 요청한다. */
@Component
public class RecipeAiService {
    private record PromptStep(int number, String text) { }

    private static final ObjectMapper JSON = new ObjectMapper();

    private final LlmGateway gateway;
    private final String choiceModel;

    public RecipeAiService(LlmGateway gateway, @Value("${baro.recipe.choice.model:}") String choiceModel) {
        this.gateway = gateway;
        this.choiceModel = choiceModel;
    }

    /** 모델은 요청 조건만 해석한다. 상품별 재료는 서버가 색인에서 확인한 값으로 채운다. */
    public Optional<RecipeInterpretation> interpretSingle(List<CartProduct> cart, String query) {
        if (cart.isEmpty() || query == null || query.isBlank()) {
            return Optional.empty();
        }
        List<String> messages = List.of(query.strip());
        List<Item> indexedItems = cart.stream().map(CartProduct::indexedItem).toList();
        String prompt = IngredientPrompts.EXTRACT_NAMES + "\n" + RecipePrompts.INTERPRET_CART
            + "\n장바구니 재료 " + json(indexedItems) + "\n발화 " + json(messages);
        Optional<RecipeInterpretation> response = gateway.call(LlmCallKind.INTERACTIVE, prompt,
            RecipeInterpretation.class);
        if (response.isEmpty()) {
            return Optional.empty();
        }
        return RecipeInterpretationValidator.fromModel(response.get(), messages, indexedItems);
    }

    public Optional<RecipeChoice> choose(List<CartProduct> cart, List<String> messages,
                                         RecipeInterpretation interpretation, List<RecipeDocument> candidates) {
        return choose(cart, messages, interpretation, candidates, false);
    }

    public Optional<RecipeChoice> choose(List<CartProduct> cart, List<String> messages,
                                         RecipeInterpretation interpretation, List<RecipeDocument> candidates,
                                         boolean fullyClassifiedCart) {
        return choose(cart, messages, interpretation, candidates, fullyClassifiedCart, IngredientAliases.EMPTY);
    }

    /**
     * 후보 한 편의 ID, 추천 이유와 근거 단계 번호를 한 번에 요청하고 원문에 대조한다.
     *
     * @param fullyClassifiedCart 장바구니 상품이 모두 판매 가능하고 재료명까지 식별됐는지 여부
     * @param aliases 검색 때 사용한 동의어 사전
     * @return 검증한 선택 결과. 적합한 후보가 없으면 NO_MATCH, 호출이나 검증에 실패하면 빈 Optional
     */
    public Optional<RecipeChoice> choose(List<CartProduct> cart, List<String> messages,
                                         RecipeInterpretation interpretation, List<RecipeDocument> candidates,
                                         boolean fullyClassifiedCart, IngredientAliases aliases) {
        Optional<RecipeInterpretation> checked = RecipeInterpretationValidator.beforeChoice(
            interpretation, messages, cart);
        if (checked.isEmpty()) {
            return Optional.empty();
        }
        RecipeInterpretation intent = checked.get();
        if (intent.intent() == Intent.OUT_OF_SCOPE || intent.cartTerms().isEmpty() || candidates.isEmpty()) {
            return Optional.of(RecipeChoiceValidator.NO_MATCH);
        }
        String prompt = choicePrompt(cart, messages, intent, candidates, aliases);
        Optional<SourceSelection> selection = gateway.callInteractive(prompt, SourceSelection.class, choiceModel);
        if (selection.isEmpty()) {
            return Optional.empty();
        }
        return RecipeChoiceValidator.fromSource(selection.get(), intent, candidates, messages, cart,
            fullyClassifiedCart, aliases);
    }

    /** 모델은 조건을 배열 순서로 구분한다. 첫 두 목록을 바꾸면 빼 달라는 재료를 집에 있는 재료로 읽을 수 있다. */
    private static String choicePrompt(List<CartProduct> cart, List<String> messages, RecipeInterpretation intent,
            List<RecipeDocument> candidates, IngredientAliases aliases) {
        String prompt = RecipePrompts.RECOMMEND_REASON + context(cart, messages)
            + "\n상품 해석 " + json(intent.items())
            + "\n조건 " + json(List.of(intent.excludedIngredients(), intent.homeIngredients(),
                intent.requiredIngredients(), intent.excludedTools()))
            + "\n후보 " + json(promptCandidates(candidates));
        var ingredientNames = new LinkedHashSet<>(intent.cartTerms());
        ingredientNames.addAll(intent.requiredIngredients());
        ingredientNames.addAll(intent.excludedIngredients());
        ingredientNames.addAll(intent.homeIngredients());
        // '계란'과 '달걀'처럼 여러 표기가 있을 때만 모델에 같은 재료라고 알려 준다.
        List<List<String>> synonymGroups = aliases.groups(ingredientNames).stream()
            .filter(names -> names.size() > 1).toList();
        if (!synonymGroups.isEmpty()) {
            prompt += RecipePrompts.CHOOSE_ALIAS_GROUPS.formatted(json(synonymGroups));
        }
        return prompt;
    }

    /** 모델이 번호로 근거를 고르므로 원문 한 단계에 줄바꿈이 있어도 번호를 나누지 않는다. */
    private static List<List<Object>> promptCandidates(List<RecipeDocument> candidates) {
        List<List<Object>> candidateRows = new ArrayList<>();
        for (RecipeDocument recipe : candidates) {
            List<PromptStep> steps = new ArrayList<>();
            int stepNumber = 1;
            for (String text : recipe.steps()) {
                steps.add(new PromptStep(stepNumber, text));
                stepNumber++;
            }

            List<RecipeDocument.Evidence> ingredientEvidence = recipe.ingredientEvidence();
            if (ingredientEvidence == null) {
                ingredientEvidence = List.of();
            }
            candidateRows.add(List.of(recipe.recipeId(), recipe.title(), recipe.ingredientsText(),
                steps, ingredientEvidence));
        }
        return candidateRows;
    }

    private static String context(List<CartProduct> cart, List<String> messages) {
        return "\n상품 " + json(cart) + "\n발화 " + json(messages);
    }

    /** 사용자 문장이나 원문에 포함된 따옴표와 줄바꿈이 배열 구조를 깨지 않도록 JSON으로 변환한다. */
    private static String json(Object values) {
        return JSON.valueToTree(values).toString();
    }
}
