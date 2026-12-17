package com.lingcanvas.ai.creation;

import org.springframework.jdbc.core.JdbcTemplate;

import static com.lingcanvas.ai.trade.Trade.id;
import static com.lingcanvas.ai.trade.Trade.newId;

/** Writes to the caller's business transaction. Targets contain only the owner's resource ID. */
public final class InboxNotice {
    public enum Kind {
        TASK_RESULT("单图创作已结束","TASK"),
        BATCH_RESULT("批量创作已结束","BATCH"),
        CREDIT_GRANTED("算力已到账","ORDER"),
        ASSET_REVIEW("作品分享审核已有结果","ASSET"),
        POST_REVIEW("社区申请审核已有结果","ASSET");

        final String title;
        final String target;
        Kind(String title, String target) {
            this.title = title;
            this.target = target;
        }
    }

    private InboxNotice() {}

    public static void insert(JdbcTemplate db, long user, Kind kind, String key, long targetId) {
        db.update("""
                INSERT INTO user_message(message_id,user_id,kind,biz_key,target_json)
                VALUES (?,?,?,?,JSON_OBJECT('type',?,'id',?))
                ON DUPLICATE KEY UPDATE message_id=user_message.message_id
                """,id(newId()),user,kind.name(),key,kind.target,Long.toString(targetId));
    }

    static void onTaskSettled(JdbcTemplate db, long user, long task) {
        var batch = db.queryForList("SELECT batch_id FROM creation_batch_item WHERE task_id=?",Long.class,task)
                .stream().findFirst().orElse(null);
        if (batch == null) {
            insert(db,user,Kind.TASK_RESULT,Long.toString(task),task);
            return;
        }
        db.update("""
                INSERT INTO batch_notice_pending(batch_id,next_check_at)
                VALUES (?,UTC_TIMESTAMP(3))
                ON DUPLICATE KEY UPDATE batch_id=batch_notice_pending.batch_id
                """,batch);
    }
}
