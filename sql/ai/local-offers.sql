-- Local Compose only. Seed two consecutive 24-hour sales, alternating tiers.
-- The same UTC date always has the same ID. Restarts never refill inventory.
USE ai_campaign_db;
INSERT INTO campaign(campaign_id,package_id,package_version,start_at,end_at,status,price_fen,total,available)
SELECT 810000000000 + TO_DAYS(slot.starts), pkg.package_id, pkg.version,
       slot.starts, slot.starts + INTERVAL 1 DAY, 'ACTIVE',
       CASE pkg.package_id WHEN 201 THEN 590 ELSE 1990 END, 50, 50
FROM (SELECT UTC_DATE() AS starts UNION ALL SELECT UTC_DATE() + INTERVAL 1 DAY) AS slot
JOIN credit_package AS pkg ON pkg.package_id = 201 + MOD(TO_DAYS(slot.starts), 2)
WHERE pkg.status = 'ACTIVE' AND pkg.version = 1
  AND ((pkg.package_id = 201 AND pkg.price_fen = 990 AND pkg.credits = 100)
    OR (pkg.package_id = 202 AND pkg.price_fen = 2990 AND pkg.credits = 350))
ON DUPLICATE KEY UPDATE campaign_id = campaign.campaign_id;
