package com.barofarm.ai.common.ingredient.delta;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import org.springframework.stereotype.Component;

/** Publish a validated immutable snapshot; wake the local dictionary only after the alias switch succeeds. */
@Component
class RecipePublication {
    private final AliasStore store;
    private final AliasChangeSignal signal;

    RecipePublication(AliasStore store, AliasChangeSignal signal) {
        this.store = store;
        this.signal = signal;
    }

    static String evidenceHash(ObjectMapper json, JsonNode source) {
        var fields = new ArrayList<JsonNode>();
        for (var field : AliasEvidence.RECIPE_FIELDS.split(",")) {
            fields.add(source.path(field));
        }
        return AliasEvidence.digest(json, fields);
    }

    private static boolean text(JsonNode value) {
        return value.isTextual() && !value.asText().isBlank();
    }

    private static void validate(JsonNode doc) {
        for (String field : List.of("recipeId", "title", "ingredientsText", "sourceKind", "sourceHash",
            "sourceUrl", "sourceCredit", "normalizationVersion")) {
            if (!text(doc.path(field))) {
                throw new IllegalArgumentException("Missing recipe field " + field);
            }
        }
        if (!doc.path("sourceRow").isIntegralNumber() || doc.path("sourceRow").asInt() < 1
            || !doc.path("steps").isArray() || doc.path("steps").isEmpty()
            || !doc.path("steps").valueStream().allMatch(RecipePublication::text)) {
            throw new IllegalArgumentException("Invalid recipe source or steps");
        }
        validateKeys(doc, false);
        validateKeys(doc, true);
    }

    private static void validateKeys(JsonNode doc, boolean steps) {
        var evidence = doc.path(steps ? "stepIngredientEvidence" : "ingredientEvidence");
        var keys = doc.path(steps ? "stepIngredientKeys" : "ingredientKeys");
        if (!evidence.isArray() || !keys.isArray() || (!steps && evidence.isEmpty())) {
            throw new IllegalArgumentException("Missing recipe ingredient evidence");
        }
        var observed = new TreeSet<String>();
        for (var row : evidence) {
            var source = doc.path("ingredientsText");
            if (steps) {
                source = doc.path("steps").path(row.path("stepNumber").asInt() - 1);
            }
            if (!text(row.path("key")) || !text(row.path("quote"))
                || !source.asText("").contains(row.path("quote").asText())
                || (!steps && !text(row.path("form")))) {
                throw new IllegalArgumentException("Invalid ingredient citation");
            }
            observed.add(row.required("key").asText());
        }
        if (keys.size() != observed.size() || !observed.equals(
            new TreeSet<>(keys.valueStream().map(JsonNode::asText).toList()))) {
            throw new IllegalArgumentException("Ingredient keys disagree with citations");
        }
    }

    synchronized String publish(List<JsonNode> records) {
        if (records == null || records.isEmpty()) {
            throw new IllegalArgumentException("Empty recipe snapshot");
        }
        var hashes = new TreeMap<String, String>();
        for (var doc : records) {
            validate(doc);
            String id = doc.required("recipeId").asText();
            if (hashes.putIfAbsent(id, evidenceHash(store.json, doc)) != null) {
                throw new IllegalArgumentException("Invalid or repeated recipe");
            }
        }
        var properties = new TreeMap<String, Object>();
        for (String field : List.of("recipeId", "sourceUrl", "sourceKind", "sourceHash", "normalizationVersion",
            "ingredientKeys", "stepIngredientKeys")) {
            properties.put(field, Map.of("type", "keyword"));
        }
        for (String field : List.of("title", "ingredientsText", "steps")) {
            properties.put(field, Map.of("type", "text", "analyzer", "nori"));
        }
        for (String field : List.of("ingredientEvidence", "stepIngredientEvidence")) {
            properties.put(field, Map.of("type", "object", "enabled", false));
        }
        properties.put("sourceTip", Map.of("type", "text", "index", false));
        properties.put("sourceRow", Map.of("type", "integer"));
        properties.put("servingCount", Map.of("type", "integer"));
        properties.put("sourceCredit", Map.of("type", "keyword", "index", false));
        String index = "recipe-snapshot-" + AliasEvidence.digest(store.json, records).substring(0, 24);
        var old = store.request("GET", "/_alias/recipe", null);
        if (old.size() == 1 && old.has(index)) {
            signal.changed();
            return index;
        }
        if (store.request("HEAD", "/" + index, null).isMissingNode()) {
            store.request("PUT", "/" + index, Map.of("mappings", Map.of("dynamic", "strict", "properties", properties,
                "_meta", Map.of("ingredientAliasHashes", hashes))));
        }
        for (int offset = 0; offset < records.size(); offset += 100) {
            var bulk = new StringBuilder();
            for (var doc : records.subList(offset, Math.min(records.size(), offset + 100))) {
                bulk.append(store.json.valueToTree(Map.of("index", Map.of("_id", doc.get("recipeId").asText())))
                    .toString()).append('\n').append(doc).append('\n');
            }
            if (store.request("POST", "/" + index + "/_bulk", bulk.toString()).required("errors").asBoolean()) {
                throw new IllegalStateException("Recipe bulk write failed");
            }
        }
        var refresh = store.request("POST", "/" + index + "/_refresh", null);
        var count = store.request("GET", "/" + index + "/_count", null);
        if (refresh.required("_shards").required("failed").asInt() != 0
            || count.required("_shards").required("failed").asInt() != 0
            || count.required("count").asInt() != records.size()) {
            throw new IllegalStateException("Incomplete recipe snapshot");
        }
        var actions = new ArrayList<Object>();
        old.fieldNames().forEachRemaining(name -> actions.add(Map.of("remove",
            Map.of("index", name, "alias", "recipe", "must_exist", true))));
        actions.add(Map.of("add", Map.of("index", index, "alias", "recipe")));
        var published = store.request("POST", "/_aliases", Map.of("actions", actions));
        if (!published.required("acknowledged").asBoolean() || published.path("errors").asBoolean()) {
            throw new IllegalStateException("Recipe alias publication unconfirmed");
        }
        signal.changed();
        return index;
    }
}
