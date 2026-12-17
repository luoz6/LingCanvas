USE ai_creation_db;

CREATE TABLE IF NOT EXISTS ops_role (
    user_id BIGINT NOT NULL,
    role VARCHAR(16) NOT NULL,
    expires_at DATETIME(3),
    revoked_at DATETIME(3),
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (user_id,role),
    CHECK (role IN ('VIEWER','REVIEWER','OPERATOR','FINANCE','AUDITOR'))
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS ops_audit (
    audit_id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    actor_id BIGINT NOT NULL,
    action VARCHAR(48) NOT NULL,
    target VARCHAR(96) NOT NULL,
    reason VARCHAR(200) NOT NULL,
    before_json JSON,
    after_json JSON,
    trace_id CHAR(36) NOT NULL,
    result VARCHAR(24) NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    KEY ix_ops_audit_created (created_at,audit_id),
    KEY ix_ops_audit_target (target,created_at,audit_id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS ops_command (
    actor_id BIGINT NOT NULL,
    action VARCHAR(48) NOT NULL,
    request_id VARCHAR(96) COLLATE utf8mb4_0900_bin NOT NULL,
    request_hash BINARY(32) NOT NULL,
    result_status VARCHAR(24),
    result_version BIGINT,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (actor_id,action,request_id),
    CHECK ((result_status IS NULL) = (result_version IS NULL))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

SET @ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.statistics
     WHERE table_schema=DATABASE() AND table_name='ops_audit' AND index_name='ix_ops_audit_actor'
), 'DO 0', 'ALTER TABLE ops_audit ADD INDEX ix_ops_audit_actor(actor_id,created_at,audit_id)');
PREPARE ops_upgrade FROM @ddl;
EXECUTE ops_upgrade;
DEALLOCATE PREPARE ops_upgrade;

CREATE TABLE IF NOT EXISTS asset_moderation (
    asset_id BIGINT NOT NULL PRIMARY KEY,
    blocked BOOLEAN NOT NULL DEFAULT FALSE,
    appeal_count TINYINT UNSIGNED NOT NULL DEFAULT 0,
    version BIGINT NOT NULL,
    public_reason VARCHAR(500),
    CHECK (appeal_count <= 1)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS asset_review_history (
    asset_id BIGINT NOT NULL,
    share_version BIGINT NOT NULL,
    decision VARCHAR(16) NOT NULL,
    reviewer_id VARCHAR(64) NOT NULL,
    public_reason VARCHAR(500),
    private_note VARCHAR(500) NOT NULL,
    reviewed_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (asset_id,share_version),
    CHECK (decision IN ('APPROVED','REJECTED','BLOCKED','UNBLOCKED','RESUBMITTED'))
) ENGINE=InnoDB;

-- Before appeals existed, the first submission was revision 1. Approved assets could
-- advance their share version again through publishing or withdrawal.
INSERT INTO asset_review_history(asset_id,share_version,decision,reviewer_id,public_reason,private_note,reviewed_at)
SELECT a.asset_id,1,a.audit_status,a.reviewed_by,NULL,COALESCE(a.review_note,''),a.reviewed_at
  FROM asset a
 WHERE a.share_version>=2 AND a.audit_status IN ('APPROVED','REJECTED')
   AND a.reviewed_at IS NOT NULL AND a.reviewed_by IS NOT NULL
   AND NOT EXISTS (SELECT 1 FROM asset_review_history h WHERE h.asset_id=a.asset_id)
ON DUPLICATE KEY UPDATE share_version=asset_review_history.share_version;

SET @ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.check_constraints WHERE constraint_schema=DATABASE()
     AND constraint_name='ck_post_decision' AND check_clause NOT LIKE '%UNBLOCKED%'
), 'ALTER TABLE post_review DROP CHECK ck_post_decision, ADD CONSTRAINT ck_post_review_action
       CHECK (decision IN (''APPROVED'',''REJECTED'',''BLOCKED'',''UNBLOCKED''))', 'DO 0');
PREPARE ops_upgrade FROM @ddl;
EXECUTE ops_upgrade;
DEALLOCATE PREPARE ops_upgrade;

SET @ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.columns
     WHERE table_schema=DATABASE() AND table_name='creation_task' AND column_name='terminal_at'
), 'DO 0', 'ALTER TABLE creation_task ADD COLUMN terminal_at DATETIME(3) NULL');
PREPARE ops_upgrade FROM @ddl;
EXECUTE ops_upgrade;
DEALLOCATE PREPARE ops_upgrade;

SET @ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.statistics
     WHERE table_schema=DATABASE() AND table_name='creation_task' AND index_name='ix_ops_accepted'
), 'DO 0', 'ALTER TABLE creation_task ADD INDEX ix_ops_accepted(created_at,model_id)');
PREPARE ops_upgrade FROM @ddl;
EXECUTE ops_upgrade;
DEALLOCATE PREPARE ops_upgrade;

SET @ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.statistics
     WHERE table_schema=DATABASE() AND table_name='creation_task' AND index_name='ix_ops_terminal'
), 'DO 0', 'ALTER TABLE creation_task ADD INDEX ix_ops_terminal(status,terminal_at,model_id)');
PREPARE ops_upgrade FROM @ddl;
EXECUTE ops_upgrade;
DEALLOCATE PREPARE ops_upgrade;

SET @ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.statistics
     WHERE table_schema=DATABASE() AND table_name='task_attempt' AND index_name='ix_ops_first_claim'
), 'DO 0', 'ALTER TABLE task_attempt ADD INDEX ix_ops_first_claim(attempt_no,created_at,provider_id,task_id)');
PREPARE ops_upgrade FROM @ddl;
EXECUTE ops_upgrade;
DEALLOCATE PREPARE ops_upgrade;

SET @ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.statistics
     WHERE table_schema=DATABASE() AND table_name='model_cost_ledger' AND index_name='ix_ops_budget'
), 'DO 0', 'ALTER TABLE model_cost_ledger ADD INDEX ix_ops_budget(budget_day,provider_id)');
PREPARE ops_upgrade FROM @ddl;
EXECUTE ops_upgrade;
DEALLOCATE PREPARE ops_upgrade;
