USE ai_creation_db;

SET @upgrade=IF(EXISTS (
    SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE()
       AND table_name='creation_task' AND column_name='dispatch_arrival'
), 'DO 0', 'ALTER TABLE creation_task
    ADD COLUMN dispatch_arrival BIGINT NOT NULL DEFAULT 0,
    ADD CONSTRAINT ck_creation_dispatch_arrival CHECK (dispatch_arrival>=0),
    ADD INDEX ix_dispatch_user(user_id,status,next_run_at,task_id)');
PREPARE dispatch_admission_upgrade FROM @upgrade;
EXECUTE dispatch_admission_upgrade;
DEALLOCATE PREPARE dispatch_admission_upgrade;
