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

@Component
public class IngredientAliasRepository {
    public static final String HEAD = "/ingredient-alias/_doc/current";
    public static final String QUEUE = "/ingredient-alias-pending";
    private final RestClient client;
    private final ObjectMapper json;

    public ObjectMapper json() {
        return json;
    }

    public IngredientAliasRepository(RestClient client, ObjectMapper json) {
        this.client = client;
        this.json = json;
    }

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

    // Source IDs being deleted survive a writer crash between the ES delete and its change notification.
    private static final String DELETIONS = "/ingredient-alias/_update/deleting?retry_on_conflict=8";

    public void beginDeletions(Map<String, String> tokens) {
        var script = Map.of("source", "ctx._source.ids.putAll(params.ids)", "params", Map.of("ids", tokens));
        request("POST", DELETIONS, Map.of("script", script, "upsert", Map.of("ids", tokens)));
    }

    public Map<String, String> completedDeletions() {
        var intents = request("GET", "/ingredient-alias/_source/deleting", null).path("ids");
        Map<String, String> completed = new LinkedHashMap<>();
        var ids = new ArrayList<String>();
        intents.fieldNames().forEachRemaining(ids::add);
        for (int offset = 0; offset < ids.size(); offset += 100) {
            var batch = ids.subList(offset, Math.min(offset + 100, ids.size()));
            var docs = request("POST", "/product/_mget?_source=false", Map.of("ids", batch)).required("docs");
            for (var doc : docs) {
                if (!doc.required("found").asBoolean()) {
                    String id = doc.required("_id").asText();
                    completed.put(id, intents.required(id).asText());
                }
            }
        }
        return completed;
    }

    public void clearDeletions(Map<String, String> tokens) {
        if (!tokens.isEmpty()) {
            var script = "for (def entry : params.ids.entrySet()) {"
                + " if (entry.getValue().equals(ctx._source.ids[entry.getKey()]))"
                + " { ctx._source.ids.remove(entry.getKey()); } }";
            request("POST", DELETIONS, Map.of("script", Map.of("source", script, "params", Map.of("ids", tokens))));
        }
    }

    public void enableCapture() {
        for (var index : List.of("/ingredient-alias", QUEUE)) {
            if (request("HEAD", index, null).isMissingNode()) {
                try {
                    request("PUT", index, Map.of("mappings", Map.of("dynamic", false)));
                } catch (UncheckedIOException ex) {
                    if (request("HEAD", index, null).isMissingNode()) {
                        throw ex;
                    }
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

    public Map<String, List<IngredientEvidence>> evidence(Collection<String> ids, String recipeIndex) {
        Map<String, List<IngredientEvidence>> result = new LinkedHashMap<>();
        var sources = new ArrayList<>(ids);
        for (int offset = 0; offset < sources.size(); offset += 100) {
            var batch = sources.subList(offset, Math.min(offset + 100, sources.size()));
            var docs = batch.stream().map(source -> {
                var product = source.startsWith("product/");
                String id = source.split("/", 2)[1];
                String index = id.startsWith(RecipeDocument.USER_PREFIX) ? RecipeDocument.USER_INDEX : recipeIndex;
                return Map.of("_index", product ? "product" : index, "_id", id,
                    "_source", (product ? IngredientEvidence.PRODUCT_FIELDS
                        : IngredientEvidence.RECIPE_FIELDS).split(","));
            }).toList();
            var response = request("POST", "/_mget", Map.of("docs", docs)).path("docs");
            if (response.size() != batch.size()) {
                throw new IllegalStateException("Incomplete alias source lookup");
            }
            for (int i = 0; i < batch.size(); i++) {
                var hit = response.get(i);
                if (hit.has("error") || !hit.has("found")) {
                    throw new IllegalStateException("Unavailable alias source " + batch.get(i));
                }
                result.put(batch.get(i), IngredientEvidence.extract(batch.get(i), hit.path("_source")));
            }
        }
        return result;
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

    private void storePairVotes(ObjectNode next) {
        for (var group : next.required("groups")) {
            for (var pair : group.path("votes")) {
                if (pair.has("votes")) {
                    String id = "pair-votes-" + IngredientEvidence.digest(json,
                        List.of(pair.required("names"), pair.required("votes")));
                    var written = request("PUT", "/ingredient-alias/_doc/" + id, pair);
                    if (!written.has("result")) {
                        throw new IllegalStateException("Ingredient vote publication failed");
                    }
                    var reference = (ObjectNode) pair;
                    reference.remove("votes");
                    reference.put("documentId", id);
                }
            }
        }
    }

    public void publish(JsonNode previous, ObjectNode next) {
        storePairVotes(next);
        var original = previous.path("_source");
        if (original.isMissingNode() || !original.at("/delta/schema").equals(next.at("/delta/schema"))
            || !original.path("groups").equals(next.required("groups"))
            || !original.required("withdrawn").equals(next.required("withdrawn"))) {
            next.put("version", original.path("version").asLong() + 1);
            ObjectNode archive = json.createObjectNode().setAll(next);
            archive.remove(List.of("delta", "reviewPairs"));
            request("PUT", "/ingredient-alias/_doc/snapshot-" + IngredientEvidence.digest(json, archive), archive);
        }
        String condition = previous.isMissingNode() ? "?op_type=create"
            : "?if_seq_no=" + previous.required("_seq_no").asLong()
                + "&if_primary_term=" + previous.required("_primary_term").asLong();
        var written = request("PUT", HEAD + condition, next);
        if (!written.has("result")) {
            throw new IllegalStateException("Dictionary publication failed");
        }
    }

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
