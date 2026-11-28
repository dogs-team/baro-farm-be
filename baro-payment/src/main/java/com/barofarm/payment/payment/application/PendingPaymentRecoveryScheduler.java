package com.barofarm.payment.payment.application;

import com.barofarm.payment.payment.domain.Payment;
import com.barofarm.payment.payment.domain.PaymentStatus;
import com.barofarm.payment.payment.infrastructure.rest.TossPaymentClient;
import com.barofarm.payment.payment.infrastructure.rest.dto.TossPaymentResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
@Slf4j
public class PendingPaymentRecoveryScheduler {
    private final PaymentTransactionService transactionService;
    private final TossPaymentClient tossPaymentClient;

    @Scheduled(fixedDelayString = "${payment.recovery.interval-ms:10000}")
    public void recoverPendingPayments() {
        for (Payment payment : transactionService.findStalePending()) {
            try {
                if (payment.getStatus() != PaymentStatus.PENDING) {
                    continue;
                }
                TossPaymentResponse response = tossPaymentClient.findPayment(payment.getPaymentKey());
                if (response != null && "DONE".equals(response.status())) {
                    response = tossPaymentClient.refund(new com.barofarm.payment.payment.application.dto.request
                        .TossPaymentRefundCommand(payment.getPaymentKey(), "Incomplete payment recovery"));
                }
                if (response != null && "CANCELED".equals(response.status())) {
                    transactionService.finishPending(payment.getPaymentKey(), PaymentStatus.REFUNDED, null);
                } else if (response != null && ("ABORTED".equals(response.status())
                        || "EXPIRED".equals(response.status()))) {
                    transactionService.finishPending(payment.getPaymentKey(), PaymentStatus.FAILED, response.status());
                }
            } catch (RuntimeException exception) {
                log.warn("Pending payment recovery deferred. paymentId={}", payment.getId(), exception);
            }
        }
    }
}
