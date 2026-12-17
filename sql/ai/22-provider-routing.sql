USE ai_creation_db;
SET NAMES utf8mb4;

-- Older local bootstrap connections read UTF-8 seed labels as MySQL latin1.
-- Repair only an exact corrupted seed value, preserving administrator-defined names.
UPDATE ai_provider p JOIN (
    SELECT 401 provider_id,'本地演示生成器' label
    UNION ALL SELECT 402,'百炼北京试用'
) seed ON seed.provider_id=p.provider_id
   SET p.name=seed.label
 WHERE CAST(p.name AS BINARY)=CAST(CONVERT(CONVERT(CAST(seed.label AS BINARY) USING latin1) USING utf8mb4) AS BINARY);

UPDATE ai_model m JOIN (
    SELECT 301 model_id,'本地插画模型（模拟）' label
    UNION ALL SELECT 302,'万相 2.2 Flash'
) seed ON seed.model_id=m.model_id
   SET m.name=seed.label
 WHERE CAST(m.name AS BINARY)=CAST(CONVERT(CONVERT(CAST(seed.label AS BINARY) USING latin1) USING utf8mb4) AS BINARY);

-- Version operational changes independently of the WAN throttle window.
SET @ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.columns
     WHERE table_schema=DATABASE() AND table_name='ai_provider' AND column_name='ops_version'
), 'DO 0', 'ALTER TABLE ai_provider ADD COLUMN ops_version BIGINT NOT NULL DEFAULT 0');
PREPARE provider_upgrade FROM @ddl;
EXECUTE provider_upgrade;
DEALLOCATE PREPARE provider_upgrade;

SET @ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.columns
     WHERE table_schema=DATABASE() AND table_name='creation_task' AND column_name='routing_policy'
), 'DO 0', 'ALTER TABLE creation_task
    ADD COLUMN routing_policy VARCHAR(16),
    ADD COLUMN capability_version CHAR(64),
    ADD CHECK (routing_policy IN (''FIXED'',''AUTO'',''FAST'',''ECONOMY'') OR routing_policy IS NULL)');
PREPARE provider_upgrade FROM @ddl;
EXECUTE provider_upgrade;
DEALLOCATE PREPARE provider_upgrade;

CREATE TABLE IF NOT EXISTS model_dispatch_control (
    control_id TINYINT NOT NULL PRIMARY KEY,
    dispatch_scope VARCHAR(16) NOT NULL,
    paused BOOLEAN NOT NULL DEFAULT FALSE,
    migration_version INT NOT NULL DEFAULT 0,
    scope_version BIGINT NOT NULL DEFAULT 0,
    CHECK (control_id=1 AND dispatch_scope IN ('PROVIDER','MODEL'))
) ENGINE=InnoDB;
INSERT INTO model_dispatch_control(control_id,dispatch_scope) VALUES (1,'PROVIDER')
ON DUPLICATE KEY UPDATE control_id=model_dispatch_control.control_id;

CREATE TABLE IF NOT EXISTS model_dispatch_migration (
    scope_version BIGINT NOT NULL PRIMARY KEY,
    from_scope VARCHAR(16) NOT NULL,
    to_scope VARCHAR(16) NOT NULL,
    mapped_position BIGINT NOT NULL,
    applied_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS model_dispatch_clock (
    model_id BIGINT NOT NULL PRIMARY KEY,
    virtual_position BIGINT NOT NULL DEFAULT 0,
    scan_position BIGINT,
    scan_ready_at DATETIME(3),
    scan_user_id BIGINT,
    CHECK (virtual_position>=0),
    CHECK ((scan_position IS NULL)=(scan_ready_at IS NULL) AND (scan_position IS NULL)=(scan_user_id IS NULL))
) ENGINE=InnoDB;
INSERT INTO model_dispatch_clock(model_id) VALUES (301),(302)
ON DUPLICATE KEY UPDATE model_id=model_dispatch_clock.model_id;

CREATE TABLE IF NOT EXISTS model_dispatch_user (
    model_id BIGINT NOT NULL,
    user_id BIGINT NOT NULL,
    dispatch_weight TINYINT UNSIGNED NOT NULL DEFAULT 1,
    next_position BIGINT NOT NULL DEFAULT 0,
    PRIMARY KEY (model_id,user_id),
    CHECK (dispatch_weight BETWEEN 1 AND 8 AND next_position>=0)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS provider_runtime (
    provider_id BIGINT NOT NULL PRIMARY KEY,
    baseline_ms BIGINT NOT NULL,
    estimated_micros BIGINT NOT NULL,
    CHECK (baseline_ms>0 AND estimated_micros>=0)
) ENGINE=InnoDB;
INSERT INTO provider_runtime(provider_id,baseline_ms,estimated_micros) VALUES (401,2000,0),(402,15000,140000)
ON DUPLICATE KEY UPDATE provider_id=provider_runtime.provider_id;

SET @ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.columns
     WHERE table_schema=DATABASE() AND table_name='provider_runtime' AND column_name='breaker_epoch'
), 'DO 0', 'ALTER TABLE provider_runtime
    ADD COLUMN breaker_state VARCHAR(16) NOT NULL DEFAULT ''CLOSED'',
    ADD COLUMN breaker_epoch BIGINT NOT NULL DEFAULT 0,
    ADD COLUMN failure_count INT NOT NULL DEFAULT 0,
    ADD COLUMN open_until DATETIME(3),
    ADD COLUMN probe_attempt_id BIGINT,
    ADD COLUMN probe_lease_until DATETIME(3)');
PREPARE provider_upgrade FROM @ddl;
EXECUTE provider_upgrade;
DEALLOCATE PREPARE provider_upgrade;

CREATE TABLE IF NOT EXISTS route_decision (
    attempt_id BIGINT NOT NULL PRIMARY KEY,
    task_id BIGINT NOT NULL,
    model_id BIGINT NOT NULL,
    breaker_epoch BIGINT,
    throttle_epoch BIGINT,
    policy VARCHAR(16) NOT NULL,
    stats_at DATETIME(3) NOT NULL,
    candidate_summary JSON NOT NULL,
    chosen_provider BIGINT NOT NULL,
    shadow_provider BIGINT,
    reason_code VARCHAR(32) NOT NULL,
    KEY ix_route_task (task_id,attempt_id)
) ENGINE=InnoDB;

SET @ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.columns
     WHERE table_schema=DATABASE() AND table_name='route_decision' AND column_name='provider_outcome'
), 'DO 0', 'ALTER TABLE route_decision ADD COLUMN provider_outcome VARCHAR(16)');
PREPARE provider_upgrade FROM @ddl;
EXECUTE provider_upgrade;
DEALLOCATE PREPARE provider_upgrade;

SET @ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.statistics
     WHERE table_schema=DATABASE() AND table_name='creation_task' AND index_name='ix_model_dispatch'
), 'DO 0', 'ALTER TABLE creation_task ADD INDEX ix_model_dispatch(model_id,status,next_run_at,task_id)');
PREPARE provider_upgrade FROM @ddl;
EXECUTE provider_upgrade;
DEALLOCATE PREPARE provider_upgrade;

SET @ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.statistics
     WHERE table_schema=DATABASE() AND table_name='task_attempt' AND index_name='ix_provider_health'
), 'DO 0', 'ALTER TABLE task_attempt ADD INDEX ix_provider_health(provider_id,status,updated_at)');
PREPARE provider_upgrade FROM @ddl;
EXECUTE provider_upgrade;
DEALLOCATE PREPARE provider_upgrade;
