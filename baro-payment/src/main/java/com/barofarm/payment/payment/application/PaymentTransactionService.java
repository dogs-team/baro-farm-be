package com.barofarm.payment.payment.application;

import com.barofarm.dto.ResponseDto;
import com.barofarm.exception.CustomException;
import com.barofarm.payment.deposit.application.DepositService;
import com.barofarm.payment.payment.application.dto.response.TossPaymentConfirmInfo;
import com.barofarm.payment.payment.domain.Payment;
import com.barofarm.payment.payment.domain.PaymentOutboxEvent;
import com.barofarm.payment.payment.domain.PaymentOutboxEventRepository;
import com.barofarm.payment.payment.domain.PaymentRepository;
import com.barofarm.payment.payment.domain.PaymentStatus;
import com.barofarm.payment.payment.domain.Purpose;
import com.barofarm.payment.payment.exception.PaymentErrorCode;
import com.barofarm.payment.payment.infrastructure.kafka.producer.dto.PaymentConfirmedEvent;
import com.barofarm.payment.payment.infrastructure.rest.dto.TossPaymentResponse;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class PaymentTransactionService {
    @org.springframework.beans.factory.annotation.Value("${payment.recovery.age-seconds:300}")
    private long recoveryAgeSeconds = 300;
    private final PaymentRepository paymentRepository;
    private final PaymentOutboxEventRepository outboxRepository;
    private final DepositService depositService;
    private final ObjectMapper objectMapper;

    @Transactional
    public Payment prepareOrderPayment(UUID userId, String paymentKey, UUID orderId, Long amount) {
        return paymentRepository.save(Payment.pending(userId, paymentKey, orderId, amount));
    }

    @Transactional(readOnly = true)
    public Payment findPayment(String paymentKey) {
        return paymentRepository.findByPaymentKey(paymentKey).orElse(null);
    }

    @Transactional(readOnly = true)
    public List<Payment> findStalePending() {
        return paymentRepository.findPendingCreatedBefore(LocalDateTime.now().minusSeconds(recoveryAgeSeconds));
    }

    @Transactional
    public void finishPending(String key, PaymentStatus status, String reason) {
        Payment payment = paymentRepository.findByPaymentKeyForUpdate(key).orElseThrow();
        if (payment.getStatus() != PaymentStatus.PENDING) {
            return;
        }
        if (status == PaymentStatus.REFUNDED) {
            payment.refund();
        } else {
            payment.fail(reason);
        }
    }

    @Transactional
    public ResponseDto<TossPaymentConfirmInfo> confirmOrderPayment(String paymentKey, TossPaymentResponse response) {
        Payment payment = paymentRepository.findByPaymentKeyForUpdate(paymentKey).orElseThrow();
        if (payment.getStatus() != PaymentStatus.PENDING) {
            return ResponseDto.ok(TossPaymentConfirmInfo.from(payment));
        }
        payment.confirm(response);
        try {
            String payload = objectMapper.writeValueAsString(
                new PaymentConfirmedEvent(payment.getOrderId(), payment.getAmount()));
            outboxRepository.save(PaymentOutboxEvent.pending("PAYMENT", payment.getId().toString(),
                "payment-confirmed", payment.getOrderId().toString(), payload));
        } catch (JsonProcessingException e) {
            throw new CustomException(PaymentErrorCode.OUTBOX_SERIALIZATION_FAILED);
        }
        return ResponseDto.ok(TossPaymentConfirmInfo.from(payment));
    }

    @Transactional
    public ResponseDto<TossPaymentConfirmInfo> saveOrderPayment(UUID userId, TossPaymentResponse response) {
        Payment saved = paymentRepository.save(Payment.of(userId, response, Purpose.ORDER_PAYMENT));
        try {
            String payload = objectMapper.writeValueAsString(new PaymentConfirmedEvent(
                saved.getOrderId(), saved.getAmount()));
            outboxRepository.save(PaymentOutboxEvent.pending("PAYMENT", saved.getId().toString(),
                "payment-confirmed", saved.getOrderId().toString(), payload));
        } catch (JsonProcessingException e) {
            throw new CustomException(PaymentErrorCode.OUTBOX_SERIALIZATION_FAILED);
        }
        return ResponseDto.ok(TossPaymentConfirmInfo.from(saved));
    }

    @Transactional
    public ResponseDto<TossPaymentConfirmInfo> saveDepositCharge(UUID userId, TossPaymentResponse response) {
        Payment saved = paymentRepository.save(Payment.of(userId, response, Purpose.DEPOSIT_CHARGE));
        depositService.markDepositCharge(userId, UUID.fromString(response.orderId()));
        return ResponseDto.ok(TossPaymentConfirmInfo.from(saved));
    }
}
