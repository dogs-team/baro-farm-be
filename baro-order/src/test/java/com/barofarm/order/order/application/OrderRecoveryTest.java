package com.barofarm.order.order.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.barofarm.order.order.domain.Order;
import com.barofarm.order.order.domain.OrderItemRepository;
import com.barofarm.order.order.domain.OrderOutboxEvent;
import com.barofarm.order.order.domain.OrderOutboxEventRepository;
import com.barofarm.order.order.domain.OrderRepository;
import com.barofarm.order.order.domain.OrderStatus;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class OrderRecoveryTest {
    private final OrderRepository orders = mock(OrderRepository.class);
    private final OrderOutboxEventRepository outbox = mock(OrderOutboxEventRepository.class);
    private final OrderService service = new OrderService(
        orders, mock(OrderItemRepository.class), outbox, new ObjectMapper());

    @Test
    void failureRecordsCancellationForPendingOrder() {
        UUID id = UUID.randomUUID();
        Order order = mock(Order.class);
        when(orders.findById(id)).thenReturn(Optional.of(order));
        when(order.getStatus()).thenReturn(OrderStatus.PENDING);
        service.failAndEnqueueInventoryCancelIfPending(id);
        verify(order).markFailed();
        ArgumentCaptor<OrderOutboxEvent> event = org.mockito.ArgumentCaptor.forClass(OrderOutboxEvent.class);
        verify(outbox).save(event.capture());
        assertEquals("inventory-cancel-requested", event.getValue().getTopic());
        assertTrue(event.getValue().getPayload().contains(id.toString()));
    }

    @Test
    void completedTransitionIsNeverCompensated() {
        UUID id = UUID.randomUUID();
        Order order = mock(Order.class);
        when(orders.findById(id)).thenReturn(Optional.of(order));
        when(order.getStatus()).thenReturn(OrderStatus.AWAITING_PAYMENT);
        service.failAndEnqueueInventoryCancelIfPending(id);
        verify(order, never()).markFailed();
        verifyNoInteractions(outbox);
    }

}
