package com.barofarm.payment.payment.application;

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

class PendingPaymentRecoverySchedulerTest {
    private final PaymentTransactionService transactions = mock(PaymentTransactionService.class);
    private final TossPaymentClient client = mock(TossPaymentClient.class);
    private final PendingPaymentRecoveryScheduler scheduler = new PendingPaymentRecoveryScheduler(transactions, client);
    private final UUID orderId = UUID.randomUUID();

    private TossPaymentResponse response(String status) {
        return new TossPaymentResponse("pk", orderId.toString(), 1000L, "CARD", status, null, null, List.of());
    }

    @Test
    void approvedPaymentIsCanceledAndRecorded() {
        when(transactions.findStalePending()).thenReturn(List.of(Payment.pending(UUID.randomUUID(), "pk", orderId, 1000L)));
        when(client.findPayment("pk")).thenReturn(response("DONE"));
        when(client.refund(any())).thenReturn(response("CANCELED"));
        scheduler.recoverPendingPayments();
        verify(transactions).finishPending("pk", PaymentStatus.REFUNDED, null);
    }

    @Test
    void canceledProviderPaymentFinishesWithoutCancelingAgain() {
        when(transactions.findStalePending()).thenReturn(List.of(Payment.pending(UUID.randomUUID(), "pk", orderId, 1000L)));
        when(client.findPayment("pk")).thenReturn(response("CANCELED"));
        scheduler.recoverPendingPayments();
        verify(client, never()).refund(any());
        verify(transactions).finishPending("pk", PaymentStatus.REFUNDED, null);
    }

    @Test
    void failedCancellationRemainsPendingForNextRun() {
        when(transactions.findStalePending()).thenReturn(List.of(Payment.pending(UUID.randomUUID(), "pk", orderId, 1000L)));
        when(client.findPayment("pk")).thenReturn(response("DONE"));
        when(client.refund(any())).thenThrow(new org.springframework.web.client.ResourceAccessException("timeout"));
        scheduler.recoverPendingPayments();
        verify(transactions, never()).finishPending(any(), any(), any());
    }
}
