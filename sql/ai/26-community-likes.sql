USE ai_creation_db;

CREATE TABLE IF NOT EXISTS reference_like (
    reference_id VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    user_id BIGINT NOT NULL,
    PRIMARY KEY (reference_id, user_id)
) ENGINE=InnoDB;

SET @like_index = IF(EXISTS(
    SELECT 1 FROM information_schema.statistics WHERE table_schema=DATABASE()
    AND table_name='post_like' AND index_name='ix_like_user'
), 'DO 0', 'ALTER TABLE post_like ADD INDEX ix_like_user (user_id, post_id)');
PREPARE like_migration FROM @like_index;
EXECUTE like_migration;
DEALLOCATE PREPARE like_migration;
