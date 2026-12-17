-- MySQL 8.0.16+ / InnoDB. Use UTC for all timestamps.
CREATE DATABASE IF NOT EXISTS ai_pay_db CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin;
USE ai_pay_db;

CREATE TABLE IF NOT EXISTS payment (
    order_no BIGINT NOT NULL PRIMARY KEY,
    payment_no BIGINT,
    channel VARCHAR(32),
    channel_trade_no VARCHAR(128),
    amount_fen BIGINT NOT NULL,
    expire_at DATETIME(3) NOT NULL,
    status VARCHAR(16) NOT NULL,
    next_check_at DATETIME(3),
    closed_at DATETIME(3),
    version BIGINT NOT NULL DEFAULT 0,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    UNIQUE KEY uk_payment (payment_no),
    UNIQUE KEY uk_trade (channel, channel_trade_no),
    KEY ix_check (status, next_check_at, order_no),
    CHECK (amount_fen > 0),
    CHECK (status IN ('INIT','PAYING','UNKNOWN','CLOSING','PAID','CLOSED')),
    CHECK (status = 'CLOSED' OR (payment_no IS NOT NULL AND channel IS NOT NULL)),
    CHECK (channel IS NULL OR channel <> ''),
    CHECK (channel_trade_no IS NULL OR (channel_trade_no <> '' AND channel IS NOT NULL)),
    CHECK (status <> 'PAID' OR channel_trade_no IS NOT NULL),
    CHECK ((status = 'CLOSED') = (closed_at IS NOT NULL))
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS payment_exception (
    exception_id BIGINT NOT NULL PRIMARY KEY,
    order_no BIGINT NOT NULL,
    channel VARCHAR(32) NOT NULL,
    channel_trade_no VARCHAR(128) NOT NULL,
    reason VARCHAR(64) NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'OPEN',
    resolved_at DATETIME(3),
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    UNIQUE KEY uk_exception (channel, channel_trade_no, reason),
    KEY ix_pending (status, created_at, exception_id)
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
