USE ai_campaign_db;

SET @projection_upgrade=IF(EXISTS(SELECT 1 FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()
    AND TABLE_NAME='campaign_projection_task' AND COLUMN_NAME='created_at'),'DO 0',
    'ALTER TABLE campaign_projection_task ADD COLUMN created_at DATETIME(3) NULL');
PREPARE projection_ddl FROM @projection_upgrade;
EXECUTE projection_ddl;
DEALLOCATE PREPARE projection_ddl;

-- Legacy tasks have only their next scheduled attempt, which bounds the known age.
UPDATE campaign_projection_task SET created_at=LEAST(next_check_at,UTC_TIMESTAMP(3)) WHERE created_at IS NULL;

SET @projection_upgrade=IF(EXISTS(SELECT 1 FROM information_schema.STATISTICS WHERE TABLE_SCHEMA=DATABASE()
    AND TABLE_NAME='campaign_projection_task' AND INDEX_NAME='ix_projection_age'),'DO 0',
    'ALTER TABLE campaign_projection_task
        MODIFY created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
        ADD INDEX ix_projection_age(state,created_at),
        ADD INDEX ix_projection_campaign_age(campaign_id,epoch,state,created_at)');
PREPARE projection_ddl FROM @projection_upgrade;
EXECUTE projection_ddl;
DEALLOCATE PREPARE projection_ddl;
