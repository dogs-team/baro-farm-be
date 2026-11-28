package com.barofarm.shopping.inventory.infrastructure.kafka.consumer;

import com.barofarm.shopping.inventory.application.InventoryFacadeService;
import com.barofarm.shopping.inventory.application.dto.request.InventoryCancelCommand;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.annotation.DltHandler;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.annotation.RetryableTopic;
import org.springframework.retry.annotation.Backoff;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
@Slf4j
public class InventoryCancelRequestedConsumer {
    private final InventoryFacadeService inventoryFacadeService;

    public record CancelRequest(UUID eventId, UUID orderId, String reason) { }

    @KafkaListener(topics = "inventory-cancel-requested", groupId = "inventory-service.creation-cancel",
        properties = {
            "auto.offset.reset=earliest",
            "spring.json.value.default.type="
                + "com.barofarm.shopping.inventory.infrastructure.kafka.consumer."
                + "InventoryCancelRequestedConsumer$CancelRequest"
        })
    @RetryableTopic(attempts = "3", backoff = @Backoff(delay = 1000, multiplier = 2))
    public void handle(CancelRequest event) {
        inventoryFacadeService.cancelInventory(InventoryCancelCommand.of(event.orderId()));
    }

    @DltHandler
    public void failed(CancelRequest event) {
        log.error("Inventory cancellation requires replay. eventId={}, orderId={}", event.eventId(), event.orderId());
    }
}
