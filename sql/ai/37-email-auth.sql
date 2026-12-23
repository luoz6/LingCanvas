-- Idempotent migration for email OTP registration and welcome credits.
SET NAMES utf8mb4;

USE ai_local_auth;
ALTER TABLE d_user MODIFY COLUMN mobile VARCHAR(512) NULL;

USE ai_creation_db;
SET @old_chk = (
    SELECT CONSTRAINT_NAME FROM information_schema.CHECK_CONSTRAINTS
     WHERE CONSTRAINT_SCHEMA = 'ai_creation_db'
       AND CHECK_CLAUSE LIKE '%ORDER%' AND CHECK_CLAUSE LIKE '%FREEZE%'
       AND CHECK_CLAUSE NOT LIKE '%WELCOME%'
     LIMIT 1
);
SET @drop_sql = IF(@old_chk IS NULL, 'DO 0', CONCAT('ALTER TABLE credit_ledger DROP CHECK `', @old_chk, '`'));
PREPARE drop_stmt FROM @drop_sql;
EXECUTE drop_stmt;
DEALLOCATE PREPARE drop_stmt;

SET @has_welcome_chk = (
    SELECT COUNT(*) FROM information_schema.CHECK_CONSTRAINTS
     WHERE CONSTRAINT_SCHEMA = 'ai_creation_db'
       AND CHECK_CLAUSE LIKE '%WELCOME%'
);
SET @add_sql = IF(@has_welcome_chk > 0, 'DO 0',
    'ALTER TABLE credit_ledger ADD CONSTRAINT chk_credit_ledger_action CHECK ((biz_type IN (''ORDER'',''WELCOME'') AND action = ''GRANT'' AND delta_available > 0 AND delta_frozen = 0 AND delta_consumed = 0) OR (biz_type = ''TASK'' AND action = ''FREEZE'' AND delta_frozen > 0 AND delta_available = -delta_frozen AND delta_consumed = 0) OR (biz_type = ''TASK'' AND action = ''CONSUME'' AND delta_consumed > 0 AND delta_frozen = -delta_consumed AND delta_available = 0) OR (biz_type = ''TASK'' AND action = ''RELEASE'' AND delta_available > 0 AND delta_frozen = -delta_available AND delta_consumed = 0))'
);
PREPARE add_stmt FROM @add_sql;
EXECUTE add_stmt;
DEALLOCATE PREPARE add_stmt;
