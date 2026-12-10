package com.barofarm.ai.common.ingredient.delta;

import com.barofarm.ai.search.exception.SearchErrorCode;
import com.barofarm.dto.ResponseDto;
import com.barofarm.exception.CustomException;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Local maintenance commands use the existing reindex admin credential. */
@RestController
@RequestMapping("${api.v1}/search/admin/ingredients")
class IngredientCatalogAdmin {
    private final String token;
    private final AliasStore store;
    private final AliasChangeSignal signal;
    private final RecipePublication recipes;
    private final boolean enabled;

    IngredientCatalogAdmin(@Value("${baro.ai.admin-token:}") String token, AliasStore store, AliasChangeSignal signal,
                           RecipePublication recipes, @Value("${baro.recipe.ingredient-alias.enabled:false}")
                           boolean enabled) {
        this.token = token;
        this.store = store;
        this.signal = signal;
        this.recipes = recipes;
        this.enabled = enabled;
    }

    @PostMapping("/recipes")
    ResponseDto<String> publish(@RequestHeader("X-Admin-Token") String supplied, @RequestBody List<JsonNode> docs) {
        authorize(supplied);
        return ResponseDto.ok(recipes.publish(docs));
    }

    @PostMapping("/initialize")
    ResponseDto<Boolean> initialize(@RequestHeader("X-Admin-Token") String supplied) {
        authorize(supplied);
        requireEnabled();
        store.enableCapture();
        signal.changed();
        return ResponseDto.ok(true);
    }

    @PostMapping("/resume")
    ResponseDto<Boolean> resume(@RequestHeader("X-Admin-Token") String supplied,
                                @RequestBody Map<String, String> catalog) {
        authorize(supplied);
        requireEnabled();
        if (!store.request("GET", "/", null).required("cluster_uuid").asText().equals(catalog.get("cluster"))) {
            throw new IllegalArgumentException("Product writer uses another catalog");
        }
        signal.changed();
        return ResponseDto.ok(true);
    }

    @GetMapping("/reviews")
    ResponseDto<JsonNode> reviews(@RequestHeader("X-Admin-Token") String supplied) {
        authorize(supplied);
        requireEnabled();
        var pairs = reviewPairs();
        return ResponseDto.ok(pairs.isObject() ? pairs : store.json.createObjectNode());
    }

    record Review(String revision, String decision) { }

    @PostMapping("/reviews/{id}")
    ResponseDto<Boolean> review(@RequestHeader("X-Admin-Token") String supplied, @PathVariable String id,
                                @RequestBody Review review) {
        authorize(supplied);
        requireEnabled();
        if (!"APPROVE".equals(review.decision()) && !"REJECT".equals(review.decision())) {
            throw new IllegalArgumentException("Expected APPROVE or REJECT");
        }
        var pair = reviewPairs().path(id);
        if (!"PENDING".equals(pair.path("status").asText())
            || !pair.path("revision").asText().equals(review.revision())) {
            throw new CustomException(SearchErrorCode.INGREDIENT_REVIEW_CONFLICT);
        }
        boolean reserved = store.reserveReview(id, review.revision(), review.decision());
        if (!reserved) {
            throw new CustomException(SearchErrorCode.INGREDIENT_REVIEW_CONFLICT);
        }
        signal.changed();
        return ResponseDto.ok(true);
    }

    private JsonNode reviewPairs() {
        return store.request("GET", AliasStore.HEAD + "?_source_includes=reviewPairs", null)
            .path("_source").path("reviewPairs");
    }

    @PostMapping("/withdraw")
    ResponseDto<Boolean> withdraw(@RequestHeader("X-Admin-Token") String supplied, @RequestBody List<String> pair) {
        authorize(supplied);
        requireEnabled();
        if (pair.size() != 2 || pair.stream().anyMatch(s -> s == null || s.isBlank())
            || pair.get(0).equals(pair.get(1))) {
            throw new IllegalArgumentException("Expected two different ingredient names");
        }
        if (store.request("GET", AliasStore.HEAD + "?_source=false", null).isMissingNode()) {
            throw new IllegalStateException("Initialize the ingredient dictionary first");
        }
        store.request("POST", AliasStore.QUEUE + "/_doc?refresh=true", Map.of("withdraw", pair));
        signal.changed();
        return ResponseDto.ok(true);
    }

    private void requireEnabled() {
        if (!enabled) {
            throw new IllegalStateException("Ingredient dictionary is disabled");
        }
    }

    private void authorize(String supplied) {
        if (token.isBlank() || !token.equals(supplied)) {
            throw new CustomException(SearchErrorCode.ADMIN_TOKEN_INVALID);
        }
    }
}
