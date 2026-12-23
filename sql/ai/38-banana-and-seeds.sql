-- Relax delivery blob size up to 10 MB for high-resolution Banana 3 PNG outputs,
-- and polish default studio model display naming.
SET NAMES utf8mb4;
USE ai_creation_db;

SET @old_delivery_chk = (
    SELECT CONSTRAINT_NAME FROM information_schema.CHECK_CONSTRAINTS
     WHERE CONSTRAINT_SCHEMA = 'ai_creation_db'
       AND CHECK_CLAUSE LIKE '%4194304%'
     LIMIT 1
);
SET @drop_delivery = IF(@old_delivery_chk IS NULL, 'DO 0', CONCAT('ALTER TABLE task_delivery DROP CHECK `', @old_delivery_chk, '`'));
PREPARE stmt1 FROM @drop_delivery;
EXECUTE stmt1;
DEALLOCATE PREPARE stmt1;

SET @has_new_delivery_chk = (
    SELECT COUNT(*) FROM information_schema.CHECK_CONSTRAINTS
     WHERE CONSTRAINT_SCHEMA = 'ai_creation_db'
       AND CHECK_CLAUSE LIKE '%10485760%'
);
SET @add_delivery = IF(@has_new_delivery_chk > 0, 'DO 0',
    'ALTER TABLE task_delivery ADD CONSTRAINT chk_task_delivery_size CHECK (OCTET_LENGTH(png) BETWEEN 1 AND 10485760 AND failures >= 0)'
);
PREPARE stmt2 FROM @add_delivery;
EXECUTE stmt2;
DEALLOCATE PREPARE stmt2;

UPDATE ai_model SET name = '灵绘 Studio · Banana 3 引擎' WHERE model_id = 301;
UPDATE ai_provider SET name = '灵绘 Banana 3 引擎' WHERE provider_id = 401;
