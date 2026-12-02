package com.barofarm.product.inventory.domain;

public interface InventoryOutboxEventRepository {

    InventoryOutboxEvent save(InventoryOutboxEvent event);
}
