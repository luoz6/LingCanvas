package com.lingcanvas.ai.creation;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import static com.lingcanvas.ai.trade.Trade.*;
import static org.springframework.http.HttpStatus.CONFLICT;

/** Called inside the transaction that inserts the task or wins its terminal transition. */
@Component
class TaskCredits {
    private final JdbcTemplate db;

    TaskCredits(JdbcTemplate db) {
        this.db = db;
    }

    void cancelQueued(TransactionTemplate tx, long user, long task) {
        tx.executeWithoutResult(status -> {
            if (db.update("""
                    UPDATE creation_task SET status='CANCELLED',terminal_at=UTC_TIMESTAMP(3)
                     WHERE task_id=? AND user_id=? AND status='QUEUED'
                    """, task, user) == 1) {
                long cost = db.queryForObject("SELECT cost_credits FROM creation_task WHERE task_id=?", Long.class, task);
                settle(user, task, cost, false);
            }
        });
    }
    void freeze(long user, long amount) {
        if (db.update("""
                UPDATE credit_account SET available=available-?, frozen=frozen+?
                 WHERE user_id=? AND available>=?
                """, amount, amount, user, amount) != 1) {
            throw new ResponseStatusException(CONFLICT, "INSUFFICIENT_CREDITS");
        }
    }

    void recordFreeze(long user, long task, long amount) {
        entry(user, task, "FREEZE", -amount, amount, 0);
    }

    void settle(long user, long task, long amount, boolean success) {
        long refund = success ? 0 : amount;
        long spent = success ? amount : 0;
        if (db.update("""
                UPDATE credit_account SET available=available+?, frozen=frozen-?, consumed=consumed+?
                 WHERE user_id=? AND frozen>=?
                """, refund, amount, spent, user, amount) != 1) {
            throw new IllegalStateException("Missing frozen credits for task " + task);
        }
        entry(user, task, success ? "CONSUME" : "RELEASE", refund, -amount, spent);
        InboxNotice.onTaskSettled(db,user,task);
    }

    private void entry(long user, long task, String action, long available, long frozen, long consumed) {
        db.update("""
                INSERT INTO credit_ledger(ledger_id,user_id,biz_type,biz_id,action,
                                          delta_available,delta_frozen,delta_consumed)
                VALUES (?,?,'TASK',?,?,?,?,?)
                """, id(newId()), user, task, action, available, frozen, consumed);
    }
}
