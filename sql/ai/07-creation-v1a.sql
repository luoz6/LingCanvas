-- Idempotent local V1a task-dispatch and private-asset setup.
USE ai_creation_db;
SET NAMES utf8mb4;

-- Short-lived output for delivery. Removed in the terminal settlement transaction.
CREATE TABLE IF NOT EXISTS task_delivery (
    attempt_id BIGINT NOT NULL PRIMARY KEY,
    png MEDIUMBLOB NOT NULL,
    digest BINARY(32) NOT NULL,
    verified BOOLEAN NOT NULL DEFAULT FALSE,
    failures INT NOT NULL DEFAULT 0,
    CHECK (OCTET_LENGTH(png) BETWEEN 1 AND 4194304 AND failures >= 0)
) ENGINE=InnoDB;

INSERT INTO ai_provider(provider_id,name,status,concurrency_limit,safety_window_ms)
VALUES (401,'本地演示生成器','ACTIVE',2,NULL)
ON DUPLICATE KEY UPDATE provider_id=provider_id;

INSERT INTO ai_model_route(model_id,provider_id,upstream_model,priority,status)
VALUES (301,401,'demo-illustration-v1',1,'ACTIVE')
ON DUPLICATE KEY UPDATE model_id=model_id;

INSERT INTO provider_slot(provider_id,slot_no,status)
VALUES (401,1,'FREE'),(401,2,'FREE')
ON DUPLICATE KEY UPDATE provider_id=provider_id;

-- Trial limits are cumulative across restarts. Model 302 also requires explicit application opt-in.
CREATE TABLE IF NOT EXISTS wan_trial (
    provider_id BIGINT PRIMARY KEY,
    accepted BIGINT NOT NULL DEFAULT 0,
    estimated_fen BIGINT NOT NULL DEFAULT 0
) ENGINE=InnoDB;
INSERT INTO wan_trial(provider_id) VALUES (402) ON DUPLICATE KEY UPDATE provider_id=provider_id;
INSERT INTO ai_model(model_id,name,status,current_pricing_version)
VALUES (302,'万相 2.2 Flash','ACTIVE',1) ON DUPLICATE KEY UPDATE model_id=model_id;
INSERT INTO ai_model_pricing(model_id,pricing_version,cost_credits,effective_at)
VALUES (302,1,10,UTC_TIMESTAMP(3)) ON DUPLICATE KEY UPDATE model_id=model_id;
INSERT INTO ai_provider(provider_id,name,status,concurrency_limit)
VALUES (402,'百炼北京试用','ACTIVE',1) ON DUPLICATE KEY UPDATE provider_id=provider_id;
INSERT INTO ai_model_route(model_id,provider_id,upstream_model,priority,status)
VALUES (302,402,'wan2.2-t2i-flash',1,'ACTIVE') ON DUPLICATE KEY UPDATE model_id=model_id;
INSERT INTO provider_slot(provider_id,slot_no,status)
VALUES (402,1,'FREE') ON DUPLICATE KEY UPDATE provider_id=provider_id;

-- An attempt can be authorized once. Receipts commit independently of task transitions.
CREATE TABLE IF NOT EXISTS wan_submission (
    attempt_id BIGINT PRIMARY KEY,
    workspace VARCHAR(63),
    authorized_at DATETIME(3),
    reason VARCHAR(48),
    poll_request_id VARCHAR(128),
    image_count INT,
    result_url TEXT,
    expires_at DATETIME(3),
    download_failures INT NOT NULL DEFAULT 0,
    CHECK (download_failures >= 0 AND (image_count IS NULL OR image_count >= 0))
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS wan_receipt (
    attempt_id BIGINT PRIMARY KEY,
    upstream_id VARCHAR(128),
    request_id VARCHAR(128),
    rejected BOOLEAN NOT NULL,
    received_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    applied BOOLEAN NOT NULL DEFAULT FALSE,
    KEY ix_pending_receipt (applied,attempt_id),
    CHECK (NOT rejected OR upstream_id IS NULL)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS wan_review (
    attempt_id BIGINT NOT NULL,
    lease_version BIGINT NOT NULL,
    action VARCHAR(16) NOT NULL,
    operator_id VARCHAR(64) NOT NULL,
    evidence VARCHAR(128) NOT NULL,
    upstream_id VARCHAR(128),
    workspace VARCHAR(63),
    actual_cost BIGINT,
    bill_id VARCHAR(192),
    reviewed_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (attempt_id,lease_version,action),
    UNIQUE KEY uk_wan_bill_line (bill_id)
) ENGINE=InnoDB;

-- Prior releases never recorded the workspace. Do not assume it matches today's settings.
INSERT INTO wan_submission(attempt_id,authorized_at,reason)
SELECT a.attempt_id,a.created_at,'LEGACY_WORKSPACE'
  FROM task_attempt a LEFT JOIN wan_submission w ON a.attempt_id=w.attempt_id
 WHERE a.provider_id=402 AND w.attempt_id IS NULL;
INSERT INTO model_cost_ledger(attempt_id,provider_id,budget_day,estimated_cost,status)
SELECT a.attempt_id,402,DATE(a.created_at + INTERVAL 8 HOUR),140000,'PENDING_REVIEW'
  FROM task_attempt a LEFT JOIN model_cost_ledger l ON a.attempt_id=l.attempt_id
 WHERE a.provider_id=402 AND l.attempt_id IS NULL;
