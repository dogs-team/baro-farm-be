package com.barofarm.ai.ingredient.repository;

import com.barofarm.ai.ingredient.dto.IngredientEvidence;
import com.barofarm.ai.recipe.document.RecipeDocument;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.elasticsearch.client.Request;
import org.elasticsearch.client.ResponseException;
import org.elasticsearch.client.RestClient;
import org.springframework.stereotype.Component;

/** Elasticsearch에 별칭 사전, 모델 판정, 아직 사전에 반영하지 않은 변경 요청을 저장한다. */
@Component
public class IngredientAliasRepository {
    public static final String HEAD = "/ingredient-alias/_doc/current";
    public static final String QUEUE = "/ingredient-alias-pending";
    private static final String DELETIONS = "/ingredient-alias/_update/deleting?retry_on_conflict=8";
    private static final int MULTI_GET_SIZE = 100;
    private final RestClient client;
    private final ObjectMapper json;

    public ObjectMapper json() {
        return json;
    }

    public IngredientAliasRepository(RestClient client, ObjectMapper json) {
        this.client = client;
        this.json = json;
    }

    /** 문서나 색인이 없으면 MissingNode를 반환한다. 성공했지만 본문이 없으면 빈 객체를 반환한다. */
    public JsonNode request(String method, String path, Object body) {
        try {
            var request = new Request(method, path);
            if (body instanceof String ndjson) {
                request.setEntity(new org.apache.http.nio.entity.NStringEntity(ndjson,
                    org.apache.http.entity.ContentType.create("application/x-ndjson", StandardCharsets.UTF_8)));
            } else if (body != null) {
                request.setJsonEntity(json.writeValueAsString(body));
            }
            var response = client.performRequest(request);
            if (response.getStatusLine().getStatusCode() == 404) {
                return json.missingNode();
            }
            if (response.getEntity() == null) {
                return json.createObjectNode();
            }
            try (var stream = response.getEntity().getContent()) {
                return json.readTree(stream);
            }
        } catch (ResponseException ex) {
            if (ex.getResponse().getStatusLine().getStatusCode() == 404) {
                return json.missingNode();
            }
            throw new UncheckedIOException(ex);
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    /** 상품을 지운 직후 서버가 멈춰도 사전에서 해당 상품을 찾을 수 있도록 삭제 전에 ID를 기록한다. */
    public void beginDeletions(Map<String, String> tokens) {
        var script = Map.of("source", "ctx._source.ids.putAll(params.ids)", "params", Map.of("ids", tokens));
        request("POST", DELETIONS, Map.of("script", script, "upsert", Map.of("ids", tokens)));
    }

    /** 삭제를 요청한 상품 중 실제로 상품 색인에서 사라진 상품의 ID와 삭제 요청 번호를 반환한다. */
    public Map<String, String> completedDeletions() {
        var deletionTokens = request("GET", "/ingredient-alias/_source/deleting", null).path("ids");
        Map<String, String> completed = new LinkedHashMap<>();
        var ids = new ArrayList<String>();
        deletionTokens.fieldNames().forEachRemaining(ids::add);
        for (int offset = 0; offset < ids.size(); offset += MULTI_GET_SIZE) {
            var batch = ids.subList(offset, Math.min(offset + MULTI_GET_SIZE, ids.size()));
            var docs = request("POST", "/product/_mget?_source=false", Map.of("ids", batch)).required("docs");
            for (var doc : docs) {
                if (!doc.required("found").asBoolean()) {
                    String id = doc.required("_id").asText();
                    completed.put(id, deletionTokens.required(id).asText());
                }
            }
        }
        return completed;
    }

    public void clearDeletions(Map<String, String> tokens) {
        if (!tokens.isEmpty()) {
            // 같은 상품에 새 삭제 요청이 들어왔다면 이전 요청의 처리 완료로 새 기록까지 지우지 않는다.
            var script = "for (def entry : params.ids.entrySet()) {"
                + " if (entry.getValue().equals(ctx._source.ids[entry.getKey()]))"
                + " { ctx._source.ids.remove(entry.getKey()); } }";
            request("POST", DELETIONS, Map.of("script", Map.of("source", script, "params", Map.of("ids", tokens))));
        }
    }

    public void enableCapture() {
        for (var index : List.of("/ingredient-alias", QUEUE)) {
            if (!request("HEAD", index, null).isMissingNode()) {
                continue;
            }
            try {
                request("PUT", index, Map.of("mappings", Map.of("dynamic", false)));
            } catch (UncheckedIOException ex) {
                // 다른 서버가 먼저 색인을 만들었을 수 있어 생성 실패 후 한 번 더 확인한다.
                if (request("HEAD", index, null).isMissingNode()) {
                    throw ex;
                }
            }
        }
    }

    public void scan(String index, String fields, Consumer<JsonNode> consume) {
        var page = request("POST", "/" + index + "/_search?scroll=2m&allow_partial_search_results=false",
            Map.of("size", 500, "sort", List.of("_doc"), "_source", fields.split(",")));
        String scroll = page.required("_scroll_id").asText();
        try {
            while (true) {
                if (page.required("timed_out").asBoolean() || page.required("_shards").required("failed").asInt() > 0) {
                    throw new IllegalStateException("Incomplete source scan");
                }
                var hits = page.required("hits").required("hits");
                if (hits.isEmpty()) {
                    break;
                }
                hits.forEach(consume);
                page = request("POST", "/_search/scroll", Map.of("scroll", "2m", "scroll_id", scroll));
                scroll = page.required("_scroll_id").asText();
            }
        } finally {
            request("DELETE", "/_search/scroll", Map.of("scroll_id", List.of(scroll)));
        }
    }

    public String activeRecipe() {
        var indices = request("GET", "/recipe/_settings?filter_path=*.settings.index.uuid", null);
        if (indices.size() != 1) {
            throw new IllegalStateException("Expected one published recipe snapshot");
        }
        return indices.fieldNames().next();
    }

    public ObjectNode manifest(String index) {
        var value = request("GET", "/" + index + "/_mapping?filter_path=*.mappings._meta.ingredientAliasHashes", null)
            .path(index).path("mappings").path("_meta").path("ingredientAliasHashes");
        if (!(value instanceof ObjectNode hashes)) {
            throw new IllegalStateException("Missing evidence manifest in published recipe snapshot " + index);
        }
        return hashes;
    }

    /** 사전 갱신에 쓸 원문을 조회한다. 삭제된 문서는 근거가 없고, 조회 오류는 갱신을 중단시킨다. */
    public Map<String, List<IngredientEvidence>> evidence(Collection<String> ids, String recipeIndex) {
        Map<String, List<IngredientEvidence>> result = new LinkedHashMap<>();
        var sources = new ArrayList<>(ids);
        for (int offset = 0; offset < sources.size(); offset += MULTI_GET_SIZE) {
            var batch = sources.subList(offset, Math.min(offset + MULTI_GET_SIZE, sources.size()));
            var documents = new ArrayList<Map<String, Object>>();
            for (String sourceId : batch) {
                documents.add(evidenceRequest(sourceId, recipeIndex));
            }
            var hits = request("POST", "/_mget", Map.of("docs", documents)).path("docs");
            if (hits.size() != batch.size()) {
                throw new IllegalStateException("Incomplete alias source lookup");
            }
            // _mget은 문서를 찾지 못해도 요청 순서대로 각 문서의 조회 결과를 돌려준다.
            for (int i = 0; i < batch.size(); i++) {
                String sourceId = batch.get(i);
                var hit = hits.get(i);
                if (hit.has("error") || !hit.has("found")) {
                    throw new IllegalStateException("Unavailable alias source " + sourceId);
                }
                result.put(sourceId, IngredientEvidence.extract(sourceId, hit.path("_source")));
            }
        }
        return result;
    }

    private Map<String, Object> evidenceRequest(String sourceId, String recipeIndex) {
        String id = sourceId.split("/", 2)[1];
        if (sourceId.startsWith("product/")) {
            return Map.of("_index", "product", "_id", id, "_source", IngredientEvidence.PRODUCT_FIELDS.split(","));
        }
        String index = id.startsWith(RecipeDocument.USER_PREFIX) ? RecipeDocument.USER_INDEX : recipeIndex;
        return Map.of("_index", index, "_id", id, "_source", IngredientEvidence.RECIPE_FIELDS.split(","));
    }

    public List<JsonNode> jobs() {
        var response = request("POST", QUEUE + "/_search?allow_partial_search_results=false",
            Map.of("size", 32, "query", Map.of("match_all", Map.of())));
        if (response.path("timed_out").asBoolean() || response.path("_shards").path("failed").asInt() != 0) {
            throw new IllegalStateException("Incomplete alias job lookup");
        }
        List<JsonNode> jobs = new ArrayList<>();
        response.path("hits").path("hits").forEach(jobs::add);
        return jobs;
    }

    /** 게시할 사전에 모델 판정 문서 ID와 버전을 기록한 뒤 현재 사전을 교체한다. */
    public void publish(JsonNode previous, ObjectNode next) {
        storePairVotes(next);
        var original = previous.path("_source");
        if (needsSnapshot(original, next)) {
            next.put("version", original.path("version").asLong() + 1);
            saveSnapshot(next);
        }

        // 처리 위치만 바뀌어도 다음 갱신이 같은 상품과 레시피를 다시 읽지 않도록 저장한다.
        var written = request("PUT", HEAD + writeCondition(previous), next);
        if (!written.has("result")) {
            throw new IllegalStateException("Dictionary publication failed");
        }
    }

    private void storePairVotes(ObjectNode next) {
        for (var group : next.required("groups")) {
            for (var pair : group.path("votes")) {
                if (!pair.has("votes")) {
                    continue;
                }
                String id = "pair-votes-" + IngredientEvidence.digest(json,
                    List.of(pair.required("names"), pair.required("votes")));
                var written = request("PUT", "/ingredient-alias/_doc/" + id, pair);
                if (!written.has("result")) {
                    throw new IllegalStateException("Ingredient vote publication failed");
                }
                // 사전을 읽을 때마다 모델 답변까지 불러오지 않도록 별도 문서의 ID만 남긴다.
                var reference = (ObjectNode) pair;
                reference.remove("votes");
                reference.put("documentId", id);
            }
        }
    }

    private boolean needsSnapshot(JsonNode original, ObjectNode next) {
        return original.isMissingNode()
            || !original.at("/delta/schema").equals(next.at("/delta/schema"))
            || !original.path("groups").equals(next.required("groups"))
            || !original.required("withdrawn").equals(next.required("withdrawn"));
    }

    private void saveSnapshot(ObjectNode next) {
        ObjectNode archive = json.createObjectNode().setAll(next);
        archive.remove(List.of("delta", "reviewPairs"));
        String id = "snapshot-" + IngredientEvidence.digest(json, archive);
        request("PUT", "/ingredient-alias/_doc/" + id, archive);
    }

    /** 사전을 읽은 뒤 다른 작업이 게시한 내용을 덮어쓰지 않도록 Elasticsearch에 저장 조건을 보낸다. */
    private String writeCondition(JsonNode previous) {
        if (previous.isMissingNode()) {
            return "?op_type=create";
        }
        return "?if_seq_no=" + previous.required("_seq_no").asLong()
            + "&if_primary_term=" + previous.required("_primary_term").asLong();
    }

    /** 같은 검토 건의 같은 버전에 이미 결정이 접수됐다면 false를 반환한다. */
    public boolean reserveReview(String id, String revision, String decision) {
        try {
            var result = request("PUT", QUEUE + "/_create/review-" + id + "-" + revision + "?refresh=true",
                Map.of("reviewId", id, "revision", revision, "decision", decision));
            return "created".equals(result.required("result").asText());
        } catch (UncheckedIOException failure) {
            if (failure.getCause() instanceof ResponseException conflict
                && conflict.getResponse().getStatusLine().getStatusCode() == 409) {
                return false;
            }
            throw failure;
        }
    }

    public void acknowledge(List<JsonNode> jobs) {
        for (var job : jobs) {
            request("DELETE", QUEUE + "/_doc/" + URLEncoder.encode(job.path("_id").asText(), StandardCharsets.UTF_8),
                null);
        }
        if (!jobs.isEmpty()) {
            request("POST", QUEUE + "/_refresh", null);
        }
    }
}
