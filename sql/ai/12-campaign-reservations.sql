USE ai_campaign_db;

SET @upgrade=IF(EXISTS (
    SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE()
       AND table_name='campaign_reservation' AND column_name='create_by'
), 'DO 0', 'ALTER TABLE campaign_reservation
    ADD COLUMN create_by DATETIME(3),
    ADD COLUMN order_no BIGINT,
    ADD COLUMN next_check_at DATETIME(3),
    ADD COLUMN terminate_count INT UNSIGNED NOT NULL DEFAULT 0,
    ADD INDEX ix_reservation_check(status,next_check_at,reservation_id)');
PREPARE reservation_upgrade FROM @upgrade;
EXECUTE reservation_upgrade;
DEALLOCATE PREPARE reservation_upgrade;

CREATE TABLE IF NOT EXISTS reservation_exception (
    reservation_id BIGINT NOT NULL,
    reason VARCHAR(40) NOT NULL,
    order_no BIGINT,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (reservation_id,reason)
) ENGINE=InnoDB;

USE ai_order_db;
SET @upgrade=IF(EXISTS (
    SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE()
       AND table_name='orders' AND column_name='create_by'
), 'DO 0', 'ALTER TABLE orders ADD COLUMN create_by DATETIME(3)');
PREPARE purchase_deadline_upgrade FROM @upgrade;
EXECUTE purchase_deadline_upgrade;
DEALLOCATE PREPARE purchase_deadline_upgrade;

SET @upgrade=IF(EXISTS (
    SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE()
       AND table_name='orders' AND column_name='close_early'
), 'DO 0', 'ALTER TABLE orders ADD COLUMN close_early BOOLEAN NOT NULL DEFAULT FALSE');
PREPARE cancel_upgrade FROM @upgrade;
EXECUTE cancel_upgrade;
DEALLOCATE PREPARE cancel_upgrade;
