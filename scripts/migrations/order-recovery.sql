-- Run once with order writes and old compensation execution stopped.
-- Select the order service database first.
ALTER TABLE order_outbox_event ADD COLUMN failure_count INT NOT NULL DEFAULT 0,
    ADD COLUMN last_error VARCHAR(1000) NULL;
CREATE INDEX idx_order_status_created_at ON orders(status, created_at);
UPDATE order_outbox_event SET status = 'PENDING'
WHERE status IN ('FAILED', 'PROCESSING');

