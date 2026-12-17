USE ai_creation_db;

CREATE TABLE IF NOT EXISTS reconcile_case (
    case_id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    kind VARCHAR(24) NOT NULL,
    biz_type VARCHAR(16) NOT NULL,
    biz_id VARCHAR(128) NOT NULL,
    status VARCHAR(16) NOT NULL,
    version BIGINT NOT NULL DEFAULT 1,
    evidence JSON NOT NULL,
    is_visible BOOLEAN NOT NULL DEFAULT TRUE,
    manually_escalated BOOLEAN NOT NULL DEFAULT FALSE,
    healthy_since DATETIME(3),
    last_checked_at DATETIME(3),
    next_check_at DATETIME(3),
    lease_token CHAR(36),
    lease_until DATETIME(3),
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    UNIQUE KEY uk_reconcile_biz(kind,biz_type,biz_id),
    KEY ix_reconcile_due(next_check_at,case_id),
    KEY ix_reconcile_history(created_at,case_id),
    CHECK (status IN ('OPEN','CHECKING','RESOLVED','MANUAL'))
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS reconcile_history (
    history_id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    case_id BIGINT NOT NULL,
    version BIGINT NOT NULL,
    status VARCHAR(16) NOT NULL,
    evidence JSON NOT NULL,
    checked_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    UNIQUE KEY uk_reconcile_history(case_id,version)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS reconcile_checkpoint (
    source VARCHAR(32) NOT NULL PRIMARY KEY,
    watermark DATETIME(3),
    scan_until DATETIME(3),
    cursor_at DATETIME(3),
    cursor_id VARCHAR(128),
    lease_token CHAR(36),
    lease_until DATETIME(3),
    next_run_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
) ENGINE=InnoDB;
