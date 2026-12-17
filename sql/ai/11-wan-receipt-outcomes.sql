USE ai_creation_db;

SET @upgrade = IF(EXISTS (
    SELECT 1 FROM information_schema.columns
     WHERE table_schema=DATABASE() AND table_name='wan_receipt' AND column_name='not_sent'
), 'DO 0', 'ALTER TABLE wan_receipt
    ADD COLUMN not_sent BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN retry_seconds INT,
    ADD CONSTRAINT ck_wan_receipt_not_sent CHECK (NOT not_sent OR
        (upstream_id IS NULL AND request_id IS NULL AND rejected=FALSE AND retry_seconds IS NULL)),
    ADD CONSTRAINT ck_wan_receipt_retry CHECK (retry_seconds IS NULL OR
        (retry_seconds>0 AND rejected=TRUE AND upstream_id IS NULL))');
PREPARE wan_receipt_upgrade FROM @upgrade;
EXECUTE wan_receipt_upgrade;
DEALLOCATE PREPARE wan_receipt_upgrade;
