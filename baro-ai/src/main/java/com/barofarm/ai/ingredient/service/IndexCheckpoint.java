package com.barofarm.ai.ingredient.service;

import com.barofarm.ai.ingredient.repository.IngredientAliasRepository;
import com.barofarm.ai.recipe.document.RecipeDocument;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 상품과 사용자 글의 마지막 처리 위치를 각각 저장해 알림이 유실돼도 변경을 복구한다. */
enum IndexCheckpoint {
    PRODUCT("product", "product/", "product/"),
    USER_RECIPE(RecipeDocument.USER_INDEX, "recipe/", "recipe/" + RecipeDocument.USER_PREFIX);

    private static final int WINDOW = 128;
    private static final String STATS = "/_stats?level=shards&filter_path=indices.*.uuid,"
        + "indices.*.shards.*.routing.primary,indices.*.shards.*.seq_no.global_checkpoint";
    private final String path;
    private final String sourcePrefix;
    private final String ownedPrefix;

    IndexCheckpoint(String index, String sourcePrefix, String ownedPrefix) {
        this.path = "/" + index;
        this.sourcePrefix = sourcePrefix;
        this.ownedPrefix = ownedPrefix;
    }

    ObjectNode read(IngredientAliasRepository store) {
        var response = store.request("GET", path + STATS, null);
        if (this == USER_RECIPE && response.isMissingNode()) {
            return store.json().createObjectNode();
        }
        var indices = response.required("indices");
        if (indices.size() != 1) {
            throw new IllegalStateException("Expected one index for " + path);
        }
        var index = indices.elements().next();
        var cursor = store.json().createObjectNode();
        cursor.put("uuid", index.required("uuid").asText());
        var shards = cursor.putObject("shards");
        index.required("shards").properties().forEach(entry -> {
            var primary = entry.getValue().valueStream()
                .filter(copy -> copy.path("routing").path("primary").asBoolean())
                .findFirst().orElseThrow();
            shards.set(entry.getKey(), primary.required("seq_no").required("global_checkpoint"));
        });
        return cursor;
    }

    ObjectNode collect(IngredientAliasRepository store, JsonNode previous, ObjectNode current,
                       JsonNode knownSources, Set<String> ids) {
        var refresh = store.request("POST", path + "/_refresh", null).required("_shards");
        if (refresh.required("failed").asInt() != 0) {
            throw new IllegalStateException("Incomplete index refresh");
        }
        if (!current.required("uuid").equals(previous.path("uuid"))) {
            // 색인이 교체되면 해당 색인에서 읽었던 이전 근거까지 확인한다.
            knownSources.fieldNames().forEachRemaining(id -> {
                if (id.startsWith(ownedPrefix)) {
                    ids.add(id);
                }
            });
            addReplacementIds(store, ids);
            return current;
        }
        var next = current.deepCopy();
        var shards = (ObjectNode) next.required("shards");
        for (var entry : current.required("shards").properties()) {
            String shard = entry.getKey();
            long from = previous.required("shards").required(shard).asLong();
            long to = Math.min(from + WINDOW, entry.getValue().asLong());
            if (to <= from) {
                continue;
            }
            // Each primary-shard sequence number belongs to at most one document.
            var query = Map.of("range", Map.of("_seq_no", Map.of("gt", from, "lte", to)));
            var found = store.request("POST", path + "/_search?allow_partial_search_results=false&preference=_shards:"
                + shard, Map.of("query", query, "size", WINDOW, "_source", false));
            if (found.required("timed_out").asBoolean() || found.required("_shards").required("failed").asInt() != 0) {
                throw new IllegalStateException("Incomplete changed document lookup");
            }
            found.required("hits").required("hits")
                .forEach(hit -> ids.add(sourcePrefix + hit.required("_id").asText()));
            shards.put(shard, to);
        }
        return next;
    }

    private void addReplacementIds(IngredientAliasRepository store, Set<String> ids) {
        var page = store.request("POST", path + "/_search?scroll=2m&allow_partial_search_results=false",
            Map.of("size", 500, "sort", List.of("_doc"), "_source", false));
        String scroll = page.required("_scroll_id").asText();
        try {
            while (true) {
                if (page.required("timed_out").asBoolean()
                    || page.required("_shards").required("failed").asInt() != 0) {
                    throw new IllegalStateException("Incomplete replacement catalog scan");
                }
                var hits = page.required("hits").required("hits");
                if (hits.isEmpty()) {
                    break;
                }
                hits.forEach(hit -> ids.add(sourcePrefix + hit.required("_id").asText()));
                page = store.request("POST", "/_search/scroll", Map.of("scroll", "2m", "scroll_id", scroll));
                scroll = page.required("_scroll_id").asText();
            }
        } finally {
            store.request("DELETE", "/_search/scroll", Map.of("scroll_id", List.of(scroll)));
        }
    }

}
