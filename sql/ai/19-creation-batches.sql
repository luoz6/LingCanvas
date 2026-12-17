USE ai_creation_db;
SET NAMES utf8mb4;

SET @failure_code_ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.columns
     WHERE table_schema=DATABASE() AND table_name='creation_task' AND column_name='failure_code'
), 'DO 0', 'ALTER TABLE creation_task ADD COLUMN failure_code VARCHAR(48) NULL');
PREPARE ai_creation_failure_upgrade FROM @failure_code_ddl;
EXECUTE ai_creation_failure_upgrade;
DEALLOCATE PREPARE ai_creation_failure_upgrade;

CREATE TABLE IF NOT EXISTS creation_template (
    template_id BIGINT NOT NULL,
    version BIGINT NOT NULL,
    app_id BIGINT NOT NULL,
    title VARCHAR(80) NOT NULL,
    schema_json JSON NOT NULL,
    renderer_key VARCHAR(48) NOT NULL,
    styles_json JSON NOT NULL,
    model_ids JSON NOT NULL,
    cover VARCHAR(255) NOT NULL,
    status VARCHAR(16) NOT NULL,
    PRIMARY KEY (template_id,version),
    KEY ix_template_app (app_id,template_id,version)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS template_head (
    template_id BIGINT PRIMARY KEY,
    current_version BIGINT NOT NULL,
    CONSTRAINT fk_template_head_version FOREIGN KEY (template_id,current_version)
        REFERENCES creation_template(template_id,version)
) ENGINE=InnoDB;

START TRANSACTION;
INSERT INTO creation_template(template_id,version,app_id,title,schema_json,renderer_key,styles_json,model_ids,cover,status)
VALUES
(1001,1,102,'商品场景',
 '{"fields":[{"key":"subject","label":"主体","required":true,"maxLength":80},{"key":"material","label":"材质","required":false,"maxLength":120},{"key":"background","label":"背景","required":false,"maxLength":120}],"example":{"description":"白瓷杯放在一面浅灰墙前","fields":{"subject":"白瓷杯","material":"陶瓷","background":"浅灰墙面"},"source":"DEMO_SAMPLE"}}',
 'product_scene',
 '[{"key":"daylight","label":"自然侧光","description":"窗边自然侧光和柔和阴影"},{"key":"minimal","label":"纯色极简","description":"纯色极简布景，突出物体轮廓"},{"key":"warm","label":"暖调木桌","description":"暖调木桌与低饱和自然色"},{"key":"studio","label":"柔光棚拍","description":"漫射柔光、干净背景和细腻质感"},{"key":"editorial","label":"杂志构图","description":"富有留白的杂志构图"},{"key":"contrast","label":"明暗对比","description":"方向光与鲜明的明暗层次"}]',
 '["301","302"]','/samples/product-scene-sample.jpg','ACTIVE'),
(1002,1,101,'灵感插画',
 '{"fields":[{"key":"subject","label":"主体","required":true,"maxLength":80},{"key":"scene","label":"环境","required":false,"maxLength":120},{"key":"mood","label":"氛围","required":false,"maxLength":120}],"example":{"description":"晨雾中的山间小屋","fields":{"subject":"山间小屋","scene":"山谷里漫过一层薄雾","mood":"安静明亮"},"source":"DEMO_SAMPLE"}}',
 'illustration',
 '[{"key":"watercolor","label":"透明水彩","description":"透明水彩、浅色晕染和纸面纹理"},{"key":"ink","label":"墨线速写","description":"有节奏的墨线和简洁构图"},{"key":"gouache","label":"哑光水粉","description":"不透明色块、哑光颗粒和明亮配色"},{"key":"collage","label":"剪纸拼贴","description":"分层剪纸形状、清晰边缘和轻微投影"},{"key":"pastel","label":"柔和粉彩","description":"雾面粉彩、柔和对比和宽阔留白"},{"key":"poster","label":"复古海报","description":"平面海报构图、粗细线条与有限色板"}]',
 '["301","302"]','/samples/illustration-sample.jpg','ACTIVE')
ON DUPLICATE KEY UPDATE template_id=creation_template.template_id;

INSERT INTO template_head(template_id,current_version) VALUES (1001,1),(1002,1)
ON DUPLICATE KEY UPDATE current_version=template_head.current_version;
COMMIT;

SET @source_task_ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.columns
     WHERE table_schema=DATABASE() AND table_name='creation_task' AND column_name='source_task_id'
), 'DO 0', 'ALTER TABLE creation_task ADD COLUMN source_task_id BIGINT NULL,
    ADD INDEX ix_creation_source_task (user_id,source_task_id)');
PREPARE ai_creation_source_upgrade FROM @source_task_ddl;
EXECUTE ai_creation_source_upgrade;
DEALLOCATE PREPARE ai_creation_source_upgrade;

CREATE TABLE IF NOT EXISTS creation_admission (
    user_id BIGINT PRIMARY KEY
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS creation_batch (
    batch_id BIGINT PRIMARY KEY,
    user_id BIGINT NOT NULL,
    request_id VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    payload_hash BINARY(32) NOT NULL,
    template_id BIGINT NOT NULL,
    template_version BIGINT NOT NULL,
    model_id BIGINT NOT NULL,
    pricing_version BIGINT NOT NULL,
    fields_json JSON NOT NULL,
    item_count INT NOT NULL,
    total_credits BIGINT NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    UNIQUE KEY uk_batch_request (user_id,request_id),
    KEY ix_batch_user_created (user_id,created_at,batch_id),
    CHECK (item_count BETWEEN 1 AND 6 AND total_credits > 0)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS creation_batch_item (
    batch_id BIGINT NOT NULL,
    item_index INT NOT NULL,
    task_id BIGINT NOT NULL,
    style_key VARCHAR(48) NOT NULL,
    PRIMARY KEY (batch_id,item_index),
    UNIQUE KEY uk_batch_task (task_id),
    CONSTRAINT fk_batch_item_batch FOREIGN KEY (batch_id) REFERENCES creation_batch(batch_id),
    CONSTRAINT fk_batch_item_task FOREIGN KEY (task_id) REFERENCES creation_task(task_id)
) ENGINE=InnoDB;

-- Each user binding uses its channel slot number. Keep isolated and above-limit bindings until released.
CREATE TABLE IF NOT EXISTS live_user_slot (
    user_id BIGINT NOT NULL,
    slot_no INT NOT NULL,
    attempt_id BIGINT NOT NULL,
    PRIMARY KEY (user_id,slot_no),
    UNIQUE KEY uk_live_attempt (attempt_id)
) ENGINE=InnoDB;

INSERT INTO live_user_slot(user_id,slot_no,attempt_id)
SELECT user_id,slot_no,attempt_id FROM (
    SELECT s.slot_no,s.attempt_id,t.user_id FROM provider_slot s
      JOIN creation_task t ON t.task_id=s.task_id
     WHERE s.provider_id=402 AND s.status IN ('OCCUPIED','ISOLATED')
) AS existing_slots
ON DUPLICATE KEY UPDATE attempt_id=live_user_slot.attempt_id;
