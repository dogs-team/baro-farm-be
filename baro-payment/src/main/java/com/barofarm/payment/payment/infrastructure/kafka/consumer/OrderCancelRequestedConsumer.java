package com.barofarm.payment.payment.infrastructure.kafka.consumer;

import com.barofarm.payment.payment.application.RefundOrchestrator;
import com.barofarm.payment.payment.infrastructure.kafka.consumer.dto.OrderCancelRequestedEvent;
import lombok.RequiredArgsConstructor;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.annotation.RetryableTopic;
import org.springframework.retry.annotation.Backoff;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class OrderCancelRequestedConsumer {

    private final RefundOrchestrator refunds;

    @KafkaListener(
        topics = "order-cancel-requested",
        groupId = "payment-service.order-cancel-requested",
        properties = {
            "spring.json.value.default.type="
                + "com.barofarm.payment.payment.infrastructure.kafka.consumer.dto.OrderCancelRequestedEvent"
        }
    )
    @RetryableTopic(
        attempts = "3",
        backoff = @Backoff(delay = 1000, multiplier = 2)
    )
    public void handle(OrderCancelRequestedEvent event) {
        refunds.refund(event.orderId(), true);
    }
}
