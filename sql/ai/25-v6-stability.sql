USE ai_creation_db;

-- Only preserve a blocked post's consent when moderation history proves that
-- it has not advanced since the block, and the original share is still valid.
SET @upgrade = IF(EXISTS (
    SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE()
     AND table_name='community_post' AND column_name='author_listed'
), 'DO 0', 'ALTER TABLE community_post ADD COLUMN author_listed BOOLEAN');
PREPARE stability_upgrade FROM @upgrade;
EXECUTE stability_upgrade;
DEALLOCATE PREPARE stability_upgrade;

SET @upgrade = IF(EXISTS (
    SELECT 1 FROM information_schema.statistics WHERE table_schema=DATABASE()
     AND table_name='task_attempt' AND index_name='ix_ops_provider_created'
), 'DO 0', 'ALTER TABLE task_attempt ADD INDEX ix_ops_provider_created(provider_id,created_at)');
PREPARE stability_upgrade FROM @upgrade;
EXECUTE stability_upgrade;
DEALLOCATE PREPARE stability_upgrade;

UPDATE community_post p LEFT JOIN asset a ON a.asset_id=p.asset_id
   SET p.author_listed=COALESCE(a.visibility='PUBLIC' AND a.audit_status='APPROVED'
       AND a.share_token IS NOT NULL AND a.share_version=p.share_version
       AND (p.status IN ('PENDING','LIVE','REJECTED') OR (p.status='BLOCKED' AND EXISTS (
           SELECT 1 FROM post_review r WHERE r.post_id=p.post_id
            AND r.revision=p.revision-1 AND r.decision='BLOCKED'))),FALSE)
 WHERE p.author_listed IS NULL;

SET @upgrade = IF(EXISTS (
    SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='community_post'
     AND column_name='author_listed' AND is_nullable='YES'
), 'ALTER TABLE community_post MODIFY COLUMN author_listed BOOLEAN NOT NULL DEFAULT FALSE', 'DO 0');
PREPARE stability_upgrade FROM @upgrade;
EXECUTE stability_upgrade;
DEALLOCATE PREPARE stability_upgrade;

SET @upgrade = IF(EXISTS (
    SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE()
     AND table_name='reconcile_case' AND column_name='evidence_at'
), 'DO 0', 'ALTER TABLE reconcile_case ADD COLUMN evidence_at DATETIME(6)');
PREPARE stability_upgrade FROM @upgrade;
EXECUTE stability_upgrade;
DEALLOCATE PREPARE stability_upgrade;
