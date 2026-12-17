USE ai_creation_db;

CREATE TABLE IF NOT EXISTS wan_concurrency (
    provider_id BIGINT NOT NULL PRIMARY KEY,
    current_limit INT NOT NULL DEFAULT 1,
    success_count INT NOT NULL DEFAULT 0,
    throttle_epoch BIGINT NOT NULL DEFAULT 0,
    cooldown_until DATETIME(3),
    CHECK (current_limit>0 AND success_count>=0 AND throttle_epoch>=0)
) ENGINE=InnoDB;

INSERT INTO wan_concurrency(provider_id) VALUES (402)
ON DUPLICATE KEY UPDATE provider_id=provider_id;

SET @upgrade=IF(EXISTS (
    SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE()
       AND table_name='wan_submission' AND column_name='throttle_epoch'
), 'DO 0', 'ALTER TABLE wan_submission ADD COLUMN throttle_epoch BIGINT');
PREPARE wan_concurrency_upgrade FROM @upgrade;
EXECUTE wan_concurrency_upgrade;
DEALLOCATE PREPARE wan_concurrency_upgrade;
