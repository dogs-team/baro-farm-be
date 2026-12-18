package com.barofarm.ai.recipe.service;

import com.barofarm.ai.ingredient.service.IngredientAliases;
import com.barofarm.ai.ingredient.service.IngredientNames;
import com.barofarm.ai.recipe.schema.RecipeInterpretation;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

public class ConditionProbe {
    // Historical Phase 2-5 checks for offline comparison only. Never used to serve requests.
    private static final Pattern EXCLUSION = Pattern.compile(
        "(?:은|는|을|를)?\\s*(?:없이|빼고(?!\\s*싶지)|빼줘|빼 줘|안 쓰고|안 들어가는|넣지 말아 주세요|넣지 말고)(?![\\p{L}\\p{N}])");

    /** 직접 명시한 제외 대상과 해석 결과가 충돌하면 후보 검색을 보류한다. */
    private static boolean missedExclusion(String query, List<String> cart, RecipeInterpretation intent,
                                   IngredientAliases aliases) {
        // 인용한 세부 재료를 더 넓은 제외 조건으로 바꾸면 다른 요리까지 탈락한다.
        for (var evidence : intent.conditionEvidence()) {
            String key = evidence.key();
            String quote = evidence.quote();
            if (intent.excludedIngredients().contains(key) && !aliases.matches(key, IngredientNames.name(quote))
                && !RecipeConditionText.contains(quote, key) && !isPromptNormalization(key, quote)) {
                return true;
            }
        }
        for (String term : cart) {
            if (intent.excludedIngredients().stream().anyMatch(e -> aliases.matches(term, e))) {
                continue;
            }
            for (String name : aliases.names(term)) {
                var match = Pattern.compile("(?<![\\p{L}\\p{N}])" + Pattern.quote(name)).matcher(query);
                while (match.find()) {
                    if (EXCLUSION.matcher(query).region(match.end(), query.length()).lookingAt()) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    // 해석 프롬프트에서 명시적으로 허용한 일반명 변환만 예외로 둔다.
    private static boolean isPromptNormalization(String key, String quote) {
        return "옥수수".equals(key) && "찰옥수수".equals(quote);
    }

    private static boolean regex(String text, String quote, String extra) {
        var matcher = Pattern.compile("(?<![\\p{L}])" + Pattern.quote(quote)
            + "(?:으로는|에서는|으로|에서|에는|에도|만|를|을|이|가|은|는|와|과|로|에|도|의|랑"
            + extra + ")?(?![\\p{L}])").matcher(text);
        while (matcher.find()) {
            if (!IngredientNames.startsWithFormLabel(text.substring(matcher.start() + quote.length()).stripLeading())) {
                return true;
            }
        }
        return false;
    }

    public static void main(String[] args) throws Exception {
        var json = new ObjectMapper();
        var input = new BufferedReader(new InputStreamReader(System.in));
        List<List<String>> groups = json.readValue(input.readLine(), new TypeReference<>() {});
        var aliases = new IngredientAliases(2, groups);
        String line;
        while ((line = input.readLine()) != null) {
            var row = json.readTree(line);
            var raw = json.treeToValue(row.get("raw"), RecipeInterpretation.class);
            var text = row.get("query").asText();
            List<String> cart = json.convertValue(row.get("cart"), new TypeReference<>() {});
            List<List<String>> quotes = json.convertValue(row.get("quotes"), new TypeReference<>() {});
            System.out.println(json.writeValueAsString(Map.of(
                "old", quotes.stream().allMatch(g -> g.stream().anyMatch(q -> regex(text, q, ""))),
                "particles", quotes.stream().allMatch(g -> g.stream().anyMatch(q -> regex(text, q, "|이랑|하고"))),
                "local", quotes.stream().allMatch(g -> g.stream().anyMatch(q -> RecipeConditionText.contains(text, q))),
                "blocked", missedExclusion(text, cart, raw, aliases))));
        }
    }
}
