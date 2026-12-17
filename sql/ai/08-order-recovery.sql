-- Run after 02-order and 03-pay. MySQL 8 applies the entire ALTER atomically.
USE ai_order_db;
SET @upgrade = IF(EXISTS (
    SELECT 1 FROM information_schema.columns
    WHERE table_schema=DATABASE() AND table_name='orders' AND column_name='next_check_at'
), 'DO 0', 'ALTER TABLE orders
    ADD COLUMN payment_no BIGINT,
    ADD COLUMN channel_trade_no VARCHAR(128),
    ADD COLUMN check_count INT UNSIGNED NOT NULL DEFAULT 0,
    ADD COLUMN next_check_at DATETIME(3),
    ADD INDEX ix_recheck (status,next_check_at,order_no)');
PREPARE order_upgrade FROM @upgrade;
EXECUTE order_upgrade;
DEALLOCATE PREPARE order_upgrade;

-- Backfill only matching terminal receipts from pre-upgrade local installations.
UPDATE orders o JOIN ai_pay_db.payment p ON p.order_no=o.order_no
   SET o.payment_no=p.payment_no, o.channel_trade_no=p.channel_trade_no, o.updated_at=o.updated_at
 WHERE o.status IN ('PAID','CLOSED') AND p.status=o.status AND p.amount_fen=o.amount_fen
   AND p.expire_at=o.expire_at AND p.payment_no IS NOT NULL AND o.payment_no IS NULL;

-- Order owns these observations. Pay's payment_exception is for channel-side evidence.
CREATE TABLE IF NOT EXISTS order_exception (
    exception_id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    order_no BIGINT NOT NULL,
    reason VARCHAR(64) NOT NULL,
    evidence JSON NOT NULL,
    fingerprint BINARY(32) NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'OPEN',
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    resolved_at DATETIME(3),
    UNIQUE KEY uk_evidence(order_no,reason,fingerprint),
    KEY ix_pending(status,created_at,exception_id)
) ENGINE=InnoDB;

-- NULL also represents a deliberate manual hold. Stop records survive repeated upgrades.
UPDATE orders o SET o.next_check_at=UTC_TIMESTAMP(3), o.updated_at=o.updated_at
 WHERE o.next_check_at IS NULL AND o.check_count=0
   AND (o.status='CLOSING' OR (o.status='PAID' AND o.fulfillment_status='PENDING'))
   AND NOT EXISTS (
       SELECT 1 FROM order_exception e WHERE e.order_no=o.order_no
         AND e.reason IN ('CLOSE_UNRESOLVED','GRANT_MISMATCH','PAID_EVENT_MISMATCH','GRANT_UNRESOLVED')
   );
