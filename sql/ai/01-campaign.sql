-- MySQL 8.0.16+ / InnoDB. Use UTC for all timestamps.
CREATE DATABASE IF NOT EXISTS ai_campaign_db CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin;
USE ai_campaign_db;

CREATE TABLE IF NOT EXISTS ai_application (
    app_id BIGINT NOT NULL PRIMARY KEY,
    title VARCHAR(120) NOT NULL,
    cover VARCHAR(512),
    description TEXT,
    status VARCHAR(16) NOT NULL DEFAULT 'DRAFT',
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS application_model (
    app_id BIGINT NOT NULL,
    model_id BIGINT NOT NULL,
    display_order INT NOT NULL DEFAULT 0,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (app_id, model_id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS credit_package (
    package_id BIGINT NOT NULL PRIMARY KEY,
    version BIGINT NOT NULL DEFAULT 1,
    price_fen BIGINT NOT NULL,
    credits BIGINT NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'DRAFT',
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    CHECK (price_fen > 0 AND credits > 0)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS purchase_request (
    purchase_no BIGINT NOT NULL PRIMARY KEY,
    user_id BIGINT NOT NULL,
    request_id VARCHAR(96) NOT NULL,
    payload_hash BINARY(32) NOT NULL,
    order_type VARCHAR(16) NOT NULL,
    package_id BIGINT NOT NULL,
    snapshot JSON NOT NULL,
    reservation_id BIGINT,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    UNIQUE KEY uk_user_request (user_id, request_id),
    UNIQUE KEY uk_reservation (reservation_id),
    KEY ix_created (created_at, purchase_no),
    CHECK ((order_type = 'NORMAL' AND reservation_id IS NULL) OR (order_type = 'SECKILL' AND reservation_id IS NOT NULL))
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS campaign (
    campaign_id BIGINT NOT NULL PRIMARY KEY,
    package_id BIGINT NOT NULL,
    package_version BIGINT NOT NULL,
    start_at DATETIME(3) NOT NULL,
    end_at DATETIME(3) NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'DRAFT',
    price_fen BIGINT NOT NULL,
    total INT NOT NULL,
    available INT NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    KEY ix_window (status, start_at, end_at),
    CHECK (end_at > start_at AND price_fen > 0),
    CHECK (total > 0 AND available BETWEEN 0 AND total)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS campaign_user_quota (
    campaign_id BIGINT NOT NULL,
    user_id BIGINT NOT NULL,
    reservation_id BIGINT NOT NULL,
    status VARCHAR(16) NOT NULL,
    version BIGINT NOT NULL DEFAULT 0,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (campaign_id, user_id),
    UNIQUE KEY uk_current_reservation (reservation_id),
    CHECK (status IN ('RESERVED','SOLD','RELEASED'))
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS campaign_reservation (
    reservation_id BIGINT NOT NULL PRIMARY KEY,
    purchase_no BIGINT NOT NULL,
    campaign_id BIGINT NOT NULL,
    user_id BIGINT NOT NULL,
    status VARCHAR(16) NOT NULL,
    released_at DATETIME(3),
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    UNIQUE KEY uk_purchase (purchase_no),
    KEY ix_pending (status, created_at, reservation_id),
    KEY ix_history (campaign_id, user_id, created_at),
    CHECK (status IN ('RESERVED','SOLD','RELEASED')),
    CHECK ((status = 'RELEASED') = (released_at IS NOT NULL))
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
