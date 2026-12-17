-- MySQL 8.0.16+ / InnoDB. Use UTC for all timestamps.
CREATE DATABASE IF NOT EXISTS ai_creation_db CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin;
USE ai_creation_db;

CREATE TABLE IF NOT EXISTS ai_model (
    model_id BIGINT NOT NULL PRIMARY KEY,
    name VARCHAR(128) NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'DRAFT',
    current_pricing_version BIGINT NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS ai_model_pricing (
    model_id BIGINT NOT NULL,
    pricing_version BIGINT NOT NULL,
    cost_credits BIGINT NOT NULL,
    effective_at DATETIME(3) NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (model_id, pricing_version),
    CHECK (cost_credits > 0)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS ai_provider (
    provider_id BIGINT NOT NULL PRIMARY KEY,
    name VARCHAR(128) NOT NULL,
    status VARCHAR(16) NOT NULL,
    concurrency_limit INT NOT NULL,
    safety_window_ms BIGINT,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    CHECK (concurrency_limit >= 0 AND (safety_window_ms IS NULL OR safety_window_ms > 0))
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS ai_model_route (
    model_id BIGINT NOT NULL,
    provider_id BIGINT NOT NULL,
    upstream_model VARCHAR(128) NOT NULL,
    priority INT NOT NULL,
    status VARCHAR(16) NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (model_id, provider_id),
    KEY ix_route (model_id, status, priority)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS credit_account (
    user_id BIGINT NOT NULL PRIMARY KEY,
    available BIGINT NOT NULL DEFAULT 0,
    frozen BIGINT NOT NULL DEFAULT 0,
    granted BIGINT NOT NULL DEFAULT 0,
    consumed BIGINT NOT NULL DEFAULT 0,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    CHECK (available >= 0 AND frozen >= 0 AND consumed >= 0),
    CHECK (granted = available + frozen + consumed)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS credit_ledger (
    ledger_id BIGINT NOT NULL PRIMARY KEY,
    user_id BIGINT NOT NULL,
    biz_type VARCHAR(16) NOT NULL,
    biz_id BIGINT NOT NULL,
    action VARCHAR(16) NOT NULL,
    delta_available BIGINT NOT NULL,
    delta_frozen BIGINT NOT NULL,
    delta_consumed BIGINT NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    UNIQUE KEY uk_action (biz_type, biz_id, action),
    KEY ix_history (user_id, created_at, ledger_id),
    CHECK ((biz_type = 'ORDER' AND action = 'GRANT' AND delta_available > 0 AND delta_frozen = 0 AND delta_consumed = 0)
        OR (biz_type = 'TASK' AND action = 'FREEZE' AND delta_frozen > 0 AND delta_available = -delta_frozen AND delta_consumed = 0)
        OR (biz_type = 'TASK' AND action = 'CONSUME' AND delta_consumed > 0 AND delta_frozen = -delta_consumed AND delta_available = 0)
        OR (biz_type = 'TASK' AND action = 'RELEASE' AND delta_available > 0 AND delta_frozen = -delta_available AND delta_consumed = 0))
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS creation_task (
    task_id BIGINT NOT NULL PRIMARY KEY,
    user_id BIGINT NOT NULL,
    request_id VARCHAR(96) NOT NULL,
    payload_hash BINARY(32) NOT NULL,
    model_id BIGINT NOT NULL,
    pricing_version BIGINT NOT NULL,
    params JSON NOT NULL,
    cost_credits BIGINT NOT NULL,
    status VARCHAR(24) NOT NULL DEFAULT 'QUEUED',
    current_attempt_id BIGINT,
    next_run_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    worker_id VARCHAR(96),
    lease_version BIGINT NOT NULL DEFAULT 0,
    lease_until DATETIME(3),
    heartbeat_at DATETIME(3),
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    UNIQUE KEY uk_task_request (user_id, request_id),
    KEY ix_dispatch (status, next_run_at, task_id),
    KEY ix_lease (status, lease_until, task_id),
    CHECK (cost_credits > 0),
    CHECK (status IN ('QUEUED','SUBMITTING','RUNNING','UNKNOWN','DELIVERING','SUCCEEDED','FAILED','CANCELLED'))
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS task_attempt (
    attempt_id BIGINT NOT NULL PRIMARY KEY,
    task_id BIGINT NOT NULL,
    attempt_no INT NOT NULL,
    provider_id BIGINT NOT NULL,
    upstream_task_id VARCHAR(256),
    status VARCHAR(24) NOT NULL,
    next_check_at DATETIME(3),
    check_round INT NOT NULL DEFAULT 0,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    UNIQUE KEY uk_attempt (task_id, attempt_no),
    UNIQUE KEY uk_upstream (provider_id, upstream_task_id),
    KEY ix_check (status, next_check_at, attempt_id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS provider_slot (
    provider_id BIGINT NOT NULL,
    slot_no INT NOT NULL,
    task_id BIGINT,
    attempt_id BIGINT,
    status VARCHAR(16) NOT NULL DEFAULT 'FREE',
    occupied_at DATETIME(3),
    isolated_until DATETIME(3),
    version BIGINT NOT NULL DEFAULT 0,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (provider_id, slot_no),
    UNIQUE KEY uk_attempt (attempt_id),
    KEY ix_isolation (status, isolated_until, provider_id, slot_no),
    CHECK ((status = 'FREE' AND task_id IS NULL AND attempt_id IS NULL AND occupied_at IS NULL)
        OR (status IN ('OCCUPIED','ISOLATED') AND task_id IS NOT NULL AND attempt_id IS NOT NULL AND occupied_at IS NOT NULL)),
    CHECK ((status = 'ISOLATED') = (isolated_until IS NOT NULL))
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS budget_daily (
    scope_type VARCHAR(16) NOT NULL,
    scope_id BIGINT NOT NULL,
    biz_day DATE NOT NULL,
    limit_value BIGINT NOT NULL,
    reserved_value BIGINT NOT NULL DEFAULT 0,
    used_value BIGINT NOT NULL DEFAULT 0,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (scope_type, scope_id, biz_day),
    CHECK (scope_type IN ('USER','PROVIDER','PLATFORM')),
    CHECK (limit_value >= 0 AND reserved_value >= 0 AND used_value >= 0)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS model_cost_ledger (
    attempt_id BIGINT NOT NULL PRIMARY KEY,
    provider_id BIGINT NOT NULL,
    budget_day DATE NOT NULL,
    estimated_cost BIGINT NOT NULL,
    actual_cost BIGINT,
    status VARCHAR(24) NOT NULL,
    provider_bill_id VARCHAR(192),
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    KEY ix_bill (provider_id, provider_bill_id),
    KEY ix_review (status, budget_day, attempt_id),
    CHECK (estimated_cost >= 0 AND (actual_cost IS NULL OR actual_cost >= 0))
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS asset (
    asset_id BIGINT NOT NULL PRIMARY KEY,
    task_id BIGINT NOT NULL,
    attempt_id BIGINT NOT NULL,
    owner_id BIGINT NOT NULL,
    image_index INT NOT NULL,
    object_key VARCHAR(512) NOT NULL,
    digest BINARY(32) NOT NULL,
    visibility VARCHAR(16) NOT NULL DEFAULT 'PRIVATE',
    audit_status VARCHAR(16) NOT NULL DEFAULT 'UNREVIEWED',
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    UNIQUE KEY uk_output (task_id, image_index),
    UNIQUE KEY uk_object (object_key),
    KEY ix_owner (owner_id, created_at, asset_id),
    CHECK (visibility = 'PRIVATE' OR (visibility = 'PUBLIC' AND audit_status = 'APPROVED'))
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS outbox_event (
    event_id CHAR(36) NOT NULL PRIMARY KEY,
    topic VARCHAR(128) NOT NULL,
    biz_id VARCHAR(128) NOT NULL,
    payload JSON NOT NULL,
    deliver_at DATETIME(3),
    state VARCHAR(16) NOT NULL DEFAULT 'PENDING',
    next_send_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    owner VARCHAR(96),
    lease_version BIGINT NOT NULL DEFAULT 0,
    lease_until DATETIME(3),
    attempts INT NOT NULL DEFAULT 0,
    last_error VARCHAR(500),
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    KEY ix_ready (state, next_send_at, event_id),
    KEY ix_lease (state, lease_until, event_id),
    KEY ix_lookup (topic, biz_id),
    CHECK (state IN ('PENDING','SENDING','SENT','FAILED'))
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS consumed_event (
    consumer_group VARCHAR(128) NOT NULL,
    event_id CHAR(36) NOT NULL,
    processed_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (consumer_group, event_id)
) ENGINE=InnoDB;
