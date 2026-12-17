USE ai_creation_db;

CREATE TABLE IF NOT EXISTS creation_dispatch_clock (
    provider_id BIGINT NOT NULL PRIMARY KEY,
    virtual_position BIGINT NOT NULL DEFAULT 0,
    CHECK (virtual_position>=0)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS creation_dispatch_user (
    provider_id BIGINT NOT NULL,
    user_id BIGINT NOT NULL,
    dispatch_weight TINYINT UNSIGNED NOT NULL DEFAULT 1,
    next_position BIGINT NOT NULL DEFAULT 0,
    PRIMARY KEY (provider_id,user_id),
    CHECK (dispatch_weight BETWEEN 1 AND 8),
    CHECK (next_position>=0)
) ENGINE=InnoDB;

INSERT INTO creation_dispatch_clock(provider_id) VALUES (401)
ON DUPLICATE KEY UPDATE provider_id=provider_id;
