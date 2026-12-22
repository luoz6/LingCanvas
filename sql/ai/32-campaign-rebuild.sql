USE ai_campaign_db;

CREATE TABLE IF NOT EXISTS campaign_rebuild (
    rebuild_id BIGINT NOT NULL PRIMARY KEY,
    campaign_id BIGINT NOT NULL,
    source_epoch BIGINT NOT NULL,
    expected_version BIGINT NOT NULL,
    operator_name VARCHAR(96) NOT NULL,
    reason VARCHAR(256) NOT NULL,
    state VARCHAR(16) NOT NULL,
    available INT, reserved INT, sold INT,
    last_error VARCHAR(64),
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    KEY ix_rebuild_campaign(campaign_id,rebuild_id),
    CHECK (state IN ('PAUSED','DRAINING','REBUILDING','COMMITTED','ABORTED'))
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS campaign_rebuild_attempt (
    campaign_id BIGINT NOT NULL,
    version BIGINT NOT NULL,
    rebuild_id BIGINT NOT NULL,
    source_epoch BIGINT NOT NULL,
    target_epoch BIGINT NOT NULL,
    state VARCHAR(16) NOT NULL,
    cleaned_at DATETIME(3),
    PRIMARY KEY(campaign_id,version),
    UNIQUE KEY uk_rebuild_target(campaign_id,target_epoch),
    KEY ix_rebuild_coverage(campaign_id,state,source_epoch),
    KEY ix_rebuild_cleanup(state,cleaned_at,campaign_id,version),
    CHECK (target_epoch>source_epoch AND state IN ('STAGING','TAKEN_OVER','COMMITTED','ABORTED'))
) ENGINE=InnoDB;

SET @rebuild_upgrade=IF(EXISTS(SELECT 1 FROM information_schema.STATISTICS WHERE TABLE_SCHEMA=DATABASE()
     AND TABLE_NAME='campaign_runtime' AND INDEX_NAME='ix_rebuild_due'),'DO 0',
     'ALTER TABLE campaign_runtime ADD INDEX ix_rebuild_due(rebuild_phase,lease_until,campaign_id)');
PREPARE rebuild_upgrade FROM @rebuild_upgrade;
EXECUTE rebuild_upgrade;
DEALLOCATE PREPARE rebuild_upgrade;

SET @rebuild_upgrade=IF(EXISTS(SELECT 1 FROM information_schema.STATISTICS WHERE TABLE_SCHEMA=DATABASE()
     AND TABLE_NAME='campaign_intent' AND INDEX_NAME='ix_intent_rebuild'),'DO 0',
     'ALTER TABLE campaign_intent ADD INDEX ix_intent_rebuild(campaign_id,state,reservation_id)');
PREPARE rebuild_upgrade FROM @rebuild_upgrade;
EXECUTE rebuild_upgrade;
DEALLOCATE PREPARE rebuild_upgrade;
