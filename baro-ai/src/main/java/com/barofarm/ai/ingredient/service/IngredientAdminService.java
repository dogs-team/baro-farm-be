package com.barofarm.ai.ingredient.service;

import com.barofarm.ai.ingredient.dto.Review;
import com.barofarm.ai.ingredient.repository.IngredientAliasRepository;
import com.barofarm.ai.search.exception.SearchErrorCode;
import com.barofarm.exception.CustomException;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/** 식재료 사전 갱신을 요청하고 관리자의 별칭 검토 결정을 저장한다. */
@Service
public class IngredientAdminService {
    private final IngredientAliasRepository store;
    private final AliasChangeSignal signal;
    private final boolean enabled;

    public IngredientAdminService(IngredientAliasRepository store, AliasChangeSignal signal,
                                  @Value("${baro.recipe.ingredient-alias.enabled:false}") boolean enabled) {
        this.store = store;
        this.signal = signal;
        this.enabled = enabled;
    }

    public void initialize() {
        requireEnabled();
        store.enableCapture();
        signal.changed();
    }

    public void resume(String cluster) {
        requireEnabled();
        if (!store.request("GET", "/", null).required("cluster_uuid").asText().equals(cluster)) {
            throw new IllegalArgumentException("Product writer uses another catalog");
        }
        signal.changed();
    }

    public JsonNode reviews() {
        requireEnabled();
        var pairs = reviewPairs();
        return pairs.isObject() ? pairs : store.json().createObjectNode();
    }

    public void review(String id, Review review) {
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
    }

    public void withdraw(List<String> pair) {
        requireEnabled();
        if (pair.size() != 2 || pair.stream().anyMatch(s -> s == null || s.isBlank())
            || pair.get(0).equals(pair.get(1))) {
            throw new IllegalArgumentException("Expected two different ingredient names");
        }
        if (store.request("GET", IngredientAliasRepository.HEAD + "?_source=false", null).isMissingNode()) {
            throw new IllegalStateException("Initialize the ingredient dictionary first");
        }
        store.request("POST", IngredientAliasRepository.QUEUE + "/_doc?refresh=true", Map.of("withdraw", pair));
        signal.changed();
    }

    private JsonNode reviewPairs() {
        return store.request("GET", IngredientAliasRepository.HEAD + "?_source_includes=reviewPairs", null)
            .path("_source").path("reviewPairs");
    }

    private void requireEnabled() {
        if (!enabled) {
            throw new IllegalStateException("Ingredient dictionary is disabled");
        }
    }
}
