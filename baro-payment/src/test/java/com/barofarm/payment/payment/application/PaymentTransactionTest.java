package com.barofarm.payment.payment.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.barofarm.payment.deposit.application.DepositService;
import com.barofarm.payment.payment.application.dto.request.TossPaymentConfirmCommand;
import com.barofarm.payment.payment.domain.Payment;
import com.barofarm.payment.payment.infrastructure.PaymentJpaRepository;
import com.barofarm.payment.payment.infrastructure.PaymentOutboxEventJpaRepository;
import com.barofarm.payment.payment.infrastructure.PaymentOutboxEventRepositoryAdapter;
import com.barofarm.payment.payment.infrastructure.PaymentRepositoryAdapter;
import com.barofarm.payment.payment.infrastructure.rest.TossPaymentClient;
import com.barofarm.payment.payment.infrastructure.rest.dto.TossPaymentResponse;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@DataJpaTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:payment-minimal;MODE=MySQL;DB_CLOSE_DELAY=-1",
    "spring.datasource.driver-class-name=org.h2.Driver", "spring.jpa.hibernate.ddl-auto=create-drop",
    "spring.datasource.username=sa", "spring.datasource.password=", "spring.cloud.config.enabled=false"
})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ContextConfiguration(classes = PaymentTransactionTest.Config.class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class PaymentTransactionTest {
    @Configuration
    @EntityScan(basePackageClasses = Payment.class)
    @EnableJpaRepositories(basePackageClasses = PaymentJpaRepository.class)
    @Import({PaymentRepositoryAdapter.class, PaymentOutboxEventRepositoryAdapter.class,
        PaymentService.class, PaymentOrchestrator.class, PaymentTransactionService.class,
        RefundOrchestrator.class, RefundTransactionService.class})
    static class Config {
        @Bean
        TossPaymentClient toss() {
            return mock(TossPaymentClient.class);
        }
        @Bean
        DepositService deposits() {
            return mock(DepositService.class);
        }
        @Bean
        ObjectMapper mapper() {
            return new ObjectMapper();
        }
    }

    @Autowired
    private PaymentService service;
    @Autowired
    private PaymentTransactionService local;
    @Autowired
    private TossPaymentClient toss;
    @Autowired
    private PaymentJpaRepository payments;
    @Autowired
    private PaymentOutboxEventJpaRepository outbox;
    @Autowired
    private PlatformTransactionManager transactions;

    @BeforeEach
    void resetClient() {
        reset(toss);
    }

    private TossPaymentResponse approved(UUID orderId) {
        return new TossPaymentResponse("pk-" + orderId, orderId.toString(), 1000L,
            "CARD", "DONE", null, null, List.of());
    }

    @Test
    void approvalCallRunsOutsideDatabaseTransaction() {
        UUID orderId = UUID.randomUUID();
        TossPaymentResponse response = approved(orderId);
        TossPaymentConfirmCommand command = new TossPaymentConfirmCommand(response.paymentKey(),
            orderId.toString(), 1000L);
        when(toss.confirmOrder(command)).thenAnswer(call -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            return response;
        });
        long eventsBefore = outbox.count();
        service.confirmPayment(UUID.randomUUID(), command);
        assertEquals(1000L, payments.findByOrderId(orderId).orElseThrow().getAmount());
        assertEquals(eventsBefore + 1, outbox.count());
    }

    @Test
    void paymentAndCompletionEventRollBackTogether() {
        long paymentsBefore = payments.count();
        long eventsBefore = outbox.count();
        TransactionTemplate tx = new TransactionTemplate(transactions);
        assertThrows(IllegalStateException.class, () -> tx.executeWithoutResult(status -> {
            local.saveOrderPayment(UUID.randomUUID(), approved(UUID.randomUUID()));
            throw new IllegalStateException("local transaction failed");
        }));
        assertEquals(paymentsBefore, payments.count());
        assertEquals(eventsBefore, outbox.count());
    }

    @Test
    void existingPaymentDoesNotCallProviderAgain() {
        UUID userId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        TossPaymentResponse response = approved(orderId);
        local.saveOrderPayment(userId, response);
        service.confirmPayment(userId,
            new TossPaymentConfirmCommand(response.paymentKey(), orderId.toString(), 1000L));
        verify(toss, never()).confirmOrder(any());
    }

    @Test
    void depositChargeApprovalAlsoRunsOutsideTransaction() {
        UUID orderId = UUID.randomUUID();
        TossPaymentResponse response = approved(orderId);
        TossPaymentConfirmCommand command = new TossPaymentConfirmCommand(response.paymentKey(),
            orderId.toString(), 1000L);
        when(toss.confirm(command)).thenAnswer(call -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            return response;
        });
        long eventsBefore = outbox.count();
        service.confirmDeposit(UUID.randomUUID(), command);
        assertEquals(eventsBefore, outbox.count());
        assertEquals(1000L, payments.findByOrderId(orderId).orElseThrow().getAmount());
    }

    @Autowired
    private RefundOrchestrator refunds;
    @Autowired
    private RefundTransactionService refundTransactions;

    @Test
    void refundCallRunsOutsideTransactionAndDuplicateDoesNotEmitAgain() {
        UUID orderId = UUID.randomUUID();
        TossPaymentResponse response = approved(orderId);
        local.saveOrderPayment(UUID.randomUUID(), response);
        when(toss.refund(any())).thenAnswer(call -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            return new TossPaymentResponse(response.paymentKey(), orderId.toString(), 1000L,
                "CARD", "CANCELED", null, null, List.of());
        });
        long before = outbox.count();
        refunds.refund(orderId, true);
        refunds.refund(orderId, true);
        assertEquals(com.barofarm.payment.payment.domain.PaymentStatus.REFUNDED,
            payments.findByOrderId(orderId).orElseThrow().getStatus());
        assertEquals(before + 1, outbox.count());
        verify(toss, org.mockito.Mockito.times(1)).refund(any());
    }

    @Test
    void refundCompletionAndOutboxRollBackTogether() {
        UUID orderId = UUID.randomUUID();
        local.saveOrderPayment(UUID.randomUUID(), approved(orderId));
        refundTransactions.prepare(orderId, true);
        long before = outbox.count();
        TransactionTemplate tx = new TransactionTemplate(transactions);
        assertThrows(IllegalStateException.class, () -> tx.executeWithoutResult(status -> {
            refundTransactions.finish(orderId, null);
            throw new IllegalStateException("rollback completion");
        }));
        assertEquals("PENDING", payments.findByOrderId(orderId).orElseThrow().getRefundState());
        assertEquals(before, outbox.count());
        refundTransactions.finish(orderId, null);
        assertEquals(before + 1, outbox.count());
    }

    @Test
    void definitiveRejectionCommitsFailureEventAndStopsRedelivery() {
        UUID orderId = UUID.randomUUID();
        TossPaymentResponse response = approved(orderId);
        local.saveOrderPayment(UUID.randomUUID(), response);
        when(toss.refund(any())).thenThrow(new com.barofarm.exception.CustomException(
            com.barofarm.payment.payment.exception.PaymentErrorCode.TOSS_PAYMENT_INVALID_REQUEST));
        when(toss.findPayment(response.paymentKey())).thenReturn(response);
        long before = outbox.count();
        refunds.refund(orderId, true);
        refunds.refund(orderId, true);
        assertEquals("FAILED", payments.findByOrderId(orderId).orElseThrow().getRefundState());
        assertEquals(before + 1, outbox.count());
        verify(toss, org.mockito.Mockito.times(1)).refund(any());
    }
}
