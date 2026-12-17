-- MySQL 8.0.16+ / InnoDB. Use UTC for all timestamps.
CREATE DATABASE IF NOT EXISTS ai_order_db CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin;
USE ai_order_db;

CREATE TABLE IF NOT EXISTS orders (
    order_no BIGINT NOT NULL PRIMARY KEY,
    purchase_no BIGINT NOT NULL,
    user_id BIGINT NOT NULL,
    order_type VARCHAR(16) NOT NULL,
    reservation_id BIGINT,
    snapshot JSON NOT NULL,
    amount_fen BIGINT NOT NULL,
    credits BIGINT NOT NULL,
    status VARCHAR(24) NOT NULL,
    fulfillment_status VARCHAR(16) NOT NULL DEFAULT 'NONE',
    expire_at DATETIME(3),
    paid_at DATETIME(3),
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    UNIQUE KEY uk_purchase (purchase_no),
    UNIQUE KEY uk_reservation (reservation_id),
    KEY ix_expire (status, expire_at, order_no),
    KEY ix_grant (fulfillment_status, paid_at, order_no),
    KEY ix_user (user_id, created_at, order_no),
    CHECK ((order_type = 'NORMAL' AND reservation_id IS NULL) OR (order_type = 'SECKILL' AND reservation_id IS NOT NULL)),
    CHECK (amount_fen > 0 AND credits > 0),
    CHECK (status IN ('PENDING_PAYMENT','CLOSING','PAID','CLOSED')),
    CHECK (expire_at IS NOT NULL OR status = 'CLOSED'),
    CHECK ((status = 'PAID' AND paid_at IS NOT NULL AND fulfillment_status IN ('PENDING','GRANTED')) OR (status <> 'PAID' AND paid_at IS NULL AND fulfillment_status = 'NONE'))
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
