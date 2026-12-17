package com.barofarm.ai.ingredient.service;

import com.barofarm.ai.ingredient.repository.IngredientAliasRepository;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Component;

/** 재료 사전을 갱신할 때 새로 저장하거나 삭제한 상품을 찾을 수 있도록 상품 ID를 기록한다. */
@Component
public class ProductAliasChanges {
    private final IngredientAliasRepository store;
    private final AliasChangeSignal signal;

    ProductAliasChanges(IngredientAliasRepository store, AliasChangeSignal signal) {
        this.signal = signal;
        this.store = store;
    }

    /** 사전 갱신 대기열이 있으면 상품을 지우기 전에 ID를 기록한다. 삭제 직후 서버가 멈춰도 변경을 찾기 위해서다. */
    public void delete(UUID id, Runnable deleteProduct) {
        if (!queueExists()) {
            deleteProduct.run();
            // 상품을 지우는 동안 사전 초기화가 시작돼 대기열이 생겼을 수 있다.
            record(List.of(id));
            return;
        }

        var deletionToken = Map.of(id.toString(), UUID.randomUUID().toString());
        store.beginDeletions(deletionToken);
        deleteProduct.run();
        record(List.of(id));
        // 삭제나 갱신 요청이 실패하면 삭제 기록이 남아야 하므로 두 작업이 끝난 뒤에만 지운다.
        store.clearDeletions(deletionToken);
    }

    /** 상품이 변경됐다는 기록을 저장한 뒤에만 사전 갱신 작업을 깨운다. */
    public void record(Collection<UUID> ids) {
        if (ids.isEmpty() || !queueExists()) {
            return;
        }
        var job = store.request("POST", IngredientAliasRepository.QUEUE + "/_doc?refresh=true",
            Map.of("products", ids));
        if (!job.has("result")) {
            throw new IllegalStateException("Ingredient change could not be queued");
        }
        signal.changed();
    }

    private boolean queueExists() {
        return !store.request("HEAD", IngredientAliasRepository.QUEUE, null).isMissingNode();
    }
}
