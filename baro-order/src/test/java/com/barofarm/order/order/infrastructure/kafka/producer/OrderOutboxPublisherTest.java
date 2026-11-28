package com.barofarm.order.order.infrastructure.kafka.producer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.barofarm.order.order.domain.OrderOutboxEvent;
import com.barofarm.order.order.domain.OrderOutboxStatus;
import com.barofarm.order.order.infrastructure.OrderOutboxEventJpaRepository;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

class OrderOutboxPublisherTest {
    @SuppressWarnings("unchecked")
    @Test
    void successfulCallbackCompletesAndFailureIsRetried() {
        OrderOutboxEventJpaRepository repository = mock(OrderOutboxEventJpaRepository.class);
        KafkaTemplate<String, String> kafka = mock(KafkaTemplate.class);
        TransactionTemplate tx = mock(TransactionTemplate.class);
        when(tx.execute(any())).thenAnswer(call ->
            ((TransactionCallback<?>) call.getArgument(0)).doInTransaction(null));
        doAnswer(call -> {
            ((java.util.function.Consumer<org.springframework.transaction.TransactionStatus>)
                call.getArgument(0)).accept(null);
            return null;
        }).when(tx).executeWithoutResult(any());
        OrderOutboxEvent event =
            OrderOutboxEvent.pending("ORDER", "order", "inventory-cancel-requested", "order", "{}");
        when(repository.findTop100ByStatusOrderByCreatedAtAsc(OrderOutboxStatus.PENDING))
            .thenReturn(List.of(event));
        when(repository.findByIdForUpdate(event.getId())).thenReturn(Optional.of(event));
        CompletableFuture<SendResult<String, String>> first = new CompletableFuture<SendResult<String, String>>();
        CompletableFuture<SendResult<String, String>> second = new CompletableFuture<SendResult<String, String>>();
        when(kafka.send(anyString(), anyString(), anyString())).thenReturn(first, second);
        OrderOutboxPublisher publisher = new OrderOutboxPublisher(repository, kafka, tx);
        publisher.publishOrderEvents();
        assertEquals(OrderOutboxStatus.PROCESSING, event.getStatus());
        first.complete(null);
        assertEquals(OrderOutboxStatus.SENT, event.getStatus());
        event.markPending();
        publisher.publishOrderEvents();
        second.completeExceptionally(new IllegalStateException("broker unavailable"));
        assertEquals(OrderOutboxStatus.PENDING, event.getStatus());
        assertEquals(1, event.getFailureCount());
    }
}
