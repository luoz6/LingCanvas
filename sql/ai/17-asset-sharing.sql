USE ai_creation_db;

SET @upgrade=IF(EXISTS (
    SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE()
       AND table_name='asset' AND column_name='share_version'
), 'DO 0', 'ALTER TABLE asset
    ADD COLUMN share_version BIGINT NOT NULL DEFAULT 0,
    ADD COLUMN share_token CHAR(36) CHARACTER SET ascii COLLATE ascii_bin,
    ADD COLUMN submitted_at DATETIME(3),
    ADD COLUMN reviewed_at DATETIME(3),
    ADD COLUMN reviewed_by VARCHAR(64),
    ADD COLUMN review_note VARCHAR(500),
    ADD UNIQUE KEY uk_share_token (share_token),
    ADD KEY ix_asset_review (audit_status, submitted_at, asset_id),
    ADD CONSTRAINT ck_asset_share_visibility CHECK (share_token IS NULL OR visibility = ''PUBLIC'')');
PREPARE asset_sharing_upgrade FROM @upgrade;
EXECUTE asset_sharing_upgrade;
DEALLOCATE PREPARE asset_sharing_upgrade;
