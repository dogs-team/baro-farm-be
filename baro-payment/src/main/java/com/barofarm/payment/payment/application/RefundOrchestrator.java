package com.barofarm.payment.payment.application;

import com.barofarm.exception.CustomException;
import com.barofarm.payment.payment.application.dto.request.TossPaymentRefundCommand;
import com.barofarm.payment.payment.domain.Payment;
import com.barofarm.payment.payment.exception.PaymentErrorCode;
import com.barofarm.payment.payment.infrastructure.rest.TossPaymentClient;
import com.barofarm.payment.payment.infrastructure.rest.dto.TossPaymentResponse;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@Slf4j
@RequiredArgsConstructor
public class RefundOrchestrator {
    private final RefundTransactionService transactions;
    private final TossPaymentClient client;

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void refund(UUID orderId, boolean orderCancel) {
        Payment payment = transactions.prepare(orderId, orderCancel);
        if (payment == null || !"PENDING".equals(payment.getRefundState())) {
            return;
        }
        process(payment, payment.isRefundUncertain());
    }

    @Scheduled(fixedDelayString = "${payment.refund.recovery.interval-ms:10000}")
    public void recover() {
        for (Payment payment : transactions.pending()) {
            try {
                payment = transactions.prepare(payment.getOrderId(), payment.isOrderCancelRequested());
                if (payment != null && "PENDING".equals(payment.getRefundState())) {
                    process(payment, true);
                }
            } catch (RuntimeException e) {
                transactions.defer(payment.getOrderId(), payment.isRefundUncertain());
                log.warn("Refund recovery deferred. orderId={}", payment.getOrderId(), e);
            }
        }
    }

    private void process(Payment payment, boolean queryFirst) {
        try {
            if (queryFirst) {
                TossPaymentResponse current = findPayment(payment);
                if (completeIfCanceled(payment, current)) {
                    return;
                }
                if (!"DONE".equals(current.status())) {
                    transactions.defer(payment.getOrderId(), true);
                    return;
                }
            }
            requestRefund(payment, !queryFirst);
        } catch (RuntimeException exception) {
            transactions.defer(payment.getOrderId(), true);
            log.warn("Refund result deferred. orderId={}", payment.getOrderId(), exception);
        }
    }

    private void requestRefund(Payment payment, boolean canFail) {
        try {
            TossPaymentResponse response = client.refund(
                new TossPaymentRefundCommand(payment.getPaymentKey(), payment.getRefundReason()));
            validate(payment, response);
            if (!completeIfCanceled(payment, response)) {
                transactions.defer(payment.getOrderId(), true);
            }
        } catch (CustomException exception) {
            TossPaymentResponse current = findPayment(payment);
            if (completeIfCanceled(payment, current)) {
                return;
            }
            if (canFail && definitive(exception) && "DONE".equals(current.status())) {
                transactions.finish(payment.getOrderId(), exception.getMessage());
                return;
            }
            throw exception;
        }
    }

    private TossPaymentResponse findPayment(Payment payment) {
        TossPaymentResponse response = client.findPayment(payment.getPaymentKey());
        validate(payment, response);
        return response;
    }

    private boolean completeIfCanceled(Payment payment, TossPaymentResponse response) {
        if (!"CANCELED".equals(response.status())) {
            return false;
        }
        transactions.finish(payment.getOrderId(), null);
        return true;
    }

    private boolean definitive(CustomException e) {
        return e.getErrorCode() == PaymentErrorCode.TOSS_PAYMENT_INVALID_REQUEST
            || e.getErrorCode() == PaymentErrorCode.TOSS_PAYMENT_UNAUTHORIZED
            || e.getErrorCode() == PaymentErrorCode.INVALID_SECRET_KEY
            || e.getErrorCode() == PaymentErrorCode.TOSS_PAYMENT_CANCEL_FAILED;
    }

    private void validate(Payment payment, TossPaymentResponse response) {
        if (response == null || !payment.getPaymentKey().equals(response.paymentKey())
            || !payment.getOrderId().toString().equals(response.orderId())
            || !payment.getAmount().equals(response.totalAmount())) {
            throw new IllegalStateException("Refund response does not match payment");
        }
    }
}
