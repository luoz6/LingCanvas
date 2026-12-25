-- Repeatable seed for the local Compose stack. Preserve edited versions, prices and visibility.
SET NAMES utf8mb4;
START TRANSACTION;
USE ai_campaign_db;
INSERT INTO ai_application(app_id,title,cover,description,status) VALUES
 (101,'灵感插画','/samples/styles/watercolor.webp','从一句描述开始创作插画','ACTIVE'),
 (102,'商品场景','/samples/styles/daylight.webp','为商品构思不同展示场景','ACTIVE'),
 (103,'人像写真','/samples/styles/breeze.webp','定格自然光线与胶片神态','ACTIVE'),
 (104,'风景壁纸','/samples/styles/sunny.webp','构建辽阔山海与治愈光影','ACTIVE'),
 (105,'室内设计','/samples/styles/nordic.webp','探索空间布局、材质与陈设氛围','ACTIVE'),
 (106,'萌宠创作','/samples/styles/clay.webp','捕捉毛孩子的可爱神态与奇趣造型','ACTIVE'),
 (107,'国风艺术','/samples/styles/mineral.webp','融合水墨留白、青绿山水与东方意境','ACTIVE'),
 (108,'创意海报','/samples/styles/gloss.webp','打造高识别度视觉主图与立体海报','ACTIVE')
 ON DUPLICATE KEY UPDATE title=VALUES(title), cover=VALUES(cover), description=VALUES(description);
INSERT INTO application_model(app_id,model_id,display_order) VALUES
 (101,301,1),(102,301,1),(103,301,1),(104,301,1),(105,301,1),(106,301,1),(107,301,1),(108,301,1)
 ON DUPLICATE KEY UPDATE display_order=display_order;
INSERT INTO credit_package(package_id,price_fen,credits,status) VALUES
 (201,990,100,'ACTIVE'),(202,2990,350,'ACTIVE'),(203,6990,900,'ACTIVE')
 ON DUPLICATE KEY UPDATE package_id=package_id;
USE ai_creation_db;
INSERT INTO ai_model(model_id,name,status,current_pricing_version) VALUES
 (301,'本地插画模型（模拟）','ACTIVE',1) ON DUPLICATE KEY UPDATE model_id=model_id;
INSERT INTO ai_model_pricing(model_id,pricing_version,cost_credits,effective_at) VALUES
 (301,1,10,UTC_TIMESTAMP(3)) ON DUPLICATE KEY UPDATE model_id=model_id;
COMMIT;
