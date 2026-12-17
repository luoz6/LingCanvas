-- Apply to existing schemas before enabling purchase history or reconciliation scanning.
USE ai_campaign_db;
SET @columns = (SELECT GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX)
    FROM information_schema.STATISTICS
    WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='purchase_request' AND INDEX_NAME='ix_user_history');
SET @ddl = CASE
    WHEN @columns='user_id,created_at,purchase_no' THEN 'DO 0'
    WHEN @columns IS NULL THEN 'ALTER TABLE purchase_request ADD INDEX ix_user_history(user_id,created_at,purchase_no)'
    ELSE 'ALTER TABLE purchase_request DROP INDEX ix_user_history, ADD INDEX ix_user_history(user_id,created_at,purchase_no)'
END;
PREPARE upgrade_index FROM @ddl;
EXECUTE upgrade_index;
DEALLOCATE PREPARE upgrade_index;

USE ai_order_db;
SET @columns = (SELECT GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX)
    FROM information_schema.STATISTICS
    WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='orders' AND INDEX_NAME='ix_reconcile');
SET @ddl = CASE
    WHEN @columns='updated_at,order_no' THEN 'DO 0'
    WHEN @columns IS NULL THEN 'ALTER TABLE orders ADD INDEX ix_reconcile(updated_at,order_no)'
    ELSE 'ALTER TABLE orders DROP INDEX ix_reconcile, ADD INDEX ix_reconcile(updated_at,order_no)'
END;
PREPARE upgrade_index FROM @ddl;
EXECUTE upgrade_index;
DEALLOCATE PREPARE upgrade_index;

USE ai_pay_db;
SET @columns = (SELECT GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX)
    FROM information_schema.STATISTICS
    WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='payment' AND INDEX_NAME='ix_reconcile');
SET @ddl = CASE
    WHEN @columns='updated_at,order_no' THEN 'DO 0'
    WHEN @columns IS NULL THEN 'ALTER TABLE payment ADD INDEX ix_reconcile(updated_at,order_no)'
    ELSE 'ALTER TABLE payment DROP INDEX ix_reconcile, ADD INDEX ix_reconcile(updated_at,order_no)'
END;
PREPARE upgrade_index FROM @ddl;
EXECUTE upgrade_index;
DEALLOCATE PREPARE upgrade_index;
