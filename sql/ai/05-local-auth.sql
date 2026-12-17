-- Empty, isolated login fixture for the existing user/base-data services.
-- No legacy accounts or channel keys are imported.
CREATE DATABASE IF NOT EXISTS ai_local_auth CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin;
USE ai_local_auth;
CREATE TABLE IF NOT EXISTS d_channel_data (
    id BIGINT PRIMARY KEY, name VARCHAR(80), code VARCHAR(50) NOT NULL UNIQUE,
    introduce VARCHAR(500), sign_public_key TEXT, sign_secret_key TEXT,
    aes_key TEXT, data_public_key TEXT, data_secret_key TEXT, token_secret TEXT NOT NULL,
    create_time DATETIME, edit_time DATETIME, status INT NOT NULL DEFAULT 1
);
CREATE TABLE IF NOT EXISTS d_user (
    id BIGINT PRIMARY KEY, name VARCHAR(256), rel_name VARCHAR(256), mobile VARCHAR(512) NOT NULL,
    gender INT DEFAULT 1, password VARCHAR(512), email_status INT DEFAULT 0, email VARCHAR(256),
    rel_authentication_status INT DEFAULT 0, id_number VARCHAR(512), address VARCHAR(256),
    create_time DATETIME, edit_time DATETIME, status INT NOT NULL DEFAULT 1
);
CREATE TABLE IF NOT EXISTS d_user_mobile (
    id BIGINT PRIMARY KEY, user_id BIGINT NOT NULL, mobile VARCHAR(512) NOT NULL UNIQUE,
    create_time DATETIME, edit_time DATETIME, status INT NOT NULL DEFAULT 1
);
CREATE TABLE IF NOT EXISTS d_user_email (
    id BIGINT PRIMARY KEY, user_id BIGINT NOT NULL, email VARCHAR(256) NOT NULL UNIQUE,
    create_time DATETIME, edit_time DATETIME, status INT NOT NULL DEFAULT 1
);
