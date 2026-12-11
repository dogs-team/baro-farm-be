package com.barofarm.ai.ingredient.service;

import com.barofarm.ai.common.llm.LlmCallKind;
import com.barofarm.ai.common.llm.LlmGateway;
import com.barofarm.ai.ingredient.prompt.IngredientPrompts;
import com.barofarm.ai.ingredient.schema.IngredientExtraction;
import com.barofarm.ai.recipe.document.RecipeDocument.Evidence;
import com.barofarm.ai.recipe.document.RecipeDocument.StepEvidence;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class IngredientExtractionService {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern QUOTE_END = Pattern.compile(
        "(?:으로|이랑|랑|은|는|이|가|을|를|와|과|도|에|만|이에요|예요|입니다)?(?![가-힣])");
    private final LlmGateway gateway;

    public record Result(List<String> ingredientKeys, List<String> stepIngredientKeys,
                         List<Evidence> ingredientEvidence, List<StepEvidence> stepIngredientEvidence) { }

    public Result extract(String ingredientsText, List<String> steps) {
        var input = JSON.valueToTree(Map.of("ingredientsText", ingredientsText, "steps", steps));
        var prompt = IngredientPrompts.recipeInstructions() + "\n" + input;
        var response = gateway.call(LlmCallKind.INTERACTIVE, prompt, IngredientExtraction.class)
            .orElseThrow(() -> new IllegalArgumentException("재료 추출에 실패했습니다."));
        if (response.ingredients() == null || response.steps() == null) {
            throw new IllegalArgumentException("재료 추출 결과가 누락되었습니다.");
        }
        var ingredients = verifyIngredients(ingredientsText, response.ingredients());
        var instructions = verifySteps(steps, response.steps());
        return new Result(ingredients.stream().map(Evidence::key).distinct().sorted().toList(),
            instructions.stream().map(StepEvidence::key).distinct().sorted().toList(), ingredients, instructions);
    }

    private List<Evidence> verifyIngredients(String text, List<IngredientExtraction.Item> items) {
        var evidence = new LinkedHashSet<Evidence>();
        var quoted = new HashMap<String, String>();
        for (var item : items) {
            if (item == null || !valid(item.key(), item.quote()) || !text.contains(item.quote())) {
                throw new IllegalArgumentException("재료표에서 인용을 확인할 수 없습니다.");
            }
            checkConflict(quoted, item.quote(), item.key());
            String key = IngredientNames.name(item.key());
            if (completeQuote(text, item.quote(), true) && matchesForm(key, item.quote())) {
                evidence.add(new Evidence(key, item.quote(), IngredientNames.form(key)));
            }
        }
        if (evidence.isEmpty()) {
            throw new IllegalArgumentException("확인된 재료가 없습니다.");
        }
        return List.copyOf(evidence);
    }

    private List<StepEvidence> verifySteps(List<String> steps, List<IngredientExtraction.Step> items) {
        var evidence = new LinkedHashSet<StepEvidence>();
        var quotesByStep = new HashMap<Integer, Map<String, String>>();
        for (var item : items) {
            if (item == null || !valid(item.key(), item.quote())
                || item.stepNumber() < 1 || item.stepNumber() > steps.size()) {
                continue;
            }
            String key = IngredientNames.name(item.key());
            if (completeQuote(steps.get(item.stepNumber() - 1), item.quote(), false)
                && matchesForm(key, item.quote())) {
                var quoted = quotesByStep.computeIfAbsent(item.stepNumber(), number -> new HashMap<>());
                checkConflict(quoted, item.quote(), item.key());
                evidence.add(new StepEvidence(item.stepNumber(), key, item.quote()));
            }
        }
        return List.copyOf(evidence);
    }

    private void checkConflict(Map<String, String> quoted, String quote, String key) {
        String previous = quoted.putIfAbsent(quote, key);
        if (previous != null && !previous.equals(key)) {
            throw new IllegalArgumentException("한 인용에 서로 다른 재료명이 있습니다.");
        }
    }

    private boolean valid(String key, String quote) {
        return key != null && !key.isBlank() && key.equals(key.strip()) && quote != null && !quote.isBlank();
    }

    private boolean matchesForm(String key, String quote) {
        String name = quote.split("[0-9(（,·]", 2)[0].strip();
        return IngredientNames.accepts(key, name, "");
    }

    /** 같은 단어가 여러 번 나오면 '토마토 케첩'의 일부가 아닌 인용이 하나라도 있는지 확인한다. */
    private boolean completeQuote(String source, String quote, boolean ingredientList) {
        char last = quote.charAt(quote.length() - 1);
        boolean checkEnding = ingredientList && last >= '가' && last <= '힣';
        for (int start = source.indexOf(quote); start >= 0; start = source.indexOf(quote, start + quote.length())) {
            String suffix = source.substring(start + quote.length());
            if ((!checkEnding || QUOTE_END.matcher(suffix).lookingAt())
                && !IngredientNames.startsWithFormLabel(suffix.replaceFirst("^[ \\t]+", ""))) {
                return true;
            }
        }
        return false;
    }
}
