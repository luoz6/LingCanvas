package com.lingcanvas.ai.creation;

import com.lingcanvas.ai.creation.TaskQueue.Claim;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import static com.lingcanvas.ai.creation.TaskQueue.requireOne;

@Component
class WanAttempts {
    private static final Logger LOG = LoggerFactory.getLogger(WanAttempts.class);
    private static final int MAX_THROTTLE_RETRIES = 2;
    private final TaskQueue queue;
    private final WanClient client;
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final WanReceipts receipts;
    private final CostBudget budget;
    private final int reviewSeconds;

    WanAttempts(TaskQueue queue, WanClient client, JdbcTemplate db, TransactionTemplate tx, WanReceipts receipts,
                CostBudget budget,
                @Value("${ai.creation.review-seconds:86400}") int reviewSeconds) {
        if (reviewSeconds<=0) throw new IllegalArgumentException("review-seconds must be positive");
        this.reviewSeconds = reviewSeconds;
        this.queue = queue;
        this.client = client;
        this.db = db;
        this.tx = new TransactionTemplate(tx.getTransactionManager());
        // Feedback reads the committed channel configuration after waiting for the window lock.
        this.tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.receipts = receipts;
        this.budget = budget;
    }

    void submit(Claim c) {
        if (c.provider()!=402 || c.user()!=client.user || client.user<=0) return;
        boolean authorized = tx.execute(status -> {
            if (!queue.owns(c, "SUBMITTING")) return false;
            // Reserve and release acquire the slot before locking daily counters.
            if (queue.binding(c)==null) throw new IllegalStateException("Missing slot binding");
            if (db.update("""
                UPDATE wan_submission w JOIN task_attempt a ON a.attempt_id=w.attempt_id
                  JOIN ai_provider p ON p.provider_id=a.provider_id
                  JOIN ai_model_route r ON r.provider_id=p.provider_id AND r.model_id=302
                   SET w.authorized_at=UTC_TIMESTAMP(3)
                 WHERE w.attempt_id=? AND w.workspace=? AND w.authorized_at IS NULL
                   AND a.task_id=? AND a.provider_id=402 AND a.status='SUBMITTING'
                   AND p.status='ACTIVE' AND p.concurrency_limit>0 AND r.status='ACTIVE' AND r.upstream_model=?
                """, c.attempt(), client.workspace, c.task(), WanClient.MODEL)!=1) return false;
            boolean breakerAllows=queue.permitsProviderAuthorization(c);
            if (!breakerAllows || !budget.authorize(c)) {
                requireOne(db.update("""
                        UPDATE wan_submission SET authorized_at=NULL WHERE attempt_id=?
                        """, c.attempt()));
                cost(c, "NOT_SENT", breakerAllows ? "DAILY_BUDGET_UNAVAILABLE" : "CIRCUIT_CHANGED");
                queue.deferUnsent(c);
                queue.providerFeedback(c,ProviderBreaker.Feedback.NEUTRAL);
                return false;
            }
            if (!queue.owns(c, "SUBMITTING")) {
                status.setRollbackOnly();
                return false;
            }
            return true;
        });
        if (!authorized) return;

        WanClient.Receipt receipt;
        try {
            WanClient.requireAuthorization(() -> queue.owns(c, "SUBMITTING"));
            receipt = client.submit(c.prompt(), () -> queue.owns(c, "SUBMITTING"));
        } catch (WanClient.SubmissionNotSent refused) {
            receipt = new WanClient.Receipt(null,null,false,true,null);
        } catch (Exception uncertain) {
            tx.executeWithoutResult(status -> {
                if (queue.owns(c, "SUBMITTING")) unknown(c, "SUBMIT_UNCERTAIN", "SUBMITTING", status);
            });
            return;
        }
        // Never discard a reply merely because the submitting worker no longer owns the lease.
        receipts.save(c.attempt(), receipt);
        reconcile(c.attempt());
    }

    record Locked(Claim claim, String phase, String workspace, boolean authorized, boolean expired,
                  String received, boolean rejected, boolean pending, boolean notSent, Integer retrySeconds) {}

    Locked lock(long attempt) {
        return db.queryForObject("""
                SELECT t.task_id,t.user_id,t.cost_credits,t.lease_version,a.upstream_task_id,t.status,
                       w.workspace,w.authorized_at IS NOT NULL,t.lease_until<=UTC_TIMESTAMP(3),
                       r.upstream_id,r.rejected,r.applied=FALSE,r.not_sent,r.retry_seconds
                  FROM task_attempt a JOIN creation_task t ON t.current_attempt_id=a.attempt_id
                   AND t.task_id=a.task_id AND t.status=a.status
                  JOIN wan_submission w ON w.attempt_id=a.attempt_id
                  LEFT JOIN wan_receipt r ON r.attempt_id=a.attempt_id
                 WHERE a.provider_id=402 AND a.attempt_id=? FOR UPDATE
                """, (r,n) -> new Locked(new Claim(r.getLong(1),r.getLong(2),r.getLong(3),attempt,
                r.getLong(4),null,false,402,r.getString(5)),r.getString(6),r.getString(7),r.getBoolean(8),
                r.getBoolean(9),r.getString(10),r.getBoolean(11),r.getBoolean(12),r.getBoolean(13),
                r.getObject(14,Integer.class)),attempt);
    }

    void reviewExpiredSubmissions() {
        receipts.replay();
        var ids = db.queryForList("""
                SELECT a.attempt_id FROM creation_task t JOIN task_attempt a ON a.attempt_id=t.current_attempt_id
                 WHERE a.provider_id=402 AND t.status='SUBMITTING' AND t.lease_until<=UTC_TIMESTAMP(3)
                 UNION SELECT attempt_id FROM wan_receipt WHERE applied=FALSE
                 UNION SELECT s.attempt_id FROM provider_slot s JOIN creation_task t
                    ON t.task_id=s.task_id AND t.current_attempt_id=s.attempt_id
                  WHERE s.provider_id=402 AND s.status='OCCUPIED' AND t.status='UNKNOWN'
                """, Long.class);
        for (long id : ids) {
            try {
                reconcile(id);
            } catch (RuntimeException failed) {
                LOG.error("Wan reconciliation pending for attempt {} ({})", id, failed.getClass().getSimpleName());
            }
        }
    }

    // All ways out of an uncertain submission use the original authorization clock.
    // Read the database time in a new statement after taking the task and slot locks.
    Locked refundIfDue(Locked row) {
        if (!row.authorized() || !("UNKNOWN".equals(row.phase()) || "SUBMITTING".equals(row.phase()))) return row;
        var c = row.claim();
        var slot = queue.binding(c);
        if (slot==null) throw new IllegalStateException("Missing slot binding");
        if (!Boolean.TRUE.equals(db.queryForObject("""
                SELECT authorized_at<=TIMESTAMPADD(SECOND,?,UTC_TIMESTAMP(3))
                  FROM wan_submission WHERE attempt_id=? FOR UPDATE
                """,Boolean.class,-reviewSeconds,c.attempt()))) return row;
        if (!slot.isolated()) queue.isolate(c);
        cost(c,"PENDING_REVIEW","REVIEW_TIMEOUT");
        queue.refundIsolated(c,row.phase());
        return lock(c.attempt());
    }

    private void reconcile(long attempt) {
        tx.executeWithoutResult(status -> {
            var prior = lock(attempt);
            if (prior.pending() && (prior.notSent() || prior.retrySeconds()!=null)) {
                reconcileUnaccepted(prior);
                requireOne(db.update("UPDATE wan_receipt SET applied=TRUE WHERE attempt_id=?", attempt));
                return;
            }
            var row = refundIfDue(prior);
            var c = row.claim();
            if (row.pending()) {
                if (row.authorized() && c.upstream()==null &&
                        ("SUBMITTING".equals(row.phase()) || "UNKNOWN".equals(row.phase()))) {
                    if (row.rejected()) {
                        cost(c, "REJECTED", "REJECTED");
                        queue.failLocked(c, row.phase(), TaskFailure.PROVIDER_REJECTED);
                        queue.providerFeedback(c,ProviderBreaker.Feedback.NEUTRAL);
                    } else if (row.received()==null) {
                        unknown(c, "MISSING_UPSTREAM_ID");
                    } else if (idInUse(row.received(), attempt)) {
                        unknown(c, "UPSTREAM_ID_CONFLICT");
                    } else {
                        resume(c, row.received());
                    }
                } else if ("FAILED".equals(row.phase()) && queue.binding(c)!=null) {
                    // The user may already have been refunded. Only reconcile the channel here.
                    if (row.rejected() && c.upstream()==null) {
                        queue.release(c);
                    } else if (c.upstream()==null && row.received()!=null && !idInUse(row.received(),attempt)) {
                        requireOne(db.update("UPDATE task_attempt SET upstream_task_id=? WHERE attempt_id=?",
                                row.received(),attempt));
                    } else {
                        requireOne(db.update("UPDATE wan_submission SET reason='LATE_CONFLICT' WHERE attempt_id=?", attempt));
                    }
                } else if (row.rejected() || !java.util.Objects.equals(row.received(),c.upstream())) {
                    // A manual resolution won. Retain the conflicting evidence without another settlement.
                    requireOne(db.update("UPDATE wan_submission SET reason='LATE_CONFLICT' WHERE attempt_id=?", attempt));
                }
                requireOne(db.update("UPDATE wan_receipt SET applied=TRUE WHERE attempt_id=?", attempt));
            } else if ("UNKNOWN".equals(row.phase())) {
                // Also adopt pre-upgrade UNKNOWN attempts that still hold an OCCUPIED slot.
                var slot=queue.binding(c);
                if (slot!=null && !slot.isolated()) queue.isolate(c);
            } else if ("SUBMITTING".equals(row.phase()) && row.expired()) {
                if (row.authorized()) unknown(c, "SUBMIT_EXPIRED");
                else {
                    cost(c, "NOT_SENT", "NOT_SENT");
                    queue.failLocked(c, "SUBMITTING", TaskFailure.UNKNOWN_FAILURE);
                }
            }
        });
    }

    private void reconcileUnaccepted(Locked row) {
        var c = row.claim();
        boolean active = "SUBMITTING".equals(row.phase()) || "UNKNOWN".equals(row.phase());
        if (!row.authorized() || c.upstream()!=null || (!active && !"FAILED".equals(row.phase()))) {
            requireOne(db.update("UPDATE wan_submission SET reason='LATE_CONFLICT' WHERE attempt_id=?", c.attempt()));
            return;
        }
        var slot = queue.binding(c);
        if (row.retrySeconds()!=null) queue.wanThrottled(c);
        boolean settled = row.notSent() ? budget.notSent(c) : budget.rateLimited(c);
        String reason = settled ? (row.notSent() ? "NOT_SENT" : "RATE_LIMITED") : "LATE_CONFLICT";
        requireOne(db.update("UPDATE wan_submission SET reason=? WHERE attempt_id=?", reason, c.attempt()));
        if (!active) {
            // A timeout may already have refunded the user. Only release the original channel resources.
            if (slot!=null) queue.release(c);
        } else if (settled && row.retrySeconds()!=null && allowThrottleRetry(row)) {
            queue.requeue(c, row.phase(), row.retrySeconds());
        } else {
            queue.failLocked(c, row.phase(),
                    row.notSent() ? TaskFailure.UNKNOWN_FAILURE : TaskFailure.PROVIDER_REJECTED);
        }
        if (slot!=null) queue.providerFeedback(c,ProviderBreaker.Feedback.NEUTRAL);
    }

    private boolean allowThrottleRetry(Locked row) {
        var c = row.claim();
        return client.user==c.user() && client.canPoll(row.workspace())
                && queue.canRetryAfter(c, row.retrySeconds())
                && db.queryForObject("""
                        SELECT COUNT(*) FROM task_attempt a JOIN wan_receipt r ON a.attempt_id=r.attempt_id
                         WHERE a.task_id=? AND r.retry_seconds IS NOT NULL
                        """, Integer.class, c.task()) <= MAX_THROTTLE_RETRIES
                && CostBudget.reserveWanTrial(db, client);
    }

    private boolean idInUse(String upstream, long attempt) {
        return Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM task_attempt WHERE provider_id=402 AND upstream_task_id=? AND attempt_id<>?)
                """, Boolean.class, upstream, attempt));
    }

    void resume(Claim c, String upstream) {
        queue.monitor(c);
        requireOne(db.update("""
                UPDATE task_attempt SET status='RUNNING',upstream_task_id=?,check_round=0 WHERE attempt_id=?
                """, upstream, c.attempt()));
        requireOne(db.update("""
                UPDATE creation_task SET status='RUNNING',worker_id=NULL,lease_version=lease_version+1,
                       lease_until=UTC_TIMESTAMP(3)+INTERVAL 5 SECOND WHERE task_id=?
                """, c.task()));
        cost(c, "ACCEPTED", null);
    }

    void cost(Claim c, String state, String reason) {
        requireOne(db.update("UPDATE wan_submission SET reason=? WHERE attempt_id=?", reason, c.attempt()));
        if ("NOT_SENT".equals(state)) {
            if (queue.binding(c)==null) throw new IllegalStateException("Missing slot binding");
            if (!budget.notSent(c)) throw new IllegalStateException("Cost already settled");
        } else {
            requireOne(db.update("""
                    UPDATE model_cost_ledger SET status=? WHERE attempt_id=? AND provider_id=402
                       AND actual_cost IS NULL
                    """, state, c.attempt()));
        }
    }

    private void unknown(Claim c, String reason) {
        unknown(c, reason, null, null);
    }

    private void unknown(Claim c, String reason, String phase, TransactionStatus workerTx) {
        queue.isolate(c);
        cost(c, "PENDING_REVIEW", reason);
        requireOne(db.update("UPDATE task_attempt SET status='UNKNOWN' WHERE attempt_id=?", c.attempt()));
        if (workerTx != null) {
            queue.advanceWorker(c, phase, "UNKNOWN", false, null, workerTx);
        } else {
            requireOne(db.update("""
                    UPDATE creation_task SET status='UNKNOWN',worker_id=NULL,lease_until=NULL WHERE task_id=?
                    """, c.task()));
        }
    }

    boolean poll(Claim c) {
        if (!queue.owns(c,"RUNNING")) return false;
        String workspace = db.queryForObject("SELECT workspace FROM wan_submission WHERE attempt_id=?",
                String.class, c.attempt());
        if (!client.canPoll(workspace)) {
            tx.executeWithoutResult(status -> {
                if (queue.owns(c, "RUNNING")) unknown(c, "WORKSPACE_UNAVAILABLE", "RUNNING", status);
            });
            return false;
        }
        WanClient.Result result;
        try {
            result = client.poll(c.upstream());
        } catch (Exception unavailable) {
            return checked(c, new WanClient.Result("UNAVAILABLE",null,null,null));
        }
        return checked(c, result);
    }

    private boolean checked(Claim c, WanClient.Result result) {
        return tx.execute(status -> {
            if (!queue.owns(c, "RUNNING")) return false;
            return applyResult(c,result,status);
        });
    }

    // A successful isolated check has no delivery worker. Make its output immediately claimable.
    boolean applyResult(Claim c,WanClient.Result result,TransactionStatus workerTx) {
        boolean detached = workerTx==null;
        requireOne(db.update("""
                UPDATE wan_submission SET poll_request_id=COALESCE(?,poll_request_id),
                       image_count=COALESCE(?,image_count) WHERE attempt_id=?
                """, result.requestId(), result.images(), c.attempt()));
        requireOne(db.update("UPDATE task_attempt SET check_round=check_round+1 WHERE attempt_id=?", c.attempt()));
        switch (result.state()) {
            case "SUCCEEDED" -> {
                cost(c, "AWAITING_BILL", null);
                requireOne(db.update("""
                        UPDATE wan_submission SET result_url=?,expires_at=authorized_at+INTERVAL 24 HOUR
                         WHERE attempt_id=?
                        """, result.location(), c.attempt()));
                requireOne(db.update("UPDATE task_attempt SET status='DELIVERING' WHERE attempt_id=?", c.attempt()));
                queue.release(c);
                queue.wanSucceeded(c);
                if (!detached) return queue.startDelivery(c, "RUNNING", workerTx);
                requireOne(db.update("""
                        UPDATE creation_task SET status='DELIVERING',worker_id=NULL,lease_until=UTC_TIMESTAMP(3)
                         WHERE task_id=? AND current_attempt_id=? AND status='RUNNING'
                        """, c.task(),c.attempt()));
                return true;
            }
            case "FAILED", "CANCELED" -> {
                cost(c, "PROVIDER_FAILED", result.state());
                var failure = "FAILED".equals(result.state()) ? TaskFailure.PROVIDER_FAILED : TaskFailure.PROVIDER_CANCELLED;
                if (detached) queue.failLocked(c, "RUNNING", failure);
                else queue.failWorker(c, "RUNNING", failure, workerTx);
                queue.providerFeedback(c,result.providerFault() ? ProviderBreaker.Feedback.FAULT : ProviderBreaker.Feedback.NEUTRAL);
            }
            case "PENDING", "RUNNING", "UNAVAILABLE" -> {
                int round = db.queryForObject("SELECT check_round FROM task_attempt WHERE attempt_id=?",
                        Integer.class, c.attempt());
                if (round >= 120 || ("UNAVAILABLE".equals(result.state()) && queue.binding(c).isolated())) {
                    unknown(c,round>=120?"POLL_LIMIT":"POLL_UNAVAILABLE", "RUNNING", workerTx);
                } else {
                    if ("RUNNING".equals(result.state()) || "PENDING".equals(result.state())) queue.monitor(c);
                    queue.advanceWorker(c, "RUNNING", "RUNNING", false, 5, workerTx);
                }
            }
            default -> unknown(c, "PROVIDER_UNKNOWN", "RUNNING", workerTx);
        }
        return false;
    }

    private record Download(String location, int failures) {}

    boolean download(Claim c) {
        var source = tx.execute(status -> {
            if (!queue.owns(c, "DELIVERING")) return null;
            return db.queryForObject("""
                    SELECT IF(expires_at>UTC_TIMESTAMP(3),result_url,NULL),download_failures
                      FROM wan_submission WHERE attempt_id=?
                    """, (r,n) -> new Download(r.getString(1), r.getInt(2)), c.attempt());
        });
        if (source==null) return false;
        if (source.location()==null) {
            queue.failClaim(c, "DELIVERING", TaskFailure.DELIVERY_FAILED);
            return false;
        }
        byte[] png;
        try {
            png = client.download(source.location());
            ImagePayload.checkSize(png.length);
        } catch (Exception failed) {
            // Signed URLs may appear in exception text. Do not log the exception.
            tx.executeWithoutResult(status -> {
                if (!queue.owns(c, "DELIVERING")) return;
                requireOne(db.update("""
                        UPDATE wan_submission SET download_failures=download_failures+1 WHERE attempt_id=?
                        """, c.attempt()));
                if (source.failures() >= 4) queue.failWorker(c, "DELIVERING", TaskFailure.DELIVERY_FAILED, status);
                else queue.advanceWorker(c, "DELIVERING", "DELIVERING", false, 2 << source.failures(), status);
            });
            return false;
        }
        return queue.stage(c, png, TaskDispatcher.sha256(png));
    }
}
