package com.lingcanvas.ai.creation;

import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
public class AssetPublication {
    private final boolean direct;

    public AssetPublication(@Value("${AI_DIRECT_PUBLISH_ENABLED:false}") boolean direct) {
        this.direct = direct;
    }

    public boolean direct() { return direct; }

    // Both paths hold the owner's asset lock and have checked the expected share version.
    // A first submission may still be pending when direct publishing is enabled.
    // Appeals and reopened moderation cases continue to require a reviewer.
    public boolean publishLocked(JdbcTemplate db, long asset) {
        return db.update("""
                UPDATE asset SET visibility='PUBLIC',share_token=?,share_version=share_version+1,
                       audit_status='APPROVED'
                 WHERE asset_id=? AND visibility='PRIVATE' AND share_token IS NULL
                   AND (audit_status='APPROVED' OR (? AND audit_status IN ('UNREVIEWED','PENDING')
                        AND NOT EXISTS (SELECT 1 FROM asset_moderation m WHERE m.asset_id=asset.asset_id)))
                """, UUID.randomUUID().toString(), asset, direct) == 1;
    }
}
