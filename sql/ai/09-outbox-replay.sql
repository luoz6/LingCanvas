-- A manual replay and its audit row share the producer's transaction.
CREATE TABLE IF NOT EXISTS ai_campaign_db.outbox_replay (
    event_id CHAR(36) NOT NULL,
    lease_version BIGINT NOT NULL,
    topic VARCHAR(128) NOT NULL,
    biz_id VARCHAR(128) NOT NULL,
    previous_state VARCHAR(16) NOT NULL,
    attempts INT NOT NULL,
    last_error VARCHAR(500),
    consumer_group VARCHAR(128),
    dlq_offset_id VARCHAR(80),
    operator_name VARCHAR(96) NOT NULL,
    reason VARCHAR(500) NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (event_id,lease_version),
    UNIQUE KEY uk_dead_letter (consumer_group,dlq_offset_id),
    KEY ix_business (topic,biz_id),
    CHECK ((previous_state='FAILED' AND dlq_offset_id IS NULL)
        OR (previous_state='SENT' AND consumer_group IS NOT NULL AND dlq_offset_id IS NOT NULL))
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS ai_order_db.outbox_replay LIKE ai_campaign_db.outbox_replay;
CREATE TABLE IF NOT EXISTS ai_pay_db.outbox_replay LIKE ai_campaign_db.outbox_replay;
CREATE TABLE IF NOT EXISTS ai_creation_db.outbox_replay LIKE ai_campaign_db.outbox_replay;
