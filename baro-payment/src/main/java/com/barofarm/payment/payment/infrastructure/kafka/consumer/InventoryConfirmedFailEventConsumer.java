package com.barofarm.payment.payment.infrastructure.kafka.consumer;


import com.barofarm.payment.payment.application.RefundOrchestrator;
import com.barofarm.payment.payment.infrastructure.kafka.consumer.dto.InventoryConfirmedFailEvent;
import lombok.RequiredArgsConstructor;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.annotation.RetryableTopic;
import org.springframework.retry.annotation.Backoff;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class InventoryConfirmedFailEventConsumer {

    private final RefundOrchestrator refunds;

    @KafkaListener(
        topics = "inventory-confirmed-fail",
        groupId = "payment-service.inventory-confirmed-fail",
        properties = {
            "spring.json.value.default.type="
                + "com.barofarm.payment.payment.infrastructure.kafka.consumer.dto.InventoryConfirmedFailEvent"
        }
    )
    @RetryableTopic(
        attempts = "3",
        backoff = @Backoff(delay = 1000, multiplier = 2)
    )
    public void handle(InventoryConfirmedFailEvent event) {
        refunds.refund(event.orderId(), false);
    }
}
