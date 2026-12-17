package com.lingcanvas.ai.creation;

import com.lingcanvas.ai.creation.api.ApiException;
import com.lingcanvas.ai.creation.community.CommunityPosts;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.springframework.http.HttpStatus.*;

/** State transitions used by both review entry points. The caller owns the transaction. */
final class AssetModeration {
    record State(long owner, long version, String status, String visibility, boolean blocked, int appeals) {}
    record Change(String before, String status, long version) {}

    private AssetModeration() {}

    static Change decide(JdbcTemplate db, long asset, long version, String action, String reviewer,
                         String publicReason, String privateNote) {
        State current = lock(db, asset);
        requireVersion(current, version);
        String next = switch (action) {
            case "APPROVED", "REJECTED" -> {
                if (current.blocked() || !"PENDING".equals(current.status()) || !"PRIVATE".equals(current.visibility())) {
                    throw conflict();
                }
                yield action;
            }
            case "BLOCKED" -> {
                if (current.blocked() || "UNREVIEWED".equals(current.status())) throw conflict();
                yield "BLOCKED";
            }
            case "UNBLOCKED" -> {
                if (!current.blocked() || !"BLOCKED".equals(current.status())) throw conflict();
                yield "PENDING";
            }
            default -> throw new IllegalArgumentException("Unknown review action");
        };
        db.update("""
                UPDATE asset SET visibility='PRIVATE',share_token=NULL,audit_status=?,
                    reviewed_at=IF(?='PENDING',NULL,UTC_TIMESTAMP(3)),reviewed_by=IF(?='PENDING',NULL,?),
                    review_note=IF(?='PENDING',NULL,?),submitted_at=IF(?='PENDING',UTC_TIMESTAMP(3),submitted_at),
                    share_version=share_version+1 WHERE asset_id=?
                """,next,next,next,reviewer,next,privateNote,next,asset);
        saveModeration(db,asset,version+1,"BLOCKED".equals(next),current.appeals(),publicReason);
        history(db,asset,version,action,reviewer,publicReason,privateNote);
        if ("BLOCKED".equals(action)) CommunityPosts.hideLocked(db,asset);
        InboxNotice.insert(db,current.owner(),InboxNotice.Kind.ASSET_REVIEW,asset+":"+version,asset);
        return new Change(current.status(),next,version+1);
    }

    static void appeal(JdbcTemplate db, long asset, long user, long version, String appeal) {
        State current = lock(db, asset);
        if (current.owner() != user) throw notFound();
        requireVersion(current,version);
        if (current.blocked() || current.appeals()!=0 || !"REJECTED".equals(current.status())
                || !"PRIVATE".equals(current.visibility())) {
            throw new ApiException(CONFLICT,"APPEAL_UNAVAILABLE","该作品当前不能申请复核。",null);
        }
        db.update("""
                UPDATE asset SET audit_status='PENDING',submitted_at=UTC_TIMESTAMP(3),reviewed_at=NULL,
                    reviewed_by=NULL,review_note=NULL,share_version=share_version+1 WHERE asset_id=?
                """,asset);
        saveModeration(db,asset,version+1,false,1,null);
        history(db,asset,version,"RESUBMITTED",Long.toString(user),null,appeal);
    }

    private static State lock(JdbcTemplate db, long asset) {
        return db.query("""
                SELECT a.owner_id,a.share_version,a.audit_status,a.visibility,
                       COALESCE(m.blocked,FALSE),COALESCE(m.appeal_count,0)
                  FROM asset a LEFT JOIN asset_moderation m ON m.asset_id=a.asset_id
                 WHERE a.asset_id=? FOR UPDATE OF a
                """,(row,n) -> new State(row.getLong(1),row.getLong(2),row.getString(3),row.getString(4),
                row.getBoolean(5),row.getInt(6)),asset).stream().findFirst().orElseThrow(AssetModeration::notFound);
    }

    private static void saveModeration(JdbcTemplate db, long asset, long version, boolean blocked, int appeals, String reason) {
        db.update("""
                INSERT INTO asset_moderation(asset_id,blocked,appeal_count,version,public_reason) VALUES (?,?,?,?,?)
                ON DUPLICATE KEY UPDATE blocked=?,appeal_count=?,version=?,public_reason=?
                """,asset,blocked,appeals,version,reason,blocked,appeals,version,reason);
    }

    private static void history(JdbcTemplate db,long asset,long version,String action,String actor,String reason,String note) {
        db.update("""
                INSERT INTO asset_review_history(asset_id,share_version,decision,reviewer_id,public_reason,private_note)
                VALUES (?,?,?,?,?,?)
                """,asset,version,action,actor,reason,note);
    }

    private static void requireVersion(State state, long version) {
        if (state.version()!=version) throw conflict();
    }

    private static ApiException conflict() {
        return new ApiException(CONFLICT,"VERSION_CONFLICT","审核状态已更新，请刷新后重新确认。",null);
    }

    private static ApiException notFound() {
        return new ApiException(NOT_FOUND,"ASSET_NOT_FOUND","未找到该作品。",null);
    }
}
