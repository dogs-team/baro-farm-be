package com.barofarm.payment.payment.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.barofarm.payment.payment.domain.Payment;
import com.barofarm.payment.payment.domain.PaymentStatus;
import com.barofarm.payment.payment.infrastructure.rest.TossPaymentClient;
import com.barofarm.payment.payment.infrastructure.rest.dto.TossPaymentResponse;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class RefundOrchestratorTest {
    private final RefundTransactionService transactions = mock(RefundTransactionService.class);
    private final TossPaymentClient client = mock(TossPaymentClient.class);
    private final RefundOrchestrator service = new RefundOrchestrator(transactions, client);

    private Payment payment() {
        UUID order = UUID.randomUUID();
        Payment p = Payment.of(UUID.randomUUID(), new TossPaymentResponse("key", order.toString(),
            1000L, "CARD", "DONE", null, null, List.of()),
            com.barofarm.payment.payment.domain.Purpose.ORDER_PAYMENT);
        p.requestRefund(true);
        when(transactions.prepare(order, true)).thenReturn(p);
        return p;
    }

    @Test
    void successCompletesRefund() {
        Payment p = payment();
        when(client.refund(any())).thenReturn(new TossPaymentResponse("key", p.getOrderId().toString(),
            1000L, "CARD", "CANCELED", null, null, List.of()));
        service.refund(p.getOrderId(), true);
        verify(transactions).finish(p.getOrderId(), null);
    }

    @Test
    void timeoutRetainsPendingResult() {
        Payment p = payment();
        when(client.refund(any())).thenThrow(new org.springframework.web.client.ResourceAccessException("timeout"));
        service.refund(p.getOrderId(), true);
        verify(transactions).defer(p.getOrderId(), true);
        verify(transactions, never()).finish(any(), any());
    }

    @Test
    void recoveryFindsAlreadyCanceledPaymentWithoutRefundingAgain() {
        Payment p = payment();
        when(transactions.pending()).thenReturn(List.of(p));
        when(client.findPayment("key")).thenReturn(new TossPaymentResponse("key", p.getOrderId().toString(),
            1000L, "CARD", "CANCELED", null, null, List.of()));
        service.recover();
        verify(client, never()).refund(any());
        verify(transactions).finish(p.getOrderId(), null);
    }

    @Test
    void refundFailureDoesNotEraseSuccessfulPayment() {
        Payment p = payment();
        p.failRefund("rejected");
        assertEquals(PaymentStatus.CONFIRMED, p.getStatus());
        assertEquals("FAILED", p.getRefundState());
        p.requestRefund(false);
        assertEquals("FAILED", p.getRefundState());
    }
}
