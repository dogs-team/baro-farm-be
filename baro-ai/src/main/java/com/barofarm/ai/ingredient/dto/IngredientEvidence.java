package com.barofarm.ai.ingredient.dto;

import com.barofarm.ai.ingredient.service.IngredientNames;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.TreeSet;

/**
 * 사전에서 두 재료명을 비교할 때, 각 이름을 뒷받침하는 원문을 제공한다.
 *
 * @param name 색인된 재료명
 * @param sourceId 상품 또는 레시피를 구분하는 접두사가 붙은 문서 ID
 * @param quote 재료명 추출의 근거로 인용한 문구
 * @param text 인용한 문구가 들어 있는 상품명, 재료표 또는 조리 단계 원문
 * @param form 원재료인지 전분, 분말, 소스, 통조림 같은 가공품인지 나타내는 값
 * @param context 상품 카테고리 또는 레시피에서 인용한 위치
 * @param step 조리 단계는 1부터 시작하며 상품과 재료표에는 0을 쓴다.
 */
public record IngredientEvidence(String name, String sourceId, String quote, String text,
                                 String form, String context, int step) {
    public static final String PRODUCT_FIELDS = "normalizedIngredientName,productName,productCategoryName,"
        + "ingredientNormalization";
    public static final String RECIPE_FIELDS = "ingredientEvidence,stepIngredientEvidence,ingredientKeys,"
        + "stepIngredientKeys,ingredientsText,steps";

    /** 원문에서 인용을 확인할 수 있는 근거만 반환한다. 레시피는 재료표를 조리 단계보다 먼저 읽는다. */
    public static List<IngredientEvidence> extract(String sourceId, JsonNode document) {
        var evidence = new ArrayList<IngredientEvidence>();
        if (sourceId.startsWith("product/")) {
            collectProductEvidence(evidence, sourceId, document);
        } else {
            collectIngredientListEvidence(evidence, sourceId, document);
            collectStepEvidence(evidence, sourceId, document);
        }
        return evidence;
    }

    private static void collectProductEvidence(List<IngredientEvidence> evidence, String sourceId, JsonNode product) {
        var normalization = product.path("ingredientNormalization");
        String name = product.path("normalizedIngredientName").asText("");
        if (!name.equals(normalization.path("key").asText(""))) {
            return;
        }
        addIfSupported(evidence, new IngredientEvidence(name, sourceId, normalization.path("evidence").asText(""),
            product.path("productName").asText(""), normalization.path("form").asText(""),
            product.path("productCategoryName").asText(""), 0));
    }

    private static void collectIngredientListEvidence(List<IngredientEvidence> evidence, String sourceId,
                                                      JsonNode recipe) {
        var names = ingredientNames(recipe.path("ingredientKeys"));
        var ingredients = recipe.path("ingredientsText");
        for (var entry : recipe.path("ingredientEvidence")) {
            String name = entry.path("key").asText("");
            if (!names.contains(name)) {
                continue;
            }
            addIfSupported(evidence, recipeEvidence(name, sourceId, entry, ingredients, 0));
        }
    }

    private static void collectStepEvidence(List<IngredientEvidence> evidence, String sourceId, JsonNode recipe) {
        var names = ingredientNames(recipe.path("stepIngredientKeys"));
        var steps = recipe.path("steps");
        for (var entry : recipe.path("stepIngredientEvidence")) {
            String name = entry.path("key").asText("");
            int stepNumber = entry.path("stepNumber").asInt();
            if (!names.contains(name) || stepNumber < 1 || stepNumber > steps.size()) {
                continue;
            }
            var stepText = steps.get(stepNumber - 1);
            addIfSupported(evidence, recipeEvidence(name, sourceId, entry, stepText, stepNumber));
        }
    }

    private static TreeSet<String> ingredientNames(JsonNode keys) {
        var names = new TreeSet<String>();
        for (var key : keys) {
            names.add(key.asText());
        }
        return names;
    }

    private static IngredientEvidence recipeEvidence(String name, String sourceId, JsonNode entry,
                                                     JsonNode sourceText, int stepNumber) {
        String quote = entry.path("quote").asText("");
        String form = entry.path("form").asText(IngredientNames.form(name));
        String context = stepNumber == 0 ? "재료표" : "조리 단계";
        return new IngredientEvidence(name, sourceId, quote, sourceText.asText(""), form, context, stepNumber);
    }

    private static void addIfSupported(List<IngredientEvidence> evidence, IngredientEvidence candidate) {
        if (candidate.name.isBlank() || candidate.quote.isBlank() || !candidate.text.contains(candidate.quote)) {
            return;
        }
        if (candidate.form.isBlank() || "UNKNOWN".equals(candidate.form)) {
            return;
        }
        evidence.add(candidate);
    }

    /** JSON을 쓴 바이트로 해시를 계산한다. 필드 순서를 바꾸면 같은 내용이어도 저장한 판정을 찾지 못할 수 있다. */
    public static String digest(ObjectMapper mapper, Object value) {
        try {
            var hash = MessageDigest.getInstance("SHA-256").digest(mapper.writeValueAsBytes(value));
            return HexFormat.of().formatHex(hash);
        } catch (java.io.IOException | NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    /** 상품명이나 상품 분류명이 바뀌어 재료명을 다시 확인해야 하는지 비교하는 데 쓴다. */
    public String productHash(ObjectMapper mapper) {
        return digest(mapper, List.of(name, quote, text, form, context));
    }
}
