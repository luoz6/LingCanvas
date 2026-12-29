-- V9.2 Pre-Stage-F Review Patch #6: Complete manual replay lifecycle and audit columns (idempotent).
-- Adds replay_attempts, replay_temp_failures, last_replay_error, last_operator, last_operated_at, disposition,
-- and extends campaign_confirmation_exception.status CHECK to allow EXPIRED for business-deadline disposition.
USE ai_campaign_db;

SET @col_replay_attempts = IF(EXISTS(
    SELECT 1 FROM information_schema.COLUMNS
     WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'campaign_confirmation_exception' AND COLUMN_NAME = 'replay_attempts'
), 'DO 0', 'ALTER TABLE campaign_confirmation_exception ADD COLUMN replay_attempts INT NOT NULL DEFAULT 0 AFTER occurrences');
PREPARE s1 FROM @col_replay_attempts; EXECUTE s1; DEALLOCATE PREPARE s1;

SET @col_replay_temp = IF(EXISTS(
    SELECT 1 FROM information_schema.COLUMNS
     WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'campaign_confirmation_exception' AND COLUMN_NAME = 'replay_temp_failures'
), 'DO 0', 'ALTER TABLE campaign_confirmation_exception ADD COLUMN replay_temp_failures INT NOT NULL DEFAULT 0 AFTER replay_attempts');
PREPARE s2 FROM @col_replay_temp; EXECUTE s2; DEALLOCATE PREPARE s2;

SET @col_last_replay_err = IF(EXISTS(
    SELECT 1 FROM information_schema.COLUMNS
     WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'campaign_confirmation_exception' AND COLUMN_NAME = 'last_replay_error'
), 'DO 0', 'ALTER TABLE campaign_confirmation_exception ADD COLUMN last_replay_error VARCHAR(128) NULL AFTER replay_temp_failures');
PREPARE s3 FROM @col_last_replay_err; EXECUTE s3; DEALLOCATE PREPARE s3;

SET @col_last_operator = IF(EXISTS(
    SELECT 1 FROM information_schema.COLUMNS
     WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'campaign_confirmation_exception' AND COLUMN_NAME = 'last_operator'
), 'DO 0', 'ALTER TABLE campaign_confirmation_exception ADD COLUMN last_operator VARCHAR(96) NULL AFTER last_replay_error');
PREPARE s4 FROM @col_last_operator; EXECUTE s4; DEALLOCATE PREPARE s4;

SET @col_last_operated_at = IF(EXISTS(
    SELECT 1 FROM information_schema.COLUMNS
     WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'campaign_confirmation_exception' AND COLUMN_NAME = 'last_operated_at'
), 'DO 0', 'ALTER TABLE campaign_confirmation_exception ADD COLUMN last_operated_at DATETIME(3) NULL AFTER last_operator');
PREPARE s5 FROM @col_last_operated_at; EXECUTE s5; DEALLOCATE PREPARE s5;

SET @col_disposition = IF(EXISTS(
    SELECT 1 FROM information_schema.COLUMNS
     WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'campaign_confirmation_exception' AND COLUMN_NAME = 'disposition'
), 'DO 0', 'ALTER TABLE campaign_confirmation_exception ADD COLUMN disposition VARCHAR(64) NULL AFTER last_operated_at');
PREPARE s6 FROM @col_disposition; EXECUTE s6; DEALLOCATE PREPARE s6;

SET @old_status_ck = (
    SELECT tc.CONSTRAINT_NAME
      FROM information_schema.TABLE_CONSTRAINTS tc
      JOIN information_schema.CHECK_CONSTRAINTS cc
        ON cc.CONSTRAINT_SCHEMA = tc.CONSTRAINT_SCHEMA
       AND cc.CONSTRAINT_NAME = tc.CONSTRAINT_NAME
     WHERE tc.TABLE_SCHEMA = DATABASE()
       AND tc.TABLE_NAME = 'campaign_confirmation_exception'
       AND tc.CONSTRAINT_TYPE = 'CHECK'
       AND cc.CHECK_CLAUSE LIKE '%REPLAY_PENDING%'
       AND cc.CHECK_CLAUSE NOT LIKE '%EXPIRED%'
     LIMIT 1
);
SET @drop_old_ck_ddl = IF(@old_status_ck IS NULL, 'DO 0',
    CONCAT('ALTER TABLE campaign_confirmation_exception DROP CHECK `', @old_status_ck, '`'));
PREPARE s7 FROM @drop_old_ck_ddl; EXECUTE s7; DEALLOCATE PREPARE s7;

SET @add_status_ck_ddl = IF(EXISTS(
    SELECT 1 FROM information_schema.TABLE_CONSTRAINTS
     WHERE TABLE_SCHEMA = DATABASE()
       AND TABLE_NAME = 'campaign_confirmation_exception'
       AND CONSTRAINT_NAME = 'ck_confirm_exc_status'
), 'DO 0', 'ALTER TABLE campaign_confirmation_exception ADD CONSTRAINT ck_confirm_exc_status CHECK (status IN (''OPEN'', ''ISOLATED'', ''REPLAY_PENDING'', ''RESOLVED'', ''EXPIRED''))');
PREPARE s8 FROM @add_status_ck_ddl; EXECUTE s8; DEALLOCATE PREPARE s8;

SET @add_expired_ck_ddl = IF(EXISTS(
    SELECT 1 FROM information_schema.TABLE_CONSTRAINTS
     WHERE TABLE_SCHEMA = DATABASE()
       AND TABLE_NAME = 'campaign_confirmation_exception'
       AND CONSTRAINT_NAME = 'ck_confirm_exc_expired'
), 'DO 0', 'ALTER TABLE campaign_confirmation_exception ADD CONSTRAINT ck_confirm_exc_expired CHECK (status <> ''EXPIRED'' OR handled_at IS NOT NULL)');
PREPARE s9 FROM @add_expired_ck_ddl; EXECUTE s9; DEALLOCATE PREPARE s9;
