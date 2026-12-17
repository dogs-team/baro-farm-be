package com.barofarm.ai.recipe.service;

import com.barofarm.ai.recipe.document.RecipeDocument;
import com.barofarm.ai.recipe.dto.IngredientRecommendResponse;
import com.barofarm.ai.recipe.dto.RecipeRecommendReason;
import com.barofarm.ai.recipe.dto.RecipeRecommendResponse;
import com.barofarm.ai.recipe.dto.RecipeRecommendResponse.EvidenceStep;
import com.barofarm.ai.recipe.dto.RecipeRecommendResponse.IngredientMatch;
import com.barofarm.ai.recipe.schema.RecipeChoice;
import com.barofarm.ai.recipe.schema.RecipeChoice.Ingredient;
import com.barofarm.ai.recipe.schema.RecipeChoice.IngredientState;
import com.barofarm.ai.recipe.schema.RecipeInterpretation;
import com.barofarm.ai.recipe.schema.RecipeInterpretation.Item;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import java.util.stream.Collectors;

/** 검증한 추천 결과와 원문을 화면에 표시할 응답으로 변환한다. */
final class RecipeResponseAssembler {
    private RecipeResponseAssembler() { }

    /** 보유 상태가 미확인으로 바뀐 재료에 구매 상품이 표시되지 않도록 상품을 찾을 때 쓴 목록을 그대로 받는다. */
    static RecipeRecommendResponse assemble(RecipeDocument source, RecipeChoice choice, RecipeInterpretation intent,
            List<Ingredient> ingredients, List<IngredientRecommendResponse> cards, CartIngredients basket) {
        List<String> ownedNames = ownedIngredients(ingredients, intent.items());
        List<IngredientMatch> ingredientStates = ingredientMatches(ingredients);

        // 모델이 근거로 [2, 1]을 골라도 전체 조리법은 원문대로 1번부터 읽어야 한다.
        List<EvidenceStep> selectedSteps = evidenceSteps(source.steps(), choice.stepNumbers());
        String instructions = numberedInstructions(source.steps());

        List<String> usedNames = basket.usedIngredientNames(source);
        List<String> unusedNames = basket.ingredientNames().stream()
            .filter(name -> !usedNames.contains(name)).toList();

        // 원문에 공통된 주재료 구분이 없어 부족한 주재료 목록은 비워 둔다.
        List<String> missingCoreIngredients = List.of();
        return new RecipeRecommendResponse(RecipeRecommendReason.OK, source.title(), ownedNames, missingCoreIngredients,
            cards, instructions, RecipeRecommendResponse.Source.from(source), source.ingredientsText(),
            ingredientStates, selectedSteps, choice.answer(), usedNames, unusedNames,
            basket.unidentifiedCartItemIds(), verifiedConditions(intent));
    }

    /** 집에 있다고 말한 재료는 제외하고 장바구니에서 확인한 이름만 첫 등장 순서대로 한 번씩 담는다. */
    private static List<String> ownedIngredients(List<Ingredient> ingredients, List<Item> items) {
        Map<String, String> nameByProductId = items.stream()
            .collect(Collectors.toMap(Item::productId, Item::term));
        Set<String> ownedNames = new LinkedHashSet<>();
        for (Ingredient ingredient : ingredients) {
            if (ingredient.state() == IngredientState.IN_CART) {
                ownedNames.add(nameByProductId.get(ingredient.cartId()));
            }
        }
        return ownedNames.stream().toList();
    }

    private static List<IngredientMatch> ingredientMatches(List<Ingredient> ingredients) {
        List<IngredientMatch> matches = new ArrayList<>();
        for (Ingredient ingredient : ingredients) {
            matches.add(new IngredientMatch(ingredient.sourceText(), ingredient.cartId(),
                ingredient.state().name(), ingredient.searchTerm()));
        }
        return List.copyOf(matches);
    }

    private static List<EvidenceStep> evidenceSteps(List<String> steps, List<Integer> selectedNumbers) {
        List<EvidenceStep> evidence = new ArrayList<>();
        for (int stepNumber : selectedNumbers) {
            String stepText = steps.get(stepNumber - 1);
            evidence.add(new EvidenceStep(stepNumber, stepText));
        }
        return List.copyOf(evidence);
    }

    /** 원문 한 단계에 줄바꿈이 있어도 번호는 한 번만 붙인다. */
    private static String numberedInstructions(List<String> steps) {
        StringJoiner instructions = new StringJoiner("\n");
        int number = 1;
        for (String step : steps) {
            instructions.add(number + ". " + step);
            number++;
        }
        return instructions.toString();
    }

    /** '집에 마늘이 있어'는 마늘을 갖고 있다는 뜻이므로 '마늘 필수'로 표시하지 않는다. */
    private static List<String> verifiedConditions(RecipeInterpretation intent) {
        List<String> conditions = new ArrayList<>();
        for (String ingredient : intent.requiredIngredients()) {
            conditions.add(ingredient + " 필수");
        }
        for (String ingredient : intent.excludedIngredients()) {
            conditions.add(ingredient + " 제외");
        }
        for (String tool : intent.excludedTools()) {
            conditions.add(tool + " 미사용");
        }
        return conditions;
    }
}
