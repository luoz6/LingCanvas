package com.lingcanvas.ai.creation;

import com.lingcanvas.ai.creation.TaskQueue.Claim;
import java.util.Objects;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** An isolated slot represents a potentially live upstream job, even after the user is refunded. */
@Component
class WanIsolation {
    private static final Logger LOG = LoggerFactory.getLogger(WanIsolation.class);
    private static final Set<String> TERMINAL = Set.of("SUCCEEDED","FAILED","CANCELED");
    private final TaskQueue queue;
    private final WanAttempts attempts;
    private final WanClient client;
    private final JdbcTemplate db;
    private final TransactionTemplate tx;

    WanIsolation(TaskQueue queue, WanAttempts attempts, WanClient client, JdbcTemplate db,
                 TransactionTemplate tx) {
        this.queue=queue;
        this.attempts=attempts;
        this.client=client;
        this.db=db;
        this.tx=new TransactionTemplate(tx.getTransactionManager());
        // A successful isolation check uses the same feedback transition as the worker.
        this.tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    private record Candidate(long attempt,int slot,long version) {}
    private record Check(Claim claim,TaskQueue.Binding slot,String phase) {}

    void scan() {
        var due=db.query("""
                SELECT attempt_id,slot_no,version FROM provider_slot FORCE INDEX (ix_isolation)
                 WHERE status='ISOLATED' AND isolated_until<=UTC_TIMESTAMP(3) AND provider_id=402
                 ORDER BY isolated_until,provider_id,slot_no LIMIT 16
                """,(r,i)->new Candidate(r.getLong(1),r.getInt(2),r.getLong(3)));
        for (var candidate:due) {
            try {
                var check=tx.execute(s->claim(candidate));
                if (check==null) continue;
                // GET only. Never submit or download from the scanner.
                var result=poll(check.claim());
                tx.executeWithoutResult(s->complete(check,result));
            } catch (Exception failure) {
                LOG.warn("Channel check pending for attempt {} ({})",candidate.attempt(),failure.getClass().getSimpleName());
            }
        }
    }

    private WanClient.Result poll(Claim c) {
        try {
            return client.poll(c.upstream());
        } catch (Exception unavailable) {
            // Still recheck the deadline if the HTTP call timed out.
            return new WanClient.Result("UNAVAILABLE",null,null,null);
        }
    }

    private Check claim(Candidate candidate) {
        var row=attempts.lock(candidate.attempt());
        var c=row.claim();
        var slot=queue.binding(c);
        if (!row.authorized() || slot==null || !slot.isolated() || slot.number()!=candidate.slot()
                || slot.version()!=candidate.version()
                || !Set.of("UNKNOWN","FAILED").contains(row.phase())) return null;
        row=attempts.refundIfDue(row);
        if (row.pending()) return null;
        boolean refunded="FAILED".equals(row.phase());
        int delay=refunded ? 900 : 60;
        TaskQueue.requireOne(db.update("""
                UPDATE provider_slot SET isolated_until=TIMESTAMPADD(SECOND,?,UTC_TIMESTAMP(3)),version=version+1
                 WHERE provider_id=402 AND slot_no=? AND task_id=? AND attempt_id=? AND version=?
                   AND status='ISOLATED' AND isolated_until<=UTC_TIMESTAMP(3)
                """,delay,slot.number(),c.task(),c.attempt(),slot.version()));
        if (c.upstream()==null || !client.canPoll(row.workspace())) {
            LOG.warn("Isolated attempt {} requires original workspace and upstream ID",c.attempt());
            return null;
        }
        return new Check(c,queue.binding(c),refunded?"FAILED":"UNKNOWN");
    }

    private void complete(Check check,WanClient.Result result) {
        var row=attempts.lock(check.claim().attempt());
        var c=row.claim();
        if (!check.phase().equals(row.phase()) || c.version()!=check.claim().version()
                || !Objects.equals(c.upstream(),check.claim().upstream())
                || !check.slot().equals(queue.binding(c))) return;
        row=attempts.refundIfDue(row);
        if (row.pending()) return;
        boolean ended=TERMINAL.contains(result.state());
        if ("FAILED".equals(row.phase())) {
            if (ended) {
                db.update("""
                        UPDATE wan_submission w JOIN model_cost_ledger l ON l.attempt_id=w.attempt_id
                           SET w.reason=IF(l.status='CONFIRMED' OR w.reason='LATE_CONFLICT','LATE_CONFLICT',?),
                               w.poll_request_id=COALESCE(?,w.poll_request_id),
                               w.image_count=COALESCE(?,w.image_count) WHERE w.attempt_id=?
                        ""","AFTER_REFUND_"+result.state(),result.requestId(),result.images(),c.attempt());
                queue.release(c);
            }
            return;
        }
        if (ended || "RUNNING".equals(result.state()) || "PENDING".equals(result.state())) {
            attempts.resume(c,c.upstream());
            if (ended) attempts.applyResult(c,result,null);
        } else {
            LOG.warn("Isolated attempt {} still has no definitive result",c.attempt());
        }
    }
}
