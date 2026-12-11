package com.barofarm.ai.ingredient.service;

import com.barofarm.ai.ingredient.repository.IngredientAliasRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 상품을 색인한 직후 작업이 중단되면 마지막 처리 위치부터 읽어 누락된 변경분을 복구한다. */
final class ProductIndexCheckpoint {
    static final String STATS = "/product/_stats?level=shards&filter_path=indices.*.uuid,"
        + "indices.*.shards.*.routing.primary,indices.*.shards.*.seq_no.global_checkpoint";
    private static final int WINDOW = 128;

    private ProductIndexCheckpoint() { }

    static ObjectNode read(IngredientAliasRepository store) {
        var indices = store.request("GET", STATS, null).required("indices");
        if (indices.size() != 1) {
            throw new IllegalStateException("Expected one product index");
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

    static ObjectNode collect(IngredientAliasRepository store, JsonNode previous, ObjectNode current,
                              JsonNode knownSources, Set<String> ids) {
        var refresh = store.request("POST", "/product/_refresh", null).required("_shards");
        if (refresh.required("failed").asInt() != 0) {
            throw new IllegalStateException("Incomplete product refresh");
        }
        if (!current.required("uuid").equals(previous.path("uuid"))) {
            // A different physical catalog can remove any old SKU and introduce entirely different IDs.
            knownSources.fieldNames().forEachRemaining(id -> {
                if (id.startsWith("product/")) {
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
            var found = store.request("POST", "/product/_search?allow_partial_search_results=false&preference=_shards:"
                + shard, Map.of("query", query, "size", WINDOW, "_source", false));
            if (found.required("timed_out").asBoolean() || found.required("_shards").required("failed").asInt() != 0) {
                throw new IllegalStateException("Incomplete changed product lookup");
            }
            found.required("hits").required("hits").forEach(hit -> ids.add("product/" + hit.required("_id").asText()));
            shards.put(shard, to);
        }
        return next;
    }
    private static void addReplacementIds(IngredientAliasRepository store, Set<String> ids) {
        var page = store.request("POST", "/product/_search?scroll=2m&allow_partial_search_results=false",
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
                hits.forEach(hit -> ids.add("product/" + hit.required("_id").asText()));
                page = store.request("POST", "/_search/scroll", Map.of("scroll", "2m", "scroll_id", scroll));
                scroll = page.required("_scroll_id").asText();
            }
        } finally {
            store.request("DELETE", "/_search/scroll", Map.of("scroll_id", List.of(scroll)));
        }
    }

}
