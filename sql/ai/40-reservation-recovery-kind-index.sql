-- V9.2 D02: Classified reservation recovery covering index (idempotent).
-- Separates terminal_hint (0), unbound (1), and bound (2) due scans without scanning other classes or filesorting.
USE ai_campaign_db;

SET @recovery_kind_col_ddl = IF(EXISTS(
    SELECT 1 FROM information_schema.COLUMNS
     WHERE TABLE_SCHEMA = DATABASE()
       AND TABLE_NAME = 'campaign_reservation'
       AND COLUMN_NAME = 'recovery_kind'
), 'DO 0', 'ALTER TABLE campaign_reservation
    ADD COLUMN recovery_kind TINYINT GENERATED ALWAYS AS (
        CASE
            WHEN order_no IS NOT NULL THEN 2
            WHEN unverified_order_no IS NOT NULL THEN 0
            ELSE 1
        END
    ) VIRTUAL');
PREPARE recovery_kind_col_upgrade FROM @recovery_kind_col_ddl;
EXECUTE recovery_kind_col_upgrade;
DEALLOCATE PREPARE recovery_kind_col_upgrade;

SET @recovery_kind_cols = (
    SELECT GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX)
      FROM information_schema.STATISTICS
     WHERE TABLE_SCHEMA = DATABASE()
       AND TABLE_NAME = 'campaign_reservation'
       AND INDEX_NAME = 'ix_reservation_recovery_kind'
);
SET @recovery_kind_idx_ddl = CASE
    WHEN @recovery_kind_cols = 'status,recovery_kind,next_check_at,reservation_id,campaign_id' THEN 'DO 0'
    WHEN @recovery_kind_cols IS NULL THEN
        'ALTER TABLE campaign_reservation ADD INDEX ix_reservation_recovery_kind(status,recovery_kind,next_check_at,reservation_id,campaign_id)'
    ELSE
        'ALTER TABLE campaign_reservation DROP INDEX ix_reservation_recovery_kind, ADD INDEX ix_reservation_recovery_kind(status,recovery_kind,next_check_at,reservation_id,campaign_id)'
END;
PREPARE recovery_kind_idx_upgrade FROM @recovery_kind_idx_ddl;
EXECUTE recovery_kind_idx_upgrade;
DEALLOCATE PREPARE recovery_kind_idx_upgrade;
