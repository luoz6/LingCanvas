USE ai_creation_db;

CREATE TABLE IF NOT EXISTS asset_favorite (
    favorite_id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    user_id BIGINT NOT NULL,
    asset_id BIGINT NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    UNIQUE KEY uk_favorite_user_asset (user_id,asset_id),
    KEY ix_favorite_user_order (user_id,favorite_id),
    CONSTRAINT fk_favorite_asset FOREIGN KEY (asset_id) REFERENCES asset(asset_id) ON DELETE CASCADE
) ENGINE=InnoDB;
