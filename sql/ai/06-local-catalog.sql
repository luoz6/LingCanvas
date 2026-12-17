-- Repeatable seed for the local Compose stack. Preserve edited versions, prices and visibility.
SET NAMES utf8mb4;
START TRANSACTION;
USE ai_campaign_db;
INSERT INTO ai_application(app_id,title,description,status) VALUES
 (101,'灵感插画','从一句描述开始创作插画','ACTIVE'),
 (102,'商品场景','为商品构思不同展示场景','ACTIVE')
 ON DUPLICATE KEY UPDATE app_id=app_id;
INSERT INTO application_model(app_id,model_id,display_order) VALUES
 (101,301,1),(102,301,1) ON DUPLICATE KEY UPDATE display_order=display_order;
INSERT INTO credit_package(package_id,price_fen,credits,status) VALUES
 (201,990,100,'ACTIVE'),(202,2990,350,'ACTIVE'),(203,6990,900,'ACTIVE')
 ON DUPLICATE KEY UPDATE package_id=package_id;
USE ai_creation_db;
INSERT INTO ai_model(model_id,name,status,current_pricing_version) VALUES
 (301,'本地插画模型（模拟）','ACTIVE',1) ON DUPLICATE KEY UPDATE model_id=model_id;
INSERT INTO ai_model_pricing(model_id,pricing_version,cost_credits,effective_at) VALUES
 (301,1,10,UTC_TIMESTAMP(3)) ON DUPLICATE KEY UPDATE model_id=model_id;
COMMIT;
