package com.barofarm.payment.payment.domain;

import com.barofarm.entity.BaseEntity;
import com.barofarm.payment.payment.infrastructure.rest.dto.TossPaymentResponse;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.LocalDateTime;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Entity
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@Table(name = "payment", indexes = @jakarta.persistence.Index(
    name = "idx_payment_refund_recovery", columnList = "refund_state, refund_recovery_at"))
public class Payment extends BaseEntity {

    @Id
    private UUID id;

    @Column(name = "user_id", columnDefinition = "BINARY(16)")
    private UUID userId;

    @Column(name = "payment_key", nullable = false, unique = true, length = 200)
    private String paymentKey;

    @Column(name = "order_id", columnDefinition = "BINARY(16)", unique = true)
    private UUID orderId;

    @Column(name = "total_amount", nullable = false)
    private Long amount;

    @Column(name = "method", length = 50)
    private String method;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private PaymentStatus status;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private Purpose purpose;

    @Column(name = "requested_at")
    private LocalDateTime requestedAt;

    @Column(name = "approved_at")
    private LocalDateTime approvedAt;

    @Column(name = "fail_reason")
    private String failReason;

    private Payment(UUID userId,
                    String paymentKey,
                    UUID orderId,
                    Long amount,
                    String method,
                    Purpose purpose,
                    LocalDateTime requstedAt,
                    LocalDateTime approvedAt
    ) {
        this.id = UUID.randomUUID();
        this.userId = userId;
        this.paymentKey = paymentKey;
        this.orderId = orderId;
        this.amount = amount;
        this.method = method;
        this.purpose = purpose;
        this.requestedAt = requstedAt;
        this.approvedAt = approvedAt;
        this.status = PaymentStatus.CONFIRMED;
        this.failReason = null;
    }


    public static Payment of(UUID userId, TossPaymentResponse response, Purpose purpose) {
        return new Payment(
            userId,
            response.paymentKey(),
            UUID.fromString(response.orderId()),
            response.totalAmount(),
            response.method(),
            purpose,
            response.requestedAt() != null
                ? response.requestedAt().toLocalDateTime()
                : null,
            response.approvedAt() != null
                ? response.approvedAt().toLocalDateTime()
                : null
        );
    }

    public static Payment pending(UUID userId, String paymentKey, UUID orderId, Long amount) {
        Payment payment = new Payment(userId, paymentKey, orderId, amount, null, Purpose.ORDER_PAYMENT,
            LocalDateTime.now(), null);
        payment.status = PaymentStatus.PENDING;
        return payment;
    }

    public void confirm(TossPaymentResponse response) {
        if (!"DONE".equals(response.status())) {
            throw new IllegalArgumentException("Payment is not approved");
        }
        if (!paymentKey.equals(response.paymentKey()) || !orderId.equals(UUID.fromString(response.orderId()))
            || !amount.equals(response.totalAmount())) {
            throw new IllegalArgumentException("Toss payment response does not match pending payment");
        }
        this.status = PaymentStatus.CONFIRMED;
        this.method = response.method();
        this.requestedAt = response.requestedAt() == null ? null : response.requestedAt().toLocalDateTime();
        this.approvedAt = response.approvedAt() == null ? null : response.approvedAt().toLocalDateTime();
    }

    public static Payment of(UUID userId, UUID orderId, Long amount) {
        LocalDateTime now = LocalDateTime.now();
        return new Payment(
            userId,
            "DEPOSIT:" + orderId,
            orderId,
            amount,
            "DEPOSIT",
            Purpose.ORDER_PAYMENT,
            now,
            now
        );
    }

    public void markConfirmed(String method, LocalDateTime approvedAt, LocalDateTime requestedAt) {
        this.status = PaymentStatus.CONFIRMED;
        this.method = method;
        this.approvedAt = approvedAt;
        this.requestedAt = requestedAt;
        this.failReason = null;
    }



    public void fail(String reason) {
        this.status = PaymentStatus.FAILED;
        this.failReason = reason;
    }

    @Column(name = "refund_state", nullable = false, length = 20)
    private String refundState = "NONE";
    private String refundReason;
    private boolean orderCancelRequested;
    private boolean refundUncertain;
    @Column(name = "refund_recovery_at")
    private LocalDateTime refundRecoveryAt;

    public void requestRefund(boolean orderCancel) {
        if ("NONE".equals(refundState) && status == PaymentStatus.CONFIRMED) {
            orderCancelRequested = orderCancel;
            refundState = "PENDING";
            refundReason = (orderCancel ? "Order canceled: " : "Inventory confirmation failed for order ") + orderId;
            refundRecoveryAt = LocalDateTime.now().plusSeconds(300);
        }
    }

    public void deferRefund(boolean uncertain) {
        refundUncertain |= uncertain;
        refundRecoveryAt = LocalDateTime.now().plusSeconds(10);
    }

    public void scheduleRefundRecovery(LocalDateTime at) {
        refundRecoveryAt = at;
    }

    public void completeRefund() {
        refund();
        refundState = "SUCCEEDED";
    }
    public void failRefund(String reason) {
        refundState = "FAILED";
        failReason = reason;
    }

    public void refund() {
        this.status = PaymentStatus.REFUNDED;
    }
}
