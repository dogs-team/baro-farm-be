package com.barofarm.ai.ingredient.service;

import com.barofarm.ai.ingredient.dto.Review;
import com.barofarm.ai.ingredient.repository.IngredientAliasRepository;
import com.barofarm.ai.search.exception.SearchErrorCode;
import com.barofarm.exception.CustomException;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/** 식재료 사전 갱신을 요청하고 관리자의 별칭 검토 결정을 처리 대기열에 저장한다. */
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

    /** 사전과 대기열의 저장 공간을 준비한다. 실제 사전 갱신은 별도 작업에서 진행한다. */
    public void initialize() {
        requireEnabled();
        store.enableCapture();
        signal.changed();
    }

    /** 상품을 저장한 곳과 다른 Elasticsearch 클러스터에서 사전 갱신을 재개하지 않도록 한다. */
    public void resume(String productClusterId) {
        requireEnabled();
        String dictionaryClusterId = store.request("GET", "/", null).required("cluster_uuid").asText();
        if (!dictionaryClusterId.equals(productClusterId)) {
            throw new IllegalArgumentException("Product writer uses another catalog");
        }
        signal.changed();
    }

    /** 아직 검토하지 않은 두 재료명과 이미 검토한 건의 처리 상태를 함께 조회한다. */
    public JsonNode reviews() {
        requireEnabled();
        var pairs = reviewPairs();
        return pairs.isObject() ? pairs : store.json().createObjectNode();
    }

    /** 두 재료명을 같은 뜻으로 등록할지에 대한 결정을 접수한다. 사전에는 다음 갱신 때 반영한다. */
    public void review(String id, Review review) {
        requireEnabled();
        String decision = review.decision();
        if (!"APPROVE".equals(decision) && !"REJECT".equals(decision)) {
            throw new IllegalArgumentException("Expected APPROVE or REJECT");
        }

        requirePendingReview(id, review.revision());

        // 두 관리자가 동시에 제출해도 같은 검토 건과 버전으로는 대기열에 한 건만 저장할 수 있다.
        if (!store.reserveReview(id, review.revision(), decision)) {
            throw new CustomException(SearchErrorCode.INGREDIENT_REVIEW_CONFLICT);
        }
        signal.changed();
    }

    /** 검토 화면을 연 뒤 상품이나 레시피의 근거가 바뀌었다면 새 내용을 보고 다시 결정해야 한다. */
    private void requirePendingReview(String id, String reviewedRevision) {
        var current = reviewPairs().path(id);
        boolean awaitingDecision = "PENDING".equals(current.path("status").asText());
        boolean sameRevision = current.path("revision").asText().equals(reviewedRevision);
        if (!awaitingDecision || !sameRevision) {
            throw new CustomException(SearchErrorCode.INGREDIENT_REVIEW_CONFLICT);
        }
    }

    /** 두 이름을 더 이상 같은 재료로 취급하지 않도록 요청한다. 다음 사전 갱신 때 반영한다. */
    public void withdraw(List<String> pair) {
        requireEnabled();
        var names = pair.stream().map(name -> name == null ? "" : name.strip()).toList();
        if (names.size() != 2 || names.contains("") || names.getFirst().equals(names.getLast())) {
            throw new IllegalArgumentException("Expected two different ingredient names");
        }
        if (store.request("GET", IngredientAliasRepository.HEAD + "?_source=false", null).isMissingNode()) {
            throw new IllegalStateException("Initialize the ingredient dictionary first");
        }
        // 응답을 잃었을 때도 이미 저장됐을 수 있으므로 자동으로 다시 보내지 않는다.
        try {
            var saved = store.request("POST", IngredientAliasRepository.QUEUE + "/_doc?refresh=true",
                Map.of("withdraw", names));
            if (!"created".equals(saved.path("result").asText())) {
                throw new CustomException(SearchErrorCode.INGREDIENT_WITHDRAWAL_UNCONFIRMED);
            }
        } catch (UncheckedIOException ex) {
            throw new CustomException(SearchErrorCode.INGREDIENT_WITHDRAWAL_UNCONFIRMED);
        }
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
