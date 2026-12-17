USE ai_campaign_db;
SET @upgrade=IF(EXISTS (
    SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE()
       AND table_name='campaign_reservation' AND column_name='create_replay_count'
), 'DO 0', 'ALTER TABLE campaign_reservation
    ADD COLUMN create_replay_count INT UNSIGNED NOT NULL DEFAULT 0');
PREPARE reservation_replay_upgrade FROM @upgrade;
EXECUTE reservation_replay_upgrade;
DEALLOCATE PREPARE reservation_replay_upgrade;

SET @upgrade=IF(EXISTS (
    SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE()
       AND table_name='campaign_reservation' AND column_name='unverified_order_no'
), 'DO 0', 'ALTER TABLE campaign_reservation ADD COLUMN unverified_order_no BIGINT');
PREPARE reservation_hint_upgrade FROM @upgrade;
EXECUTE reservation_hint_upgrade;
DEALLOCATE PREPARE reservation_hint_upgrade;
