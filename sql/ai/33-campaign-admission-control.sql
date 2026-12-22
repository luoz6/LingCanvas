USE ai_campaign_db;

CREATE TABLE IF NOT EXISTS campaign_admission_control (
    campaign_id BIGINT NOT NULL PRIMARY KEY,
    epoch BIGINT NOT NULL,
    queued INT NOT NULL DEFAULT 0,
    divisor TINYINT NOT NULL DEFAULT 1,
    healthy_windows TINYINT NOT NULL DEFAULT 0,
    sampled_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    CHECK (queued>=0 AND divisor IN (0,1,2,4) AND healthy_windows BETWEEN 0 AND 2)
) ENGINE=InnoDB;

INSERT INTO campaign_admission_control(campaign_id,epoch,queued)
SELECT c.campaign_id,c.epoch,
       (SELECT COUNT(*) FROM campaign_intent i WHERE i.campaign_id=c.campaign_id AND i.epoch=c.epoch AND i.state='QUEUED')
  FROM campaign_runtime c WHERE c.mode='REDIS_MQ'
ON DUPLICATE KEY UPDATE campaign_admission_control.campaign_id=campaign_admission_control.campaign_id;

SET @admission_upgrade=IF(EXISTS(SELECT 1 FROM information_schema.STATISTICS WHERE TABLE_SCHEMA=DATABASE()
    AND TABLE_NAME='campaign_reservation' AND INDEX_NAME='ix_unlinked_campaign_order'),'DO 0',
    'ALTER TABLE campaign_reservation ADD INDEX ix_unlinked_campaign_order(campaign_id,status,order_no,created_at)');
PREPARE admission_upgrade FROM @admission_upgrade;
EXECUTE admission_upgrade;
DEALLOCATE PREPARE admission_upgrade;
