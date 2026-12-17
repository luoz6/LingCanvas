USE ai_creation_db;

CREATE TABLE IF NOT EXISTS community_post (
    post_id BIGINT PRIMARY KEY,
    asset_id BIGINT NOT NULL,
    author_id BIGINT NOT NULL,
    revision BIGINT NOT NULL DEFAULT 1,
    share_version BIGINT NOT NULL,
    title VARCHAR(40) NOT NULL,
    category VARCHAR(16) NOT NULL,
    alias VARCHAR(40) NOT NULL,
    status VARCHAR(16) NOT NULL,
    allow_remix BOOLEAN NOT NULL DEFAULT FALSE,
    recipe_json JSON,
    public_reason VARCHAR(500),
    submitted_at DATETIME(3),
    published_at DATETIME(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    UNIQUE KEY uk_post_asset (asset_id),
    KEY ix_post_new (status,published_at,post_id),
    KEY ix_post_category (status,category,published_at,post_id),
    KEY ix_post_review (status,submitted_at,post_id),
    CONSTRAINT ck_post_state CHECK (status IN ('PENDING','LIVE','REJECTED','HIDDEN','BLOCKED')),
    CONSTRAINT ck_post_category CHECK (category IN ('ILLUSTRATION','PRODUCT')),
    CONSTRAINT ck_post_recipe CHECK (NOT allow_remix OR recipe_json IS NOT NULL)
) ENGINE=InnoDB;

SET @community_revision_default = IF(EXISTS(
    SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE()
     AND table_name='community_post' AND column_name='revision' AND column_default='0'
), 'ALTER TABLE community_post ALTER COLUMN revision SET DEFAULT 1', 'DO 0');
PREPARE community_migration FROM @community_revision_default;
EXECUTE community_migration;
DEALLOCATE PREPARE community_migration;
UPDATE community_post SET revision=1 WHERE revision=0;

CREATE TABLE IF NOT EXISTS post_tag (
    post_id BIGINT NOT NULL,
    tag VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    PRIMARY KEY (post_id,tag),
    KEY ix_tag_post (tag,post_id),
    CONSTRAINT fk_tag_post FOREIGN KEY (post_id) REFERENCES community_post(post_id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS post_review (
    post_id BIGINT NOT NULL,
    revision BIGINT NOT NULL,
    snapshot_digest BINARY(32) NOT NULL,
    decision VARCHAR(16) NOT NULL,
    reviewer_id VARCHAR(64) NOT NULL,
    public_reason VARCHAR(500) NOT NULL,
    private_note VARCHAR(1000) NOT NULL,
    reviewed_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (post_id,revision),
    CONSTRAINT fk_review_post FOREIGN KEY (post_id) REFERENCES community_post(post_id),
    CONSTRAINT ck_post_decision CHECK (decision IN ('APPROVED','REJECTED'))
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS post_like (
    post_id BIGINT NOT NULL,
    user_id BIGINT NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (post_id,user_id),
    KEY ix_post_like_recent (created_at,post_id,user_id),
    CONSTRAINT fk_like_post FOREIGN KEY (post_id) REFERENCES community_post(post_id)
) ENGINE=InnoDB;

SET @community_favorite_index = IF(EXISTS(
    SELECT 1 FROM information_schema.statistics WHERE table_schema=DATABASE()
     AND table_name='asset_favorite' AND index_name='ix_favorite_recent'
), 'DO 0', 'ALTER TABLE asset_favorite ADD INDEX ix_favorite_recent (created_at,asset_id,user_id)');
PREPARE community_migration FROM @community_favorite_index;
EXECUTE community_migration;
DEALLOCATE PREPARE community_migration;

SET @community_task_source = IF(EXISTS(
    SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE()
     AND table_name='creation_task' AND column_name='source_post_id'
), 'DO 0', 'ALTER TABLE creation_task ADD COLUMN source_post_id BIGINT NULL, ADD COLUMN source_revision BIGINT NULL,
    ADD CONSTRAINT ck_creation_community_source CHECK (
        (source_post_id IS NULL AND source_revision IS NULL) OR
        (source_post_id IS NOT NULL AND source_revision IS NOT NULL AND source_task_id IS NULL)
    )');
PREPARE community_migration FROM @community_task_source;
EXECUTE community_migration;
DEALLOCATE PREPARE community_migration;

CREATE TABLE IF NOT EXISTS asset_thumbnail (
    asset_id BIGINT PRIMARY KEY,
    digest BINARY(32),
    object_key VARCHAR(512),
    status VARCHAR(16) NOT NULL DEFAULT 'PENDING',
    attempts INT NOT NULL DEFAULT 0,
    next_run_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    lease_until DATETIME(3),
    KEY ix_thumb_due (status,next_run_at,asset_id),
    CHECK (status IN ('PENDING','PROCESSING','READY','FAILED'))
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS user_message (
    message_id BIGINT PRIMARY KEY,
    user_id BIGINT NOT NULL,
    kind VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    biz_key VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    target_json JSON NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    read_at DATETIME(3),
    UNIQUE KEY uk_message_biz (user_id,kind,biz_key),
    KEY ix_message_created (user_id,created_at,message_id),
    KEY ix_message_unread (user_id,read_at)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS batch_notice_pending (
    batch_id BIGINT PRIMARY KEY,
    next_check_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    KEY ix_batch_notice_due (next_check_at,batch_id),
    CONSTRAINT fk_batch_notice_batch FOREIGN KEY (batch_id) REFERENCES creation_batch(batch_id) ON DELETE CASCADE
) ENGINE=InnoDB;
