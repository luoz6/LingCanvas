USE ai_campaign_db;

CREATE TABLE IF NOT EXISTS campaign_stock_flow (
    flow_id BIGINT NOT NULL PRIMARY KEY,
    campaign_id BIGINT NOT NULL,
    reservation_id BIGINT NOT NULL,
    operation VARCHAR(8) NOT NULL,
    delta TINYINT NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    UNIQUE KEY uk_stock_operation(reservation_id,operation),
    KEY ix_stock_campaign(campaign_id,created_at,flow_id),
    CHECK ((operation='RESERVE' AND delta=-1) OR (operation='SELL' AND delta=0)
        OR (operation='RELEASE' AND delta=1))
) ENGINE=InnoDB;

SET @stock_upgrade=IF(EXISTS(SELECT 1 FROM information_schema.STATISTICS WHERE TABLE_SCHEMA=DATABASE()
     AND TABLE_NAME='campaign_intent' AND INDEX_NAME='ix_intent_rejection'),'DO 0',
     'ALTER TABLE campaign_intent ADD INDEX ix_intent_rejection(campaign_id,epoch,state,reason)');
PREPARE stock_upgrade FROM @stock_upgrade;
EXECUTE stock_upgrade;
DEALLOCATE PREPARE stock_upgrade;
