package com.barofarm.order.order.infrastructure.kafka.producer;

import com.barofarm.order.order.domain.OrderOutboxEvent;
import com.barofarm.order.order.domain.OrderOutboxStatus;
import com.barofarm.order.order.infrastructure.OrderOutboxEventJpaRepository;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

@Component
@RequiredArgsConstructor
@Slf4j
public class OrderOutboxPublisher {
    private final OrderOutboxEventJpaRepository outboxRepository;
    @Qualifier("stringKafkaTemplate")
    private final KafkaTemplate<String, String> kafkaTemplate;
    private final TransactionTemplate transactionTemplate;

    @Scheduled(fixedDelay = 2000L)
    public void publishOrderEvents() {
        List<OrderOutboxEvent> events =
            outboxRepository.findTop100ByStatusOrderByCreatedAtAsc(OrderOutboxStatus.PENDING);
        for (OrderOutboxEvent candidate : events) {
            try {
                OrderOutboxEvent claimed = transactionTemplate.execute(status -> {
                    OrderOutboxEvent event = outboxRepository.findByIdForUpdate(candidate.getId()).orElse(null);
                    if (event == null || event.getStatus() != OrderOutboxStatus.PENDING) {
                        return null;
                    }
                    event.markProcessing();
                    return event;
                });
                if (claimed == null) {
                    continue;
                }
                kafkaTemplate.send(claimed.getTopic(), claimed.getCorrelationId(), claimed.getPayload())
                    .whenComplete((result, failure) -> finish(claimed.getId(), failure));
            } catch (RuntimeException e) {
                finish(candidate.getId(), e);
            }
        }
    }

    private void finish(UUID id, Throwable failure) {
        try {
            transactionTemplate.executeWithoutResult(status -> {
                OrderOutboxEvent event = outboxRepository.findByIdForUpdate(id).orElse(null);
                if (event == null || event.getStatus() != OrderOutboxStatus.PROCESSING) {
                    return;
                }
                if (failure == null) {
                    event.markSent();
                } else {
                    event.recordFailure(failure.toString());
                    log.error("Order outbox publish failed. id={}", id, failure);
                }
            });
        } catch (RuntimeException e) {
            log.error("Order outbox result persistence failed; lease recovery will retry. id={}", id, e);
        }
    }

    @Scheduled(fixedDelay = 10000L)
    public void recoverStuckProcessingEvents() {
        LocalDateTime cutoff = LocalDateTime.now().minusSeconds(30);
        List<OrderOutboxEvent> stuck = outboxRepository.findTop100ByStatusAndUpdatedAtBeforeOrderByUpdatedAtAsc(
            OrderOutboxStatus.PROCESSING, cutoff);
        for (OrderOutboxEvent candidate : stuck) {
            recover(candidate.getId(), cutoff);
        }
        List<OrderOutboxEvent> failed =
            outboxRepository.findTop100ByStatusOrderByCreatedAtAsc(OrderOutboxStatus.FAILED);
        for (OrderOutboxEvent candidate : failed) {
            recover(candidate.getId(), cutoff);
        }
    }

    private void recover(UUID id, LocalDateTime cutoff) {
        try {
            transactionTemplate.executeWithoutResult(status -> {
                OrderOutboxEvent event = outboxRepository.findByIdForUpdate(id).orElse(null);
                if (event != null && (event.getStatus() == OrderOutboxStatus.FAILED
                    || (event.getStatus() == OrderOutboxStatus.PROCESSING
                        && event.getUpdatedAt().isBefore(cutoff)))) {
                    event.markPending();
                    log.warn("Recovered order outbox. id={}", id);
                }
            });
        } catch (RuntimeException e) {
            log.error("Order outbox recovery failed. id={}", id, e);
        }
    }
}
