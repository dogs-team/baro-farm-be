-- Stop payment consumers and recovery workers before applying to the payment database.
ALTER TABLE payment ADD COLUMN refund_state VARCHAR(20) NOT NULL DEFAULT 'NONE',
    ADD COLUMN refund_reason VARCHAR(255) NULL,
    ADD COLUMN order_cancel_requested BIT NOT NULL DEFAULT 0,
    ADD COLUMN refund_uncertain BIT NOT NULL DEFAULT 0,
    ADD COLUMN refund_recovery_at DATETIME(6) NULL;
UPDATE payment SET refund_state = 'SUCCEEDED' WHERE status = 'REFUNDED';
CREATE INDEX idx_payment_refund_recovery ON payment(refund_state, refund_recovery_at);
