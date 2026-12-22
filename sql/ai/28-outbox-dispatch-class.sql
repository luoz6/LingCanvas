-- Indexed virtual classification also covers historical rows and direct SQL writers.
USE ai_campaign_db;
DROP PROCEDURE IF EXISTS upgrade_outbox_dispatch_class;
DELIMITER //
CREATE PROCEDURE upgrade_outbox_dispatch_class(IN schema_name VARCHAR(64))
BEGIN
    IF NOT EXISTS (SELECT 1 FROM information_schema.COLUMNS
        WHERE TABLE_SCHEMA=schema_name AND TABLE_NAME='outbox_event' AND COLUMN_NAME='dispatch_class') THEN
        SET @outbox_ddl=CONCAT('ALTER TABLE ',schema_name,'.outbox_event ADD COLUMN dispatch_class VARCHAR(8) ',
            'GENERATED ALWAYS AS (CASE WHEN topic IN (''ai-campaign-confirm'',''ai-order-create'',''ai-order-create-probe'') ',
            'THEN ''PURCHASE'' ELSE ''CORE'' END) VIRTUAL');
        PREPARE outbox_upgrade FROM @outbox_ddl;
        EXECUTE outbox_upgrade;
        DEALLOCATE PREPARE outbox_upgrade;
    END IF;
    IF NOT EXISTS (SELECT 1 FROM information_schema.STATISTICS
        WHERE TABLE_SCHEMA=schema_name AND TABLE_NAME='outbox_event' AND INDEX_NAME='ix_class_ready') THEN
        SET @outbox_ddl=CONCAT('ALTER TABLE ',schema_name,
            '.outbox_event ADD INDEX ix_class_ready(dispatch_class,state,next_send_at,event_id)');
        PREPARE outbox_upgrade FROM @outbox_ddl;
        EXECUTE outbox_upgrade;
        DEALLOCATE PREPARE outbox_upgrade;
    END IF;
    IF NOT EXISTS (SELECT 1 FROM information_schema.STATISTICS
        WHERE TABLE_SCHEMA=schema_name AND TABLE_NAME='outbox_event' AND INDEX_NAME='ix_class_lease') THEN
        SET @outbox_ddl=CONCAT('ALTER TABLE ',schema_name,
            '.outbox_event ADD INDEX ix_class_lease(dispatch_class,state,lease_until,event_id)');
        PREPARE outbox_upgrade FROM @outbox_ddl;
        EXECUTE outbox_upgrade;
        DEALLOCATE PREPARE outbox_upgrade;
    END IF;
END//
DELIMITER ;
CALL upgrade_outbox_dispatch_class('ai_campaign_db');
CALL upgrade_outbox_dispatch_class('ai_order_db');
CALL upgrade_outbox_dispatch_class('ai_pay_db');
CALL upgrade_outbox_dispatch_class('ai_creation_db');
DROP PROCEDURE upgrade_outbox_dispatch_class;
