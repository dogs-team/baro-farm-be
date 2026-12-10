package com.barofarm.ai.common.ingredient.delta;

import java.util.Collection;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Component;

/** A Kafka batch is acknowledged only after its completed index changes are recorded durably. */
@Component
public class ProductAliasChanges {
    private final AliasStore store;

    private final AliasChangeSignal signal;

    ProductAliasChanges(AliasStore store, AliasChangeSignal signal) {
        this.signal = signal;
        this.store = store;
    }

    public void delete(UUID id, Runnable deleteProduct) {
        if (store.request("HEAD", AliasStore.QUEUE, null).isMissingNode()) {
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
        if (!ids.isEmpty() && !store.request("HEAD", AliasStore.QUEUE, null).isMissingNode()) {
            var job = store.request("POST", AliasStore.QUEUE + "/_doc?refresh=true", Map.of("products", ids));
            if (!job.has("result")) {
                throw new IllegalStateException("Ingredient change could not be queued");
            }
            signal.changed();
        }
    }
}
