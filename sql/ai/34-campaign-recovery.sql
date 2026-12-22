USE ai_campaign_db;

CREATE TABLE IF NOT EXISTS campaign_queue_count_audit (
    audit_id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    campaign_id BIGINT NOT NULL,
    epoch BIGINT NOT NULL,
    previous_epoch BIGINT,
    previous_count INT,
    actual_count INT NOT NULL,
    operator_name VARCHAR(96) NOT NULL,
    reason VARCHAR(256) NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    KEY ix_queue_count_audit(campaign_id,audit_id)
) ENGINE=InnoDB;

SET @recovery_ddl=IF(EXISTS(SELECT 1 FROM information_schema.STATISTICS WHERE TABLE_SCHEMA=DATABASE()
    AND TABLE_NAME='purchase_request' AND INDEX_NAME='ix_queue_purchase_campaign'),'DO 0',
    'ALTER TABLE purchase_request ADD COLUMN queue_campaign_id VARCHAR(20) GENERATED ALWAYS AS
        (CASE WHEN admission_mode=''REDIS_MQ'' THEN LEFT(snapshot->>''$.campaignId'',20) END) VIRTUAL,
     ADD INDEX ix_queue_purchase_campaign(queue_campaign_id,reservation_id)');
PREPARE recovery_upgrade FROM @recovery_ddl;
EXECUTE recovery_upgrade;
DEALLOCATE PREPARE recovery_upgrade;

SET @recovery_ddl=IF(EXISTS(SELECT 1 FROM information_schema.STATISTICS WHERE TABLE_SCHEMA=DATABASE()
    AND TABLE_NAME='campaign_hold_guard' AND INDEX_NAME='ix_hold_guard_campaign'),'DO 0',
    'ALTER TABLE campaign_hold_guard ADD INDEX ix_hold_guard_campaign(campaign_id,decision,reservation_id)');
PREPARE recovery_upgrade FROM @recovery_ddl;
EXECUTE recovery_upgrade;
DEALLOCATE PREPARE recovery_upgrade;

SET @recovery_ddl=IF(EXISTS(SELECT 1 FROM information_schema.STATISTICS WHERE TABLE_SCHEMA=DATABASE()
    AND TABLE_NAME='campaign_admission_control' AND INDEX_NAME='ix_admission_sample'),'DO 0',
    'ALTER TABLE campaign_admission_control ADD INDEX ix_admission_sample(sampled_at,campaign_id)');
PREPARE recovery_upgrade FROM @recovery_ddl;
EXECUTE recovery_upgrade;
DEALLOCATE PREPARE recovery_upgrade;

SET @recovery_ddl=IF(EXISTS(SELECT 1 FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()
    AND TABLE_NAME='campaign_reservation' AND COLUMN_NAME='order_missing'),'DO 0',
    'ALTER TABLE campaign_reservation ADD COLUMN order_missing BOOLEAN NOT NULL DEFAULT FALSE');
PREPARE recovery_upgrade FROM @recovery_ddl;
EXECUTE recovery_upgrade;
DEALLOCATE PREPARE recovery_upgrade;
