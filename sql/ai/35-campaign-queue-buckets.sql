USE ai_campaign_db;

-- Existing epochs keep the legacy counter until the next initialization/rebuild.
SET @bucket_ddl=IF(EXISTS(SELECT 1 FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()
    AND TABLE_NAME='campaign_admission_control' AND COLUMN_NAME='bucket_count'),'DO 0',
    'ALTER TABLE campaign_admission_control ADD COLUMN bucket_count TINYINT UNSIGNED NOT NULL DEFAULT 1');
PREPARE bucket_upgrade FROM @bucket_ddl;
EXECUTE bucket_upgrade;
DEALLOCATE PREPARE bucket_upgrade;

SET @bucket_ddl=IF(EXISTS(SELECT 1 FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()
    AND TABLE_NAME='campaign_intent' AND COLUMN_NAME='queue_bucket'),'DO 0',
    'ALTER TABLE campaign_intent ADD COLUMN queue_bucket TINYINT UNSIGNED NULL');
PREPARE bucket_upgrade FROM @bucket_ddl;
EXECUTE bucket_upgrade;
DEALLOCATE PREPARE bucket_upgrade;

CREATE TABLE IF NOT EXISTS campaign_queue_bucket (
    campaign_id BIGINT NOT NULL,
    epoch BIGINT NOT NULL,
    bucket_no TINYINT UNSIGNED NOT NULL,
    queued INT NOT NULL DEFAULT 0,
    PRIMARY KEY (campaign_id,epoch,bucket_no),
    CHECK (queued>=0)
) ENGINE=InnoDB;

SET @bucket_ddl=IF(EXISTS(SELECT 1 FROM information_schema.STATISTICS WHERE TABLE_SCHEMA=DATABASE()
    AND TABLE_NAME='campaign_reservation' AND INDEX_NAME='ix_terminal_binding'),'DO 0',
    'ALTER TABLE campaign_reservation ADD INDEX ix_terminal_binding(status,unverified_order_no,next_check_at)');
PREPARE bucket_upgrade FROM @bucket_ddl;
EXECUTE bucket_upgrade;
DEALLOCATE PREPARE bucket_upgrade;
