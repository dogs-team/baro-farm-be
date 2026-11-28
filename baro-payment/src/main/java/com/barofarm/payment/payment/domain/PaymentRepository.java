package com.barofarm.payment.payment.domain;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface PaymentRepository {

    Payment save(Payment payment);

    Optional<Payment> findByPaymentKey(String paymentKey);

    Optional<Payment> findByPaymentKeyForUpdate(String paymentKey);

    Optional<Payment> findByOrderId(UUID orderId);

    List<Payment> findPendingCreatedBefore(LocalDateTime cutoff);
}
