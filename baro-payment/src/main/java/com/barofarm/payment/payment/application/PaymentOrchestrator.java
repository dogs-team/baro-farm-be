package com.barofarm.payment.payment.application;

import com.barofarm.dto.ResponseDto;
import com.barofarm.exception.CustomException;
import com.barofarm.payment.payment.application.dto.request.TossPaymentConfirmCommand;
import com.barofarm.payment.payment.application.dto.response.TossPaymentConfirmInfo;
import com.barofarm.payment.payment.domain.Payment;
import com.barofarm.payment.payment.domain.PaymentRepository;
import com.barofarm.payment.payment.domain.PaymentStatus;
import com.barofarm.payment.payment.exception.PaymentErrorCode;
import com.barofarm.payment.payment.infrastructure.rest.TossPaymentClient;
import com.barofarm.payment.payment.infrastructure.rest.TossPaymentUncertainException;
import com.barofarm.payment.payment.infrastructure.rest.dto.TossPaymentResponse;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

@Component
@lombok.extern.slf4j.Slf4j
@RequiredArgsConstructor
public class PaymentOrchestrator {
    private final PaymentRepository paymentRepository;
    private final PaymentTransactionService transactions;
    private final TossPaymentClient client;

    public ResponseDto<TossPaymentConfirmInfo> confirmPayment(UUID userId, TossPaymentConfirmCommand command) {
        Payment existing = transactions.findPayment(command.paymentKey());
        if (existing != null) {
            return ResponseDto.ok(TossPaymentConfirmInfo.from(existing));
        }
        UUID orderId = UUID.fromString(command.orderId());
        if (paymentRepository.findByOrderId(orderId).isPresent()) {
            throw new CustomException(PaymentErrorCode.TOSS_PAYMENT_CONFLICT);
        }
        transactions.prepareOrderPayment(userId, command.paymentKey(), orderId, command.amount());
        TossPaymentResponse response;
        try {
            response = client.confirmOrder(command);
        } catch (TossPaymentUncertainException e) {
            return reconcile(command.paymentKey());
        } catch (CustomException e) {
            if (e.getErrorCode() == PaymentErrorCode.TOSS_PAYMENT_CONFLICT) {
                return reconcile(command.paymentKey());
            }
            transactions.finishPending(command.paymentKey(), PaymentStatus.FAILED, e.getMessage());
            throw e;
        }
        if (response != null && "DONE".equals(response.status())) {
            try {
                return transactions.confirmOrderPayment(command.paymentKey(), response);
            } catch (RuntimeException e) {
                log.warn("Payment completion deferred. paymentKey={}", command.paymentKey(), e);
            }
        }
        return current(command.paymentKey());
    }

    private ResponseDto<TossPaymentConfirmInfo> reconcile(String key) {
        try {
            TossPaymentResponse found = client.findPayment(key);
            if (found != null && "DONE".equals(found.status())) {
                return transactions.confirmOrderPayment(key, found);
            }
        } catch (RuntimeException e) {
            log.warn("Payment result lookup deferred. paymentKey={}", key, e);
        }
        return current(key);
    }

    private ResponseDto<TossPaymentConfirmInfo> current(String key) {
        return ResponseDto.ok(TossPaymentConfirmInfo.from(transactions.findPayment(key)));
    }
}
