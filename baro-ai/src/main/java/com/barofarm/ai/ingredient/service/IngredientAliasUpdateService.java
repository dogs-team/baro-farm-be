package com.barofarm.ai.ingredient.service;

import com.barofarm.ai.ingredient.dto.IngredientEvidence;
import com.barofarm.ai.ingredient.repository.IngredientAliasRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** 변경된 상품 ID와 마지막으로 게시한 레시피 목록을 읽고 해당 재료의 별칭 사전을 갱신한다. */
@Component
@ConditionalOnProperty(name = "baro.recipe.ingredient-alias.enabled", havingValue = "true")
public class IngredientAliasUpdateService {
    private final IngredientAliasRepository store;
    private final IngredientAiService model;

    public IngredientAliasUpdateService(IngredientAliasRepository store, IngredientAiService model) {
        this.store = store;
        this.model = model;
    }

    public boolean runOnce() {
        var fields = "?_source_includes=delta.schema,delta.recipeIndex,delta.productCursor,delta.userRecipeCursor";
        var marker = store.request("GET", IngredientAliasRepository.HEAD + fields, null)
            .path("_source").path("delta");
        if (marker.path("schema").asInt() != 3) {
            if (marker.path("schema").asInt() > 3) {
                throw new IllegalStateException("Unsupported ingredient dictionary schema");
            }
            if (store.request("HEAD", IngredientAliasRepository.QUEUE, null).isMissingNode()) {
                return false;
            }
            bootstrap();
            return true;
        }
        var jobs = store.jobs();
        var deletions = store.completedDeletions();
        String recipe = store.activeRecipe();
        var cursor = IndexCheckpoint.PRODUCT.read(store);
        var userCursor = IndexCheckpoint.USER_RECIPE.read(store);
        if (jobs.isEmpty() && deletions.isEmpty()
            && recipe.equals(marker.path("recipeIndex").asText())
            && (userCursor.isEmpty() || userCursor.equals(marker.path("userRecipeCursor")))
            && cursor.equals(marker.path("productCursor"))) {
            return false;
        }

        var previous = store.request("GET", IngredientAliasRepository.HEAD, null);
        var next = (ObjectNode) previous.required("_source").deepCopy();
        var delta = (ObjectNode) next.required("delta");
        var ids = new TreeSet<String>();
        deletions.forEach((id, token) -> ids.add("product/" + id));
        var withdrawalNames = new TreeSet<String>();
        boolean corrected = applyWithdrawals(next, jobs, withdrawalNames);
        jobs.forEach(job -> job.path("_source").path("products").forEach(id -> ids.add("product/" + id.asText())));
        cursor = IndexCheckpoint.PRODUCT.read(store);
        boolean advanced = !cursor.equals(delta.required("productCursor"));
        if (advanced) {
            delta.set("productCursor", IndexCheckpoint.PRODUCT.collect(store, delta.required("productCursor"), cursor,
                delta.required("sourceNames"), ids));
        }
        userCursor = IndexCheckpoint.USER_RECIPE.read(store);
        boolean registered = !userCursor.isEmpty() && !userCursor.equals(delta.path("userRecipeCursor"));
        if (registered) {
            delta.set("userRecipeCursor", IndexCheckpoint.USER_RECIPE.collect(store, delta.path("userRecipeCursor"),
                userCursor, delta.required("sourceNames"), ids));
        }
        boolean switched = !recipe.equals(delta.required("recipeIndex").asText());
        if (switched) {
            var hashes = store.manifest(recipe);
            ids.addAll(changedRecipeIds(delta.required("recipeHashes"), hashes));
            delta.set("recipeHashes", hashes);
            delta.put("recipeIndex", recipe);
        }

        var inputs = store.evidence(ids, recipe);
        var changedNames = updateSources(delta, inputs);
        var affected = new TreeSet<>(changedNames);
        affected.addAll(withdrawalNames);
        applyReviews(next, jobs, affected);
        var lookup = new EvidenceLookup(store, recipe, delta.required("sourceNames"), inputs);
        var groups = new AffectedAliasGroups(store.json(), model, lookup::rows);
        rebuild(next, delta, affected, changedNames, lookup, groups);
        if (advanced || registered || corrected || switched || !affected.isEmpty()) {
            if (!recipe.equals(store.activeRecipe()) || !inputs.equals(store.evidence(inputs.keySet(), recipe))) {
                throw new IllegalStateException("Ingredient evidence changed during verification");
            }
            store.publish(previous, next);
        }
        store.acknowledge(jobs);
        store.clearDeletions(deletions);
        return true;
    }

    private void bootstrap() {
        var previous = store.request("GET", IngredientAliasRepository.HEAD, null);
        if (previous.path("_source").path("delta").path("schema").asInt() == 3) {
            return;
        }
        var next = previous.isMissingNode() ? store.json().createObjectNode()
            : (ObjectNode) previous.required("_source").deepCopy();
        next.put("policySchema", 3);
        next.withArray("groups");
        next.withArray("withdrawn");
        applyWithdrawals(next, store.jobs(), new TreeSet<>());
        var delta = next.putObject("delta");
        delta.put("schema", 3);
        delta.putObject("productHashes");
        delta.putObject("sourceNames");
        delta.putObject("suggestions");
        String recipe = store.activeRecipe();
        delta.put("recipeIndex", recipe);
        var cursor = IndexCheckpoint.PRODUCT.read(store);
        delta.set("productCursor", cursor);
        if (store.request("POST", "/product," + recipe + "/_refresh", null)
            .required("_shards").required("failed").asInt() != 0) {
            throw new IllegalStateException("Incomplete catalog refresh");
        }
        Map<String, List<IngredientEvidence>> inputs = new java.util.TreeMap<>();
        store.scan("product", IngredientEvidence.PRODUCT_FIELDS, hit -> {
            String id = "product/" + hit.required("_id").asText();
            inputs.put(id, IngredientEvidence.extract(id, hit.required("_source")));
        });
        var hashes = delta.putObject("recipeHashes");
        store.scan(recipe, IngredientEvidence.RECIPE_FIELDS, hit -> {
            String id = hit.required("_id").asText();
            var source = hit.required("_source");
            hashes.put(id, RecipePublishService.evidenceHash(store.json(), source));
            inputs.put("recipe/" + id, IngredientEvidence.extract("recipe/" + id, source));
        });
        var userCursor = IndexCheckpoint.USER_RECIPE.read(store);
        if (!userCursor.isEmpty()) {
            var ids = new TreeSet<String>();
            delta.set("userRecipeCursor", IndexCheckpoint.USER_RECIPE.collect(store, delta.path("userRecipeCursor"),
                userCursor, delta.required("sourceNames"), ids));
            inputs.putAll(store.evidence(ids, recipe));
        }
        var affected = updateSources(delta, inputs);
        // Old groups whose last source disappeared must also be reconsidered.
        next.withArray("groups").forEach(g -> g.required("names").forEach(n -> affected.add(n.asText())));
        var lookup = new EvidenceLookup(store, recipe, delta.required("sourceNames"), inputs);
        var groups = new AffectedAliasGroups(store.json(), model, lookup::rows);
        var prior = previous.path("_source").path("delta");
        if (recipe.equals(prior.path("recipeIndex").asText()) && cursor.equals(prior.path("productCursor"))
            && prior.path("suggestions").isObject() && prior.path("sourceNames").equals(delta.required("sourceNames"))
            && affected.stream().allMatch(n -> prior.path("suggestions").path(n).isArray())) {
            // Only the registration rule changed. Old suggestions are candidates, never votes.
            var proposals = (ObjectNode) prior.required("suggestions");
            delta.set("suggestions", proposals.deepCopy());
            next.set("groups", groups.rebuild(next, affected, proposals));
        } else {
            rebuild(next, delta, affected, affected, lookup, groups);
        }
        if (!recipe.equals(store.activeRecipe()) || !cursor.equals(IndexCheckpoint.PRODUCT.read(store))) {
            throw new IllegalStateException("Catalog changed during bootstrap");
        }
        store.publish(previous, next);
    }

    private void rebuild(ObjectNode next, ObjectNode delta, Set<String> affected, Set<String> changedNames,
                         EvidenceLookup lookup, AffectedAliasGroups groups) {
        if (affected.isEmpty()) {
            return;
        }
        var proposals = (ObjectNode) delta.required("suggestions");
        for (String name : changedNames) {
            var rows = lookup.rows(name);
            if (rows.isEmpty()) {
                proposals.remove(name);
            } else {
                proposals.set(name, store.json().valueToTree(model.suggest(name, rows)));
            }
        }
        next.set("groups", groups.rebuild(next, affected, proposals));
    }

    private void applyReviews(ObjectNode head, List<JsonNode> jobs, Set<String> affected) {
        for (var job : jobs) {
            var command = job.required("_source");
            if (!command.has("reviewId")) {
                continue;
            }
            var pair = head.path("reviewPairs").path(command.required("reviewId").asText());
            if ("PENDING".equals(pair.path("status").asText())
                && pair.required("revision").equals(command.required("revision"))) {
                ((ObjectNode) pair).put("status", command.required("decision").asText());
                pair.required("names").forEach(name -> affected.add(name.asText()));
            }
        }
    }

    private boolean applyWithdrawals(ObjectNode head, List<JsonNode> jobs, Set<String> affected) {
        var withdrawn = head.withArray("withdrawn");
        boolean changed = false;
        for (var job : jobs) {
            var pair = job.path("_source").path("withdraw");
            if (pair.isMissingNode()) {
                continue;
            }
            if (pair.size() != 2 || !pair.get(0).isTextual() || !pair.get(1).isTextual()) {
                throw new IllegalStateException("Invalid ingredient withdrawal");
            }
            var names = List.of(pair.get(0).asText(), pair.get(1).asText()).stream().sorted().toList();
            JsonNode sorted = store.json().valueToTree(names);
            if (withdrawn.valueStream().noneMatch(sorted::equals)) {
                withdrawn.add(sorted);
                head.withObjectProperty("reviewPairs").remove(IngredientEvidence.digest(store.json(), names));
                affected.addAll(names);
                head.withArray("groups").forEach(g -> {
                    if (g.required("names").valueStream().anyMatch(n -> names.contains(n.asText()))) {
                        g.required("names").forEach(n -> affected.add(n.asText()));
                    }
                });
                changed = true;
            }
        }
        return changed;
    }

    static Set<String> changedRecipeIds(JsonNode before, JsonNode after) {
        var keys = new TreeSet<String>();
        before.fieldNames().forEachRemaining(keys::add);
        after.fieldNames().forEachRemaining(keys::add);
        var changes = new TreeSet<String>();
        keys.stream().filter(id -> !before.path(id).equals(after.path(id))).forEach(id -> changes.add("recipe/" + id));
        return changes;
    }

    private Set<String> updateSources(ObjectNode delta, Map<String, List<IngredientEvidence>> inputs) {
        var sources = (ObjectNode) delta.required("sourceNames");
        var hashes = (ObjectNode) delta.required("productHashes");
        var affected = new TreeSet<String>();
        for (var entry : inputs.entrySet()) {
            String id = entry.getKey();
            var rows = entry.getValue();
            if (id.startsWith("product/")) {
                String key = id.substring("product/".length());
                String hash = rows.isEmpty() ? "" : rows.getFirst().productHash(store.json());
                if (hash.equals(hashes.path(key).asText(""))) {
                    continue;
                }
                if (hash.isEmpty()) {
                    hashes.remove(key);
                } else {
                    hashes.put(key, hash);
                }
            }
            sources.path(id).forEach(name -> affected.add(name.asText()));
            var names = rows.stream().map(IngredientEvidence::name).distinct().sorted().toList();
            affected.addAll(names);
            if (names.isEmpty()) {
                sources.remove(id);
            } else {
                sources.set(id, store.json().valueToTree(names));
            }
        }
        return affected;
    }

    private static final class EvidenceLookup {
        private final IngredientAliasRepository store;
        private final String recipe;
        private final Map<String, Set<String>> owners = new HashMap<>();
        private final Map<String, List<IngredientEvidence>> documents;
        private final Map<String, List<IngredientEvidence>> byName = new HashMap<>();

        EvidenceLookup(IngredientAliasRepository store, String recipe, JsonNode sources,
                       Map<String, List<IngredientEvidence>> inputs) {
            this.store = store;
            this.recipe = recipe;
            this.documents = inputs;
            sources.properties().forEach(entry -> entry.getValue().forEach(n ->
                owners.computeIfAbsent(n.asText(), ignored -> new TreeSet<>()).add(entry.getKey())));
        }

        List<IngredientEvidence> rows(String name) {
            return byName.computeIfAbsent(name, n -> {
                var ids = owners.getOrDefault(n, Set.of());
                var missing = ids.stream().filter(id -> !documents.containsKey(id)).toList();
                documents.putAll(store.evidence(missing, recipe));
                return ids.stream().flatMap(id -> documents.get(id).stream())
                    .filter(row -> n.equals(row.name())).toList();
            });
        }
    }
}
