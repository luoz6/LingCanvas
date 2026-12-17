package com.lingcanvas.ai.creation;

import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@Component
class BatchNotices {
    private final JdbcTemplate db;
    private final TransactionTemplate tx;

    BatchNotices(JdbcTemplate db, TransactionTemplate transactions) {
        this.db = db;
        this.tx = new TransactionTemplate(transactions.getTransactionManager());
        this.tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    @Scheduled(fixedDelay = 5000)
    void scan() {
        List<Long> due = db.queryForList("""
                SELECT batch_id FROM batch_notice_pending WHERE next_check_at<=UTC_TIMESTAMP(3)
                 ORDER BY next_check_at,batch_id LIMIT 50
                """,Long.class);
        for (long batch : due) tx.executeWithoutResult(status -> check(batch));
    }

    private void check(long batch) {
        if (db.queryForList("""
                SELECT batch_id FROM batch_notice_pending WHERE batch_id=? AND next_check_at<=UTC_TIMESTAMP(3)
                 FOR UPDATE SKIP LOCKED
                """,Long.class,batch).isEmpty()) return;
        var state = db.queryForObject("""
                SELECT b.user_id,b.item_count,COUNT(t.task_id),
                       COALESCE(SUM(t.status IN ('SUCCEEDED','FAILED','CANCELLED')),0)
                  FROM creation_batch b LEFT JOIN creation_batch_item i ON i.batch_id=b.batch_id
                  LEFT JOIN creation_task t ON t.task_id=i.task_id AND t.user_id=b.user_id
                 WHERE b.batch_id=? GROUP BY b.batch_id,b.user_id,b.item_count
                """,(r,n) -> new State(r.getLong(1),r.getInt(2),r.getInt(3),r.getInt(4)),batch);
        if (state.expected() != state.items() || state.expected() != state.finished()) {
            db.update("UPDATE batch_notice_pending SET next_check_at=UTC_TIMESTAMP(3)+INTERVAL 5 SECOND WHERE batch_id=?",batch);
            return;
        }
        InboxNotice.insert(db,state.user(),InboxNotice.Kind.BATCH_RESULT,Long.toString(batch),batch);
        db.update("DELETE FROM batch_notice_pending WHERE batch_id=?",batch);
    }

    private record State(long user, int expected, int items, int finished) {}
}
