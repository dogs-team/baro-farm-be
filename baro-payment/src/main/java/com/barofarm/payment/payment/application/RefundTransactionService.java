package com.barofarm.payment.payment.application;

import com.barofarm.payment.deposit.application.DepositService;
import com.barofarm.payment.deposit.application.dto.request.DepositRefundCommand;
import com.barofarm.payment.payment.domain.Payment;
import com.barofarm.payment.payment.domain.PaymentOutboxEvent;
import com.barofarm.payment.payment.domain.PaymentOutboxEventRepository;
import com.barofarm.payment.payment.domain.PaymentStatus;
import com.barofarm.payment.payment.infrastructure.PaymentJpaRepository;
import com.barofarm.payment.payment.infrastructure.kafka.producer.dto.PaymentCancelFailedEvent;
import com.barofarm.payment.payment.infrastructure.kafka.producer.dto.PaymentCanceledEvent;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class RefundTransactionService {
    @org.springframework.beans.factory.annotation.Value("${payment.refund.recovery.age-seconds:300}")
    private long recoveryAgeSeconds = 300;
    private final PaymentJpaRepository payments;
    private final PaymentOutboxEventRepository outbox;
    private final DepositService deposits;
    private final ObjectMapper mapper;

    @Transactional
    public Payment prepare(UUID orderId, boolean orderCancel) {
        Payment p = payments.lockOrder(orderId).orElse(null);
        if (p == null) {
            if (orderCancel) {
                return null;
            }
            throw new IllegalStateException("Payment not found: " + orderId);
        }
        if (!"NONE".equals(p.getRefundState()) || p.getStatus() != PaymentStatus.CONFIRMED) {
            return p;
        }
        p.requestRefund(orderCancel);
        if ("PENDING".equals(p.getRefundState())) {
            p.scheduleRefundRecovery(LocalDateTime.now().plusSeconds(recoveryAgeSeconds));
        }
        if ("PENDING".equals(p.getRefundState()) && "DEPOSIT".equals(p.getMethod())) {
            deposits.refundDeposit(p.getUserId(), new DepositRefundCommand(orderId, p.getAmount()));
            p.completeRefund();
            recordEvent(p);
        }
        return p;
    }

    @Transactional
    public void finish(UUID orderId, String failure) {
        Payment p = payments.lockOrder(orderId).orElseThrow();
        if (!"PENDING".equals(p.getRefundState())) {
            return;
        }
        if (failure == null) {
            p.completeRefund();
        } else if (!p.isRefundUncertain()) {
            p.failRefund(failure);
        }
        recordEvent(p);
    }

    @Transactional
    public void defer(UUID orderId, boolean uncertain) {
        Payment p = payments.lockOrder(orderId).orElseThrow();
        if ("PENDING".equals(p.getRefundState())) {
            p.deferRefund(uncertain);
        }
    }

    @Transactional(readOnly = true)
    public List<Payment> pending() {
        return payments.findTop100ByRefundStateAndRefundRecoveryAtBeforeOrderByRefundRecoveryAtAsc(
            "PENDING", LocalDateTime.now());
    }

    private void recordEvent(Payment p) {
        if (!p.isOrderCancelRequested()) {
            return;
        }
        String topic;
        Object event;
        if ("SUCCEEDED".equals(p.getRefundState())) {
            topic = "payment-canceled";
            event = new PaymentCanceledEvent(p.getOrderId(), p.getAmount());
        } else if ("FAILED".equals(p.getRefundState())) {
            topic = "payment-cancel-failed";
            event = new PaymentCancelFailedEvent(p.getOrderId(), p.getAmount(), p.getFailReason());
        } else {
            return;
        }
        try {
            outbox.save(PaymentOutboxEvent.pending("PAYMENT", p.getId().toString(), topic,
                p.getOrderId().toString(), mapper.writeValueAsString(event)));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("Refund event serialization failed", e);
        }
    }
}
