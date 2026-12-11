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

/** 색인된 재료명과 그 근거가 된 원문 인용을 함께 보관한다. */
public record IngredientEvidence(String name, String sourceId, String quote, String text,
                                 String form, String context, int step) {
    public static final String PRODUCT_FIELDS = "normalizedIngredientName,productName,productCategoryName,"
        + "ingredientNormalization";
    public static final String RECIPE_FIELDS = "ingredientEvidence,stepIngredientEvidence,ingredientKeys,"
        + "stepIngredientKeys,ingredientsText,steps";

    public static List<IngredientEvidence> extract(String id, JsonNode doc) {
        var rows = new ArrayList<IngredientEvidence>();
        if (id.startsWith("product/")) {
            var entry = doc.path("ingredientNormalization");
            var name = doc.path("normalizedIngredientName").asText("");
            if (name.equals(entry.path("key").asText(""))) {
                add(rows, new IngredientEvidence(name, id, entry.path("evidence").asText(""),
                    doc.path("productName").asText(""), entry.path("form").asText(""),
                    doc.path("productCategoryName").asText(""), 0));
            }
        } else {
            recipe(rows, id, doc, false);
            recipe(rows, id, doc, true);
        }
        return rows;
    }

    private static void recipe(List<IngredientEvidence> rows, String id, JsonNode doc, boolean step) {
        var keys = new TreeSet<String>();
        doc.path(step ? "stepIngredientKeys" : "ingredientKeys").forEach(k -> keys.add(k.asText()));
        for (var entry : doc.path(step ? "stepIngredientEvidence" : "ingredientEvidence")) {
            var name = entry.path("key").asText("");
            var number = step ? entry.path("stepNumber").asInt() : 0;
            if (!keys.contains(name) || step && (number < 1 || number > doc.path("steps").size())) {
                continue;
            }
            var text = step ? doc.path("steps").get(number - 1) : doc.path("ingredientsText");
            add(rows, new IngredientEvidence(name, id, entry.path("quote").asText(""), text.asText(""),
                entry.path("form").asText(IngredientNames.form(name)), step ? "조리 단계" : "재료표", number));
        }
    }

    private static void add(List<IngredientEvidence> rows, IngredientEvidence e) {
        if (!e.name.isBlank() && !e.quote.isBlank() && e.text.contains(e.quote) && !e.form.isBlank()
            && !"UNKNOWN".equals(e.form)) {
            rows.add(e);
        }
    }

    public static String digest(ObjectMapper mapper, Object value) {
        try {
            var hash = MessageDigest.getInstance("SHA-256").digest(mapper.writeValueAsBytes(value));
            return HexFormat.of().formatHex(hash);
        } catch (java.io.IOException | NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    public String productHash(ObjectMapper mapper) {
        return digest(mapper, List.of(name, quote, text, form, context));
    }
}
