USE ai_campaign_db;

-- Existing campaigns retain their runtime, including manually prepared Redis epochs.
SET @mode_ddl=IF(EXISTS(SELECT 1 FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()
    AND TABLE_NAME='campaign' AND COLUMN_NAME='initial_mode'),'DO 0',
    'ALTER TABLE campaign ADD COLUMN initial_mode ENUM(''MYSQL'',''REDIS_MQ'') NOT NULL DEFAULT ''MYSQL''');
PREPARE mode_upgrade FROM @mode_ddl;
EXECUTE mode_upgrade;
DEALLOCATE PREPARE mode_upgrade;

-- Only new rows use this trigger. A Redis runtime is closed to buyers until warmup commits.
DROP TRIGGER IF EXISTS campaign_create_runtime;
CREATE TRIGGER campaign_create_runtime AFTER INSERT ON campaign FOR EACH ROW
    INSERT INTO campaign_runtime(campaign_id,mode,epoch,state)
    VALUES (NEW.campaign_id,NEW.initial_mode,IF(NEW.initial_mode='REDIS_MQ',NEW.campaign_id,0),
            IF(NEW.initial_mode='REDIS_MQ','PREPARING','OPEN'));
ALTER TABLE campaign ALTER COLUMN initial_mode SET DEFAULT 'REDIS_MQ';
