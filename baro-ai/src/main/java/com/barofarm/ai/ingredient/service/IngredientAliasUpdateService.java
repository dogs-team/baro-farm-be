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
    private static final int DELTA_SCHEMA = 3;
    private static final int POLICY_SCHEMA = 3;

    private final IngredientAliasRepository store;
    private final IngredientAiService model;

    public IngredientAliasUpdateService(IngredientAliasRepository store, IngredientAiService model) {
        this.store = store;
        this.model = model;
    }

    /** 대기 중인 요청을 한 번 처리한다. 초기화나 갱신이 필요하지 않으면 false를 반환한다. */
    public boolean runOnce() {
        var fields = "?_source_includes=delta.schema,delta.recipeIndex,delta.productCursor,delta.userRecipeCursor";
        var marker = store.request("GET", IngredientAliasRepository.HEAD + fields, null)
            .path("_source").path("delta");
        int schema = marker.path("schema").asInt();
        if (schema > DELTA_SCHEMA) {
            throw new IllegalStateException("Unsupported ingredient dictionary schema");
        }
        if (schema < DELTA_SCHEMA) {
            // 대기열이 생겨야 초기화 도중에 바뀐 상품도 나중에 확인할 수 있다.
            if (store.request("HEAD", IngredientAliasRepository.QUEUE, null).isMissingNode()) {
                return false;
            }
            bootstrap();
            return true;
        }

        var jobs = store.jobs();
        var deletions = store.completedDeletions();
        String recipeIndex = store.activeRecipe();
        if (!needsUpdate(marker, jobs, deletions, recipeIndex)) {
            return false;
        }
        updateDictionary(jobs, deletions, recipeIndex);
        // 갱신에 실패하면 다음 실행에서 같은 요청을 다시 읽어야 한다.
        store.acknowledge(jobs);
        store.clearDeletions(deletions);
        return true;
    }

    /** 변경이 없을 때는 상품별 근거와 별칭 묶음이 담긴 사전 전체를 읽지 않는다. */
    private boolean needsUpdate(JsonNode marker, List<JsonNode> jobs, Map<String, String> deletions,
                                String recipeIndex) {
        var productCursor = IndexCheckpoint.PRODUCT.read(store);
        var userCursor = IndexCheckpoint.USER_RECIPE.read(store);
        if (!jobs.isEmpty() || !deletions.isEmpty()) {
            return true;
        }
        if (!recipeIndex.equals(marker.path("recipeIndex").asText())) {
            return true;
        }
        if (!userCursor.isEmpty() && !userCursor.equals(marker.path("userRecipeCursor"))) {
            return true;
        }
        return !productCursor.equals(marker.path("productCursor"));
    }

    private void updateDictionary(List<JsonNode> jobs, Map<String, String> deletions, String recipeIndex) {
        var previous = store.request("GET", IngredientAliasRepository.HEAD, null);
        var next = (ObjectNode) previous.required("_source").deepCopy();
        var delta = (ObjectNode) next.required("delta");
        var sourceIds = new TreeSet<String>();
        deletions.forEach((id, token) -> sourceIds.add("product/" + id));
        var withdrawalNames = new TreeSet<String>();
        boolean withdrawalsChanged = applyWithdrawals(next, jobs, withdrawalNames);
        for (var job : jobs) {
            for (var productId : job.path("_source").path("products")) {
                sourceIds.add("product/" + productId.asText());
            }
        }

        // 사전 전체를 읽는 동안 상품이나 사용자 레시피가 추가됐을 수 있어 처리할 범위를 다시 확인한다.
        boolean productsChanged = collectChangedProducts(delta, sourceIds);
        boolean userRecipesChanged = collectChangedUserRecipes(delta, sourceIds);
        boolean recipesReplaced = collectReplacedRecipes(delta, sourceIds, recipeIndex);

        var inputs = store.evidence(sourceIds, recipeIndex);
        var changedNames = updateSources(delta, inputs);
        var affected = new TreeSet<>(changedNames);
        affected.addAll(withdrawalNames);
        applyReviews(next, jobs, affected);
        var lookup = new EvidenceLookup(store, recipeIndex, delta.required("sourceNames"), inputs);
        var groups = new AffectedAliasGroups(store.json(), model, lookup::rows);
        rebuild(next, delta, affected, changedNames, lookup, groups);

        // 별칭이 그대로여도 다음 실행이 같은 문서를 다시 읽지 않도록 처리 위치를 저장한다.
        if (productsChanged || userRecipesChanged || withdrawalsChanged || recipesReplaced || !affected.isEmpty()) {
            if (!recipeIndex.equals(store.activeRecipe())
                || !inputs.equals(store.evidence(inputs.keySet(), recipeIndex))) {
                throw new IllegalStateException("Ingredient evidence changed during verification");
            }
            store.publish(previous, next);
        }
    }

    private boolean collectChangedProducts(ObjectNode delta, Set<String> sourceIds) {
        var current = IndexCheckpoint.PRODUCT.read(store);
        var previous = delta.required("productCursor");
        if (current.equals(previous)) {
            return false;
        }
        delta.set("productCursor", IndexCheckpoint.PRODUCT.collect(store, previous, current,
            delta.required("sourceNames"), sourceIds));
        return true;
    }

    private boolean collectChangedUserRecipes(ObjectNode delta, Set<String> sourceIds) {
        var current = IndexCheckpoint.USER_RECIPE.read(store);
        if (current.isEmpty() || current.equals(delta.path("userRecipeCursor"))) {
            return false;
        }
        delta.set("userRecipeCursor", IndexCheckpoint.USER_RECIPE.collect(store, delta.path("userRecipeCursor"),
            current, delta.required("sourceNames"), sourceIds));
        return true;
    }

    private boolean collectReplacedRecipes(ObjectNode delta, Set<String> sourceIds, String recipeIndex) {
        if (recipeIndex.equals(delta.required("recipeIndex").asText())) {
            return false;
        }
        var hashes = store.manifest(recipeIndex);
        sourceIds.addAll(changedRecipeIds(delta.required("recipeHashes"), hashes));
        delta.set("recipeHashes", hashes);
        delta.put("recipeIndex", recipeIndex);
        return true;
    }

    /** 처음 사전을 만들거나 이전 형식의 사전을 읽을 때 상품과 레시피 전체에서 재료를 찾는다. */
    private void bootstrap() {
        var previous = store.request("GET", IngredientAliasRepository.HEAD, null);
        if (previous.path("_source").path("delta").path("schema").asInt() == DELTA_SCHEMA) {
            return;
        }
        var next = previous.isMissingNode() ? store.json().createObjectNode()
            : (ObjectNode) previous.required("_source").deepCopy();
        next.put("policySchema", POLICY_SCHEMA);
        next.withArray("groups");
        next.withArray("withdrawn");
        applyWithdrawals(next, store.jobs(), new TreeSet<>());
        var delta = next.putObject("delta");
        delta.put("schema", DELTA_SCHEMA);
        delta.putObject("productHashes");
        delta.putObject("sourceNames");
        delta.putObject("suggestions");
        String recipe = store.activeRecipe();
        delta.put("recipeIndex", recipe);
        var cursor = IndexCheckpoint.PRODUCT.read(store);
        delta.set("productCursor", cursor);
        var inputs = loadInitialEvidence(recipe, delta);
        var affected = updateSources(delta, inputs);
        // 상품과 레시피에서 더 이상 쓰지 않는 이름도 기존 별칭 묶음에서 빼야 한다.
        next.withArray("groups").forEach(g -> g.required("names").forEach(n -> affected.add(n.asText())));
        var lookup = new EvidenceLookup(store, recipe, delta.required("sourceNames"), inputs);
        var groups = new AffectedAliasGroups(store.json(), model, lookup::rows);
        var prior = previous.path("_source").path("delta");
        if (canReuseSuggestions(prior, delta, recipe, cursor, affected)) {
            // 전에 제안한 별칭은 비교 대상으로만 사용한다. 같은 재료로 묶을지는 다시 판단한다.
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

    private Map<String, List<IngredientEvidence>> loadInitialEvidence(String recipe, ObjectNode delta) {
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
        return inputs;
    }

    private static boolean canReuseSuggestions(JsonNode prior, ObjectNode delta, String recipe,
                                               JsonNode productCursor, Set<String> affected) {
        if (!recipe.equals(prior.path("recipeIndex").asText())
            || !productCursor.equals(prior.path("productCursor"))) {
            return false;
        }
        var suggestions = prior.path("suggestions");
        if (!suggestions.isObject() || !prior.path("sourceNames").equals(delta.required("sourceNames"))) {
            return false;
        }
        return affected.stream().allMatch(name -> suggestions.path(name).isArray());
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

    /** 관리자가 검토한 근거와 현재 사전에 기록된 근거가 다르면 그 결정을 적용하지 않는다. */
    private void applyReviews(ObjectNode head, List<JsonNode> jobs, Set<String> affected) {
        for (var job : jobs) {
            var command = job.required("_source");
            if (!command.has("reviewId")) {
                continue;
            }
            String reviewId = command.required("reviewId").asText();
            var pair = head.path("reviewPairs").path(reviewId);
            if (!"PENDING".equals(pair.path("status").asText())) {
                continue;
            }
            if (!pair.required("revision").equals(command.required("revision"))) {
                continue;
            }
            ((ObjectNode) pair).put("status", command.required("decision").asText());
            pair.required("names").forEach(name -> affected.add(name.asText()));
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
            var names = sortedWithdrawalNames(pair);
            JsonNode sorted = store.json().valueToTree(names);
            if (withdrawn.valueStream().anyMatch(sorted::equals)) {
                continue;
            }
            withdrawn.add(sorted);
            head.withObjectProperty("reviewPairs").remove(IngredientEvidence.digest(store.json(), names));
            affected.addAll(names);
            includeGroupsContaining(head, names, affected);
            changed = true;
        }
        return changed;
    }

    /** 계란과 달걀을 어느 순서로 철회해도 같은 요청으로 처리한다. */
    private static List<String> sortedWithdrawalNames(JsonNode pair) {
        if (pair.size() != 2 || !pair.get(0).isTextual() || !pair.get(1).isTextual()) {
            throw new IllegalStateException("Invalid ingredient withdrawal");
        }
        return List.of(pair.get(0).asText(), pair.get(1).asText()).stream().sorted().toList();
    }

    /** 두 이름의 연결을 끊으면 함께 묶였던 다른 이름도 어느 쪽과 같은 재료인지 다시 판단해야 한다. */
    private static void includeGroupsContaining(ObjectNode head, List<String> names, Set<String> affected) {
        for (var group : head.withArray("groups")) {
            var members = group.required("names");
            if (members.valueStream().anyMatch(member -> names.contains(member.asText()))) {
                members.forEach(member -> affected.add(member.asText()));
            }
        }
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
