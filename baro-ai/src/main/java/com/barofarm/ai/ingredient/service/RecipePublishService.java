package com.barofarm.ai.ingredient.service;

import com.barofarm.ai.ingredient.dto.IngredientEvidence;
import com.barofarm.ai.ingredient.repository.IngredientAliasRepository;
import com.barofarm.ai.recipe.document.RecipeDocument;
import com.barofarm.ai.recipe.repository.RecipeRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.elasticsearch.client.ResponseException;
import org.springframework.stereotype.Component;

/** 공공 레시피의 재료명과 인용 근거를 검증하고 검색 색인을 게시한다. */
@Component
public class RecipePublishService {
    private static final int BULK_SIZE = 100;
    private final IngredientAliasRepository store;
    private final AliasChangeSignal signal;

    RecipePublishService(IngredientAliasRepository store, AliasChangeSignal signal) {
        this.store = store;
        this.signal = signal;
    }

    /** 공공 레시피 전체를 게시하고 검색에 사용할 색인 이름을 반환한다. */
    public synchronized String publish(List<JsonNode> records) {
        var hashes = validateAndHashRecipes(records);
        var properties = RecipeRepository.indexProperties();
        String index = "recipe-snapshot-" + IngredientEvidence.digest(store.json(), records).substring(0, 24);
        var activeIndices = store.request("GET", "/_alias/recipe", null);
        if (activeIndices.size() == 1 && activeIndices.has(index)) {
            // 이전 요청이 검색 색인을 바꾼 뒤 사전 갱신을 알리기 전에 중단됐을 수 있다.
            signal.changed();
            return index;
        }

        if (store.request("HEAD", "/" + index, null).isMissingNode()) {
            store.request("PUT", "/" + index, Map.of("mappings", Map.of("dynamic", "strict", "properties", properties,
                "_meta", Map.of("ingredientAliasHashes", hashes))));
        }
        writeRecipes(index, records);
        verifySnapshot(index, records.size());
        try {
            switchSearchIndex(activeIndices, index);
        } catch (UncheckedIOException failure) {
            if (!(failure.getCause() instanceof ResponseException)) {
                signalIfSwitchCompleted(index, failure);
            }
            throw failure;
        }
        signal.changed();
        return index;
    }

    /** 전환 응답만 유실됐다면 원래 오류는 호출자에게 알리고 사전 갱신은 이어 간다. */
    private void signalIfSwitchCompleted(String index, UncheckedIOException failure) {
        try {
            if (index.equals(store.activeRecipe())) {
                signal.changed();
            }
        } catch (UncheckedIOException | IllegalStateException checkFailure) {
            failure.addSuppressed(checkFailure);
        }
    }

    private Map<String, String> validateAndHashRecipes(List<JsonNode> records) {
        if (records == null || records.isEmpty()) {
            throw new IllegalArgumentException("Empty recipe snapshot");
        }
        var hashes = new TreeMap<String, String>();
        for (var recipe : records) {
            validateRecipe(recipe);
            String id = recipe.required("recipeId").asText();
            if (id.startsWith(RecipeDocument.USER_PREFIX)) {
                throw new IllegalArgumentException("사용자 글의 ID는 공공데이터에 사용할 수 없습니다.");
            }
            if (hashes.putIfAbsent(id, evidenceHash(store.json(), recipe)) != null) {
                throw new IllegalArgumentException("Invalid or repeated recipe");
            }
        }
        return hashes;
    }

    /** 재료 사전을 갱신할 때 레시피의 재료명과 인용 근거가 바뀌었는지 비교하는 값이다. */
    static String evidenceHash(ObjectMapper json, JsonNode source) {
        var fields = new ArrayList<JsonNode>();
        for (var field : IngredientEvidence.RECIPE_FIELDS.split(",")) {
            fields.add(source.path(field));
        }
        return IngredientEvidence.digest(json, fields);
    }

    private static boolean hasText(JsonNode value) {
        return value.isTextual() && !value.asText().isBlank();
    }

    private static void validateRecipe(JsonNode recipe) {
        for (String field : List.of("recipeId", "title", "ingredientsText", "sourceKind", "sourceHash",
            "sourceUrl", "sourceCredit", "normalizationVersion")) {
            if (!hasText(recipe.path(field))) {
                throw new IllegalArgumentException("Missing recipe field " + field);
            }
        }
        var sourceRow = recipe.path("sourceRow");
        var steps = recipe.path("steps");
        if (!sourceRow.isIntegralNumber() || sourceRow.asInt() < 1
            || !steps.isArray() || steps.isEmpty() || !steps.valueStream().allMatch(RecipePublishService::hasText)) {
            throw new IllegalArgumentException("Invalid recipe source or steps");
        }
        validateIngredientList(recipe);
        validateStepIngredients(recipe);
    }

    private static void validateIngredientList(JsonNode recipe) {
        var evidence = recipe.path("ingredientEvidence");
        var keys = recipe.path("ingredientKeys");
        if (!evidence.isArray() || !keys.isArray() || evidence.isEmpty()) {
            throw new IllegalArgumentException("Missing recipe ingredient evidence");
        }
        var citedKeys = new TreeSet<String>();
        for (var citation : evidence) {
            if (!hasText(citation.path("form"))) {
                throw new IllegalArgumentException("Invalid ingredient citation");
            }
            citedKeys.add(validateCitation(citation, recipe.path("ingredientsText")));
        }
        validateKeys(keys, citedKeys);
    }

    private static void validateStepIngredients(JsonNode recipe) {
        var evidence = recipe.path("stepIngredientEvidence");
        var keys = recipe.path("stepIngredientKeys");
        if (!evidence.isArray() || !keys.isArray()) {
            throw new IllegalArgumentException("Missing recipe ingredient evidence");
        }
        var citedKeys = new TreeSet<String>();
        for (var citation : evidence) {
            int stepNumber = citation.path("stepNumber").asInt();
            var step = recipe.path("steps").path(stepNumber - 1);
            citedKeys.add(validateCitation(citation, step));
        }
        validateKeys(keys, citedKeys);
    }

    private static String validateCitation(JsonNode citation, JsonNode source) {
        var quote = citation.path("quote");
        if (!hasText(citation.path("key")) || !hasText(quote) || !source.asText("").contains(quote.asText())) {
            throw new IllegalArgumentException("Invalid ingredient citation");
        }
        return citation.required("key").asText();
    }

    private static void validateKeys(JsonNode keys, Set<String> citedKeys) {
        // 같은 재료를 여러 번 인용할 수 있지만 검색용 재료명 목록에는 한 번만 넣는다.
        var listedKeys = new TreeSet<String>();
        for (var key : keys) {
            listedKeys.add(key.asText());
        }
        if (keys.size() != citedKeys.size() || !citedKeys.equals(listedKeys)) {
            throw new IllegalArgumentException("Ingredient keys disagree with citations");
        }
    }

    private void writeRecipes(String index, List<JsonNode> records) {
        for (int offset = 0; offset < records.size(); offset += BULK_SIZE) {
            int end = Math.min(records.size(), offset + BULK_SIZE);
            var bulk = new StringBuilder();
            for (var recipe : records.subList(offset, end)) {
                // Elasticsearch는 한 줄에 색인 명령을, 다음 줄에 해당 레시피를 받는다.
                var command = Map.of("index", Map.of("_id", recipe.get("recipeId").asText()));
                bulk.append(store.json().valueToTree(command).toString()).append('\n').append(recipe).append('\n');
            }
            if (store.request("POST", "/" + index + "/_bulk", bulk.toString()).required("errors").asBoolean()) {
                throw new IllegalStateException("Recipe bulk write failed");
            }
        }
    }

    private void verifySnapshot(String index, int expectedCount) {
        var refresh = store.request("POST", "/" + index + "/_refresh", null);
        var count = store.request("GET", "/" + index + "/_count", null);
        if (refresh.required("_shards").required("failed").asInt() != 0
            || count.required("_shards").required("failed").asInt() != 0
            || count.required("count").asInt() != expectedCount) {
            throw new IllegalStateException("Incomplete recipe snapshot");
        }
    }

    /** 검색 대상이 비는 순간이 없도록 기존 색인 연결을 끊고 새 색인을 연결하는 요청을 함께 보낸다. */
    private void switchSearchIndex(JsonNode activeIndices, String index) {
        var actions = new ArrayList<Object>();
        var names = activeIndices.fieldNames();
        while (names.hasNext()) {
            String name = names.next();
            actions.add(Map.of("remove", Map.of("index", name, "alias", "recipe", "must_exist", true)));
        }
        actions.add(Map.of("add", Map.of("index", index, "alias", "recipe")));
        var published = store.request("POST", "/_aliases", Map.of("actions", actions));
        if (!published.required("acknowledged").asBoolean() || published.path("errors").asBoolean()) {
            throw new IllegalStateException("Recipe alias publication unconfirmed");
        }
    }
}
