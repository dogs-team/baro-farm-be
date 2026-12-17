package com.barofarm.ai.ingredient.service;

import com.barofarm.ai.ingredient.repository.IngredientAliasRepository;
import com.barofarm.ai.recipe.document.RecipeDocument;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 변경 알림이 누락돼도 재료 사전을 갱신할 수 있도록 상품과 사용자 레시피의 변경 번호를 추적한다. */
enum IndexCheckpoint {
    PRODUCT("product", "product/", "product/"),
    USER_RECIPE(RecipeDocument.USER_INDEX, "recipe/", "recipe/" + RecipeDocument.USER_PREFIX);

    private static final int MAX_CHANGES_PER_SHARD = 128;
    private static final String STATS = "/_stats?level=shards&filter_path=indices.*.uuid,"
        + "indices.*.shards.*.routing.primary,indices.*.shards.*.seq_no.global_checkpoint";
    private final String path;
    private final String documentIdPrefix;
    private final String knownSourcePrefix;

    IndexCheckpoint(String index, String documentIdPrefix, String knownSourcePrefix) {
        this.path = "/" + index;
        this.documentIdPrefix = documentIdPrefix;
        this.knownSourcePrefix = knownSourcePrefix;
    }

    /** 샤드별로 변경 번호를 읽는다. 사용자 레시피 색인이 아직 없으면 빈 객체를 반환한다. */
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
        for (var shard : index.required("shards").properties()) {
            shards.set(shard.getKey(), primaryCheckpoint(shard.getValue()));
        }
        return cursor;
    }

    private JsonNode primaryCheckpoint(JsonNode copies) {
        var primary = copies.valueStream()
            .filter(copy -> copy.path("routing").path("primary").asBoolean())
            .findFirst().orElseThrow();
        return primary.required("seq_no").required("global_checkpoint");
    }

    /** 사전에서 다시 확인할 문서 ID를 모으고, 다음 조회를 시작할 위치를 반환한다. */
    ObjectNode collect(IngredientAliasRepository store, JsonNode previous, ObjectNode current,
                       JsonNode knownSources, Set<String> ids) {
        var refresh = store.request("POST", path + "/_refresh", null).required("_shards");
        if (refresh.required("failed").asInt() != 0) {
            throw new IllegalStateException("Incomplete index refresh");
        }
        if (!current.required("uuid").equals(previous.path("uuid"))) {
            // 처음 읽거나 색인이 교체되면 이전 변경 번호로 조회할 수 없어 전체 문서를 읽는다.
            addKnownSourceIds(knownSources, ids);
            addAllIndexedIds(store, ids);
            return current;
        }
        return collectShardChanges(store, previous, current, ids);
    }

    private void addKnownSourceIds(JsonNode knownSources, Set<String> ids) {
        // 새 색인에서 사라진 문서의 재료명도 사전에서 지울 수 있도록 이전 ID를 함께 넘긴다.
        for (var source : knownSources.properties()) {
            String id = source.getKey();
            if (id.startsWith(knownSourcePrefix)) {
                ids.add(id);
            }
        }
    }

    private ObjectNode collectShardChanges(IngredientAliasRepository store, JsonNode previous,
                                           ObjectNode current, Set<String> ids) {
        var next = current.deepCopy();
        var shards = (ObjectNode) next.required("shards");
        for (var entry : current.required("shards").properties()) {
            String shard = entry.getKey();
            long lastProcessed = previous.required("shards").required(shard).asLong();
            long latest = entry.getValue().asLong();
            long batchEnd = Math.min(lastProcessed + MAX_CHANGES_PER_SHARD, latest);
            if (batchEnd <= lastProcessed) {
                continue;
            }
            addChangedIds(store, shard, lastProcessed, batchEnd, ids);
            shards.put(shard, batchEnd);
        }
        return next;
    }

    private void addChangedIds(IngredientAliasRepository store, String shard, long lastProcessed, long batchEnd,
                               Set<String> ids) {
        // 샤드마다 변경 번호를 따로 매기므로 다른 샤드의 같은 번호가 섞이지 않게 검색한다.
        var range = Map.of("gt", lastProcessed, "lte", batchEnd);
        var query = Map.of("range", Map.of("_seq_no", range));
        String search = path + "/_search?allow_partial_search_results=false&preference=_shards:" + shard;
        var page = store.request("POST", search,
            Map.of("query", query, "size", MAX_CHANGES_PER_SHARD, "_source", false));
        var hits = completeHits(page, "Incomplete changed document lookup");
        addIds(hits, ids);
    }

    private void addAllIndexedIds(IngredientAliasRepository store, Set<String> ids) {
        var page = store.request("POST", path + "/_search?scroll=2m&allow_partial_search_results=false",
            Map.of("size", 500, "sort", List.of("_doc"), "_source", false));
        String scroll = page.required("_scroll_id").asText();
        try {
            while (true) {
                var hits = completeHits(page, "Incomplete replacement catalog scan");
                if (hits.isEmpty()) {
                    break;
                }
                addIds(hits, ids);
                page = store.request("POST", "/_search/scroll", Map.of("scroll", "2m", "scroll_id", scroll));
                scroll = page.required("_scroll_id").asText();
            }
        } finally {
            store.request("DELETE", "/_search/scroll", Map.of("scroll_id", List.of(scroll)));
        }
    }

    private JsonNode completeHits(JsonNode page, String errorMessage) {
        // 일부 결과만 받고 처리 위치를 저장하면 누락된 문서는 다음 조회에서도 건너뛴다.
        if (page.required("timed_out").asBoolean() || page.required("_shards").required("failed").asInt() != 0) {
            throw new IllegalStateException(errorMessage);
        }
        return page.required("hits").required("hits");
    }

    private void addIds(JsonNode hits, Set<String> ids) {
        for (var hit : hits) {
            ids.add(documentIdPrefix + hit.required("_id").asText());
        }
    }
}
