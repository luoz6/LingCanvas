-- V9.2 Stage B05: Durable quarantine and replay lifecycle for campaign confirmation exceptions.
-- Idempotent migration: safe on empty DB, existing DB, rolling upgrade, and safe rollback.
USE ai_campaign_db;

CREATE TABLE IF NOT EXISTS campaign_confirmation_exception (
    exception_id BIGINT NOT NULL PRIMARY KEY,
    consumer_group VARCHAR(128) NOT NULL,
    identity_key VARCHAR(160) NOT NULL,
    verified_event_id CHAR(36) NULL,
    message_id VARCHAR(128) NULL,
    payload_sha256 CHAR(64) NULL,
    campaign_id BIGINT NULL,
    purchase_no BIGINT NULL,
    reservation_id BIGINT NULL,
    epoch BIGINT NULL,
    error_code VARCHAR(64) NOT NULL,
    detail_summary VARCHAR(500) NULL,
    status VARCHAR(24) NOT NULL DEFAULT 'OPEN',
    owner VARCHAR(96) NULL,
    audit_ref VARCHAR(128) NULL,
    occurrences INT NOT NULL DEFAULT 1,
    first_seen_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    last_seen_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    handled_at DATETIME(3) NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    UNIQUE KEY uk_confirm_exc_identity (consumer_group, identity_key),
    KEY ix_confirm_exc_status (consumer_group, status, last_seen_at),
    KEY ix_confirm_exc_biz (campaign_id, purchase_no, reservation_id),
    KEY ix_confirm_exc_event (verified_event_id),
    CHECK (status IN ('OPEN', 'ISOLATED', 'REPLAY_PENDING', 'RESOLVED')),
    CHECK (occurrences >= 1),
    CHECK (
        (identity_key LIKE 'event:%' AND verified_event_id IS NOT NULL AND identity_key = CONCAT('event:', verified_event_id))
        OR (identity_key LIKE 'message:%' AND verified_event_id IS NULL)
    ),
    CHECK (status <> 'ISOLATED' OR (owner IS NOT NULL AND owner <> '' AND audit_ref IS NOT NULL AND audit_ref <> '')),
    CHECK (status <> 'RESOLVED' OR handled_at IS NOT NULL)
) ENGINE=InnoDB;
