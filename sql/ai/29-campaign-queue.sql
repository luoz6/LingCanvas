USE ai_campaign_db;

CREATE TABLE IF NOT EXISTS campaign_runtime (
    campaign_id BIGINT NOT NULL PRIMARY KEY,
    mode VARCHAR(8) NOT NULL DEFAULT 'MYSQL',
    epoch BIGINT NOT NULL DEFAULT 0,
    state VARCHAR(12) NOT NULL DEFAULT 'OPEN',
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    rebuild_id BIGINT, target_epoch BIGINT, rebuild_phase VARCHAR(32),
    freeze_t3 BOOLEAN NOT NULL DEFAULT FALSE,
    owner VARCHAR(96), lease_version BIGINT NOT NULL DEFAULT 0, lease_until DATETIME(3),
    KEY ix_mode (mode,campaign_id),
    CHECK (mode IN ('MYSQL','REDIS_MQ')),
    CHECK (state IN ('PREPARING','OPEN','PAUSED','REBUILDING','ENDED')),
    CHECK (epoch>=0 AND (mode='MYSQL' OR epoch>0))
) ENGINE=InnoDB;

CREATE TRIGGER IF NOT EXISTS campaign_create_runtime AFTER INSERT ON campaign FOR EACH ROW
    INSERT INTO campaign_runtime(campaign_id) VALUES (NEW.campaign_id);
CREATE TRIGGER IF NOT EXISTS campaign_delete_runtime AFTER DELETE ON campaign FOR EACH ROW
    DELETE FROM campaign_runtime WHERE campaign_id=OLD.campaign_id AND mode='MYSQL';

INSERT INTO campaign_runtime(campaign_id)
SELECT campaign_id FROM campaign
ON DUPLICATE KEY UPDATE campaign_runtime.campaign_id=campaign_runtime.campaign_id;

SET @queue_ddl = IF(EXISTS(SELECT 1 FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()
    AND TABLE_NAME='purchase_request' AND COLUMN_NAME='admission_mode'), 'DO 0',
    'ALTER TABLE purchase_request ADD COLUMN admission_mode VARCHAR(8) NOT NULL DEFAULT ''MYSQL'',
        ADD CONSTRAINT ck_purchase_admission_mode CHECK (admission_mode=''MYSQL'' OR
            (admission_mode=''REDIS_MQ'' AND order_type=''SECKILL''))');
PREPARE queue_upgrade FROM @queue_ddl;
EXECUTE queue_upgrade;
DEALLOCATE PREPARE queue_upgrade;

CREATE TABLE IF NOT EXISTS campaign_intent (
    reservation_id BIGINT NOT NULL PRIMARY KEY,
    purchase_no BIGINT NOT NULL UNIQUE,
    campaign_id BIGINT NOT NULL,
    user_id BIGINT NOT NULL,
    epoch BIGINT NOT NULL,
    state VARCHAR(12) NOT NULL,
    reason VARCHAR(64),
    accepted_at DATETIME(3) NOT NULL,
    confirm_by DATETIME(3) NOT NULL,
    create_by DATETIME(3) NOT NULL,
    next_check_at DATETIME(3),
    attempts INT NOT NULL DEFAULT 0,
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    KEY ix_intent_due(state,next_check_at,reservation_id),
    KEY ix_intent_campaign(campaign_id,epoch,state),
    CHECK (state IN ('QUEUED','CONFIRMED','REJECTED')),
    CHECK ((state='REJECTED')=(reason IS NOT NULL)),
    CHECK (accepted_at<confirm_by AND TIMESTAMPDIFF(SECOND,confirm_by,create_by)>=60 AND attempts>=0 AND epoch>0)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS campaign_hold_guard (
    reservation_id BIGINT NOT NULL PRIMARY KEY,
    campaign_id BIGINT NOT NULL,
    epoch BIGINT NOT NULL,
    decision VARCHAR(9) NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    CHECK (decision IN ('COMMITTED','ABORTED'))
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS campaign_projection_task (
    task_id BIGINT NOT NULL PRIMARY KEY,
    campaign_id BIGINT NOT NULL,
    epoch BIGINT NOT NULL,
    reservation_id BIGINT NOT NULL,
    target VARCHAR(16) NOT NULL,
    state VARCHAR(16) NOT NULL DEFAULT 'PENDING',
    next_check_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    attempts INT NOT NULL DEFAULT 0,
    lease_until DATETIME(3),
    lease_version BIGINT NOT NULL DEFAULT 0,
    last_error VARCHAR(64),
    covered_by_rebuild_id BIGINT,
    UNIQUE KEY uk_projection(epoch,reservation_id,target),
    KEY ix_projection_due(state,next_check_at,task_id),
    KEY ix_projection_campaign(campaign_id,epoch,state),
    CHECK (target IN ('QUEUED','CONFIRMED','SOLD','RELEASED')),
    CHECK (state IN ('PENDING','RUNNING','DONE','SUPERSEDED'))
) ENGINE=InnoDB;
