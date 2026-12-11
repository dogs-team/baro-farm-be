package com.barofarm.ai.ingredient.service;

import com.barofarm.ai.ingredient.repository.IngredientAliasRepository;
import java.util.Collection;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Component;

/** 상품 색인을 마친 뒤 사전 갱신에 필요한 변경 내역을 저장한다. 저장이 끝나야 Kafka 메시지 처리가 완료된다. */
@Component
public class ProductAliasChanges {
    private final IngredientAliasRepository store;

    private final AliasChangeSignal signal;

    ProductAliasChanges(IngredientAliasRepository store, AliasChangeSignal signal) {
        this.signal = signal;
        this.store = store;
    }

    public void delete(UUID id, Runnable deleteProduct) {
        if (store.request("HEAD", IngredientAliasRepository.QUEUE, null).isMissingNode()) {
            deleteProduct.run();
            record(java.util.List.of(id)); // Bootstrap may have started during the delete.
            return;
        }
        var token = Map.of(id.toString(), UUID.randomUUID().toString());
        store.beginDeletions(token);
        deleteProduct.run();
        record(java.util.List.of(id));
        store.clearDeletions(token);
    }

    public void record(Collection<UUID> ids) {
        if (!ids.isEmpty() && !store.request("HEAD", IngredientAliasRepository.QUEUE, null).isMissingNode()) {
            var job = store.request("POST", IngredientAliasRepository.QUEUE + "/_doc?refresh=true",
                Map.of("products", ids));
            if (!job.has("result")) {
                throw new IllegalStateException("Ingredient change could not be queued");
            }
            signal.changed();
        }
    }
}
