package com.lingcanvas.ai.creation;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Objects;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import static com.lingcanvas.ai.trade.Trade.id;
import static org.springframework.http.HttpStatus.*;

/** Internal only. The service filter also requires X-AI-Internal. */
@RestController
class WanReviewController {
    record Decision(String taskId, Long version, String action, String operator, String evidence,
                    String workspace, String upstream, Long actualCost, String billId) {}

    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final WanAttempts attempts;
    private final TaskQueue queue;
    private final CostBudget budget;
    private final WanClient client;
    private final String reviewKey;

    WanReviewController(JdbcTemplate db, TransactionTemplate tx, WanAttempts attempts, TaskQueue queue,
                        WanClient client, CostBudget budget, @Value("${AI_WAN_REVIEW_KEY:}") String reviewKey) {
        this.db = db;
        this.tx = new TransactionTemplate(tx.getTransactionManager());
        // A missing binding is stable under the task lock. Avoid holding a slot index gap while locking budgets.
        this.tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.attempts = attempts;
        this.queue = queue;
        this.client = client;
        this.budget = budget;
        this.reviewKey = reviewKey;
    }

    @PostMapping("/internal/wan/{attemptId}/review")
    @ResponseStatus(NO_CONTENT)
    void review(@RequestHeader("X-Wan-Review") String key, @PathVariable("attemptId") String attemptId,
                @RequestBody Decision d) {
        if (reviewKey.isBlank() || reviewKey.length()<32 || !MessageDigest.isEqual(
                reviewKey.getBytes(StandardCharsets.UTF_8), key.getBytes(StandardCharsets.UTF_8))) {
            throw new ResponseStatusException(FORBIDDEN, "REVIEW_DISABLED_OR_DENIED");
        }
        if (d.action()==null || !Set.of("RESUME","CLOSE","BILL").contains(d.action())
                || d.version()==null || d.version()<1 || !valid(d.operator(),64) || !valid(d.evidence(),128)
                || (d.upstream()!=null && !d.upstream().matches("[A-Za-z0-9_-]{1,128}"))
                || ("BILL".equals(d.action()) ? d.actualCost()==null || d.actualCost()<0 || !valid(d.billId(),192)
                                             : d.actualCost()!=null || d.billId()!=null)) {
            throw new IllegalArgumentException();
        }
        try {
            // Reject an expired RESUME only after committing the due refund.
            if (!tx.execute(status -> apply(id(attemptId), d))) throw conflict();
        } catch (DuplicateKeyException | EmptyResultDataAccessException conflict) {
            throw conflict();
        }
    }

    private boolean apply(long attempt, Decision d) {
        var row = attempts.lock(attempt);
        var c = row.claim();
        if (c.task()!=id(d.taskId())) throw conflict();
        if (Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM wan_review WHERE attempt_id=? AND lease_version=? AND action=?
                  AND operator_id=? AND evidence=? AND upstream_id<=>? AND workspace<=>? AND actual_cost<=>? AND bill_id<=>?)
                """, Boolean.class, attempt,d.version(),d.action(),d.operator(),d.evidence(),d.upstream(),
                d.workspace(),d.actualCost(),d.billId()))) return true;
        if (c.version()!=d.version() || !row.authorized()
                || (row.workspace()!=null && !row.workspace().equals(d.workspace()))) throw conflict();
        if ("RESUME".equals(d.action()) && "UNKNOWN".equals(row.phase())
                && "FAILED".equals(attempts.refundIfDue(row).phase())) return false;
        if (row.pending()) throw conflict();
        if ("BILL".equals(d.action())) {
            if (!Set.of("FAILED","SUCCEEDED").contains(row.phase()) || !Objects.equals(c.upstream(),d.upstream())
                    || queue.binding(c)!=null
                    || !budget.confirm(c,d.actualCost(),d.billId())) throw conflict();
        } else if ("FAILED".equals(row.phase()) && "CLOSE".equals(d.action())) {
            // Manual evidence can resolve a slot retained after a timeout refund.
            var slot=queue.binding(c);
            if (slot==null || !slot.isolated() || !Objects.equals(c.upstream(),d.upstream())) throw conflict();
            queue.release(c);
        } else {
            if (!"UNKNOWN".equals(row.phase())) throw conflict();
            if ("RESUME".equals(d.action())) {
                if (d.upstream()==null || !client.canPoll(d.workspace())
                        || (c.upstream()!=null && !c.upstream().equals(d.upstream()))
                        || (row.received()!=null && !row.received().equals(d.upstream()))) throw conflict();
                db.update("UPDATE wan_submission SET workspace=? WHERE attempt_id=?", d.workspace(), attempt);
                attempts.resume(c,d.upstream());
            } else {
                if (!Objects.equals(c.upstream(),d.upstream())) throw conflict();
                attempts.cost(c,"PENDING_REVIEW","CLOSED_BY_REVIEW");
                queue.failLocked(c,"UNKNOWN",TaskFailure.UNKNOWN_FAILURE);
            }
        }
        db.update("""
                INSERT INTO wan_review(attempt_id,lease_version,action,operator_id,evidence,upstream_id,workspace,actual_cost,bill_id)
                VALUES (?,?,?,?,?,?,?,?,?)
                """, attempt,d.version(),d.action(),d.operator(),d.evidence(),d.upstream(),d.workspace(),d.actualCost(),d.billId());
        return true;
    }

    private static boolean valid(String s, int limit) {
        return s!=null && s.length()<=limit && s.matches("[a-zA-Z0-9_./:-]+");
    }

    private static ResponseStatusException conflict() {
        return new ResponseStatusException(CONFLICT,"REVIEW_CONFLICT");
    }
}
