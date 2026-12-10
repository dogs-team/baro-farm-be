package com.barofarm.ai.common.ingredient.delta;

import com.barofarm.ai.common.ingredient.IngredientNames;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.TreeSet;

/** The exact indexed name and the source occurrence that supports it. */
record AliasEvidence(String name, String sourceId, String quote, String text, String form, String context, int step) {
    static final String PRODUCT_FIELDS = "normalizedIngredientName,productName,productCategoryName,"
        + "ingredientNormalization";
    static final String RECIPE_FIELDS = "ingredientEvidence,stepIngredientEvidence,ingredientKeys,"
        + "stepIngredientKeys,ingredientsText,steps";

    static List<AliasEvidence> extract(String id, JsonNode doc) {
        var rows = new ArrayList<AliasEvidence>();
        if (id.startsWith("product/")) {
            var entry = doc.path("ingredientNormalization");
            var name = doc.path("normalizedIngredientName").asText("");
            if (name.equals(entry.path("key").asText(""))) {
                add(rows, new AliasEvidence(name, id, entry.path("evidence").asText(""),
                    doc.path("productName").asText(""), entry.path("form").asText(""),
                    doc.path("productCategoryName").asText(""), 0));
            }
        } else {
            recipe(rows, id, doc, false);
            recipe(rows, id, doc, true);
        }
        return rows;
    }

    private static void recipe(List<AliasEvidence> rows, String id, JsonNode doc, boolean step) {
        var keys = new TreeSet<String>();
        doc.path(step ? "stepIngredientKeys" : "ingredientKeys").forEach(k -> keys.add(k.asText()));
        for (var entry : doc.path(step ? "stepIngredientEvidence" : "ingredientEvidence")) {
            var name = entry.path("key").asText("");
            var number = step ? entry.path("stepNumber").asInt() : 0;
            if (!keys.contains(name) || step && (number < 1 || number > doc.path("steps").size())) {
                continue;
            }
            var text = step ? doc.path("steps").get(number - 1) : doc.path("ingredientsText");
            add(rows, new AliasEvidence(name, id, entry.path("quote").asText(""), text.asText(""),
                entry.path("form").asText(IngredientNames.form(name)), step ? "조리 단계" : "재료표", number));
        }
    }

    private static void add(List<AliasEvidence> rows, AliasEvidence e) {
        if (!e.name.isBlank() && !e.quote.isBlank() && e.text.contains(e.quote) && !e.form.isBlank()
            && !"UNKNOWN".equals(e.form)) {
            rows.add(e);
        }
    }

    static String digest(ObjectMapper mapper, Object value) {
        try {
            var hash = MessageDigest.getInstance("SHA-256").digest(mapper.writeValueAsBytes(value));
            return HexFormat.of().formatHex(hash);
        } catch (java.io.IOException | NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    String productHash(ObjectMapper mapper) {
        return digest(mapper, List.of(name, quote, text, form, context));
    }
}
