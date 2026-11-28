package com.barofarm.payment.payment.application;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.barofarm.exception.CustomException;
import com.barofarm.payment.payment.application.dto.request.TossPaymentConfirmCommand;
import com.barofarm.payment.payment.domain.Payment;
import com.barofarm.payment.payment.domain.PaymentRepository;
import com.barofarm.payment.payment.domain.PaymentStatus;
import com.barofarm.payment.payment.exception.PaymentErrorCode;
import com.barofarm.payment.payment.infrastructure.rest.TossPaymentClient;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.ResourceAccessException;

class PaymentOrchestratorTest {
    private final PaymentRepository repository = mock(PaymentRepository.class);
    private final PaymentTransactionService transactions = mock(PaymentTransactionService.class);
    private final TossPaymentClient client = mock(TossPaymentClient.class);
    private final PaymentOrchestrator orchestrator = new PaymentOrchestrator(repository, transactions, client);
    private final UUID orderId = UUID.randomUUID();
    private final UUID userId = UUID.randomUUID();
    private final TossPaymentConfirmCommand command = new TossPaymentConfirmCommand("pk", orderId.toString(), 1000L);

    @Test
    void exhaustedTimeoutsLeavePaymentPending() {
        Payment pending = Payment.pending(userId, "pk", orderId, 1000L);
        when(transactions.findPayment("pk")).thenReturn(null, pending);
        when(repository.findByOrderId(orderId)).thenReturn(Optional.empty());
        when(client.confirmOrder(command)).thenThrow(new com.barofarm.payment.payment.infrastructure.rest.TossRetryableException(
            new ResourceAccessException("timeout")));
        orchestrator.confirmPayment(userId, command);
        verify(client).confirmOrder(command);
        verify(transactions, never()).finishPending(any(), any(), any());
    }

    @Test
    void definiteRejectionFailsWithoutRetry() {
        when(repository.findByOrderId(orderId)).thenReturn(Optional.empty());
        when(client.confirmOrder(command)).thenThrow(new CustomException(PaymentErrorCode.TOSS_PAYMENT_INVALID_REQUEST));
        assertThrows(CustomException.class, () -> orchestrator.confirmPayment(userId, command));
        verify(client).confirmOrder(command);
        verify(transactions).finishPending("pk", PaymentStatus.FAILED,
            PaymentErrorCode.TOSS_PAYMENT_INVALID_REQUEST.getMessage());
    }

    @Test
    void existingPendingDoesNotCallProvider() {
        when(transactions.findPayment("pk")).thenReturn(Payment.pending(userId, "pk", orderId, 1000L));
        orchestrator.confirmPayment(userId, command);
        verifyNoInteractions(client);
    }
}
