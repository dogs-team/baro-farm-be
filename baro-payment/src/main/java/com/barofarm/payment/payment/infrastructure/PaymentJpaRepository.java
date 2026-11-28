package com.barofarm.payment.payment.infrastructure;

import com.barofarm.payment.payment.domain.Payment;
import com.barofarm.payment.payment.domain.PaymentStatus;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface PaymentJpaRepository extends JpaRepository<Payment, UUID> {

    Optional<Payment> findByPaymentKey(String paymentKey);

    @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    @org.springframework.data.jpa.repository.Query("select p from Payment p where p.paymentKey = :key")
    Optional<Payment> findByPaymentKeyForUpdate(@org.springframework.data.repository.query.Param("key") String key);

    @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    @org.springframework.data.jpa.repository.Query("select p from Payment p where p.orderId = :orderId")
    Optional<Payment> lockOrder(@org.springframework.data.repository.query.Param("orderId") UUID orderId);

    List<Payment> findTop100ByRefundStateAndRefundRecoveryAtBeforeOrderByRefundRecoveryAtAsc(
        String state, LocalDateTime cutoff);

    Optional<Payment> findByOrderId(UUID orderId);

    List<Payment> findTop100ByStatusAndCreatedAtBeforeOrderByCreatedAtAsc(PaymentStatus status, LocalDateTime cutoff);
}
