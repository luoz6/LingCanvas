package com.lingcanvas.ai.campaign;

import com.lingcanvas.ai.outbox.LocalEvents;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.IntStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import static com.lingcanvas.ai.trade.Trade.id;
import static com.lingcanvas.ai.trade.Trade.newId;

@Component
class CampaignQueueTasks {
    private static final Logger LOG = LoggerFactory.getLogger(CampaignQueueTasks.class);
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final CampaignDbBudget budget;
    private final CampaignQueueRedis redis;
    private final CampaignRuntime runtime;
    private final ThreadPoolTaskScheduler scheduler;
    private final List<AtomicBoolean> scheduled;
    private final MeterRegistry meters;
    private final int workPerScan;
    private final int claimSize;

    CampaignQueueTasks(JdbcTemplate db, TransactionTemplate transaction, CampaignDbBudget budget,
                       CampaignQueueRedis redis,CampaignRuntime runtime,MeterRegistry meters,
                       @Qualifier("campaignProjectionScheduler") ThreadPoolTaskScheduler scheduler,
                       @Value("${ai.campaign.projection.workers:2}") int workers,
                       @Value("${ai.campaign.projection.batch-size:32}") int batchSize,
                       @Value("${ai.campaign.projection.max-batches:8}") int batches) {
        if (workers<1 || workers>4 || batchSize<1 || batchSize>64 || batches<1 || batches>16) {
            throw new IllegalArgumentException("Invalid campaign projection worker configuration");
        }
        this.db = db;
        this.claimSize = Math.min(32,batchSize);
        this.tx = new TransactionTemplate(transaction.getTransactionManager());
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        tx.setTimeout(3);
        this.budget = budget;
        this.redis = redis;
        this.runtime = runtime;
        this.meters = meters;
        this.scheduler = scheduler;
        this.scheduled = IntStream.range(0,workers).mapToObj(i -> new AtomicBoolean()).toList();
        this.workPerScan = batchSize*batches;
    }

    void appendNoLookup(CampaignRuntime.Route route, long reservation, String target) {
        db.update("""
                INSERT INTO campaign_projection_task(task_id,campaign_id,epoch,reservation_id,target)
                VALUES (?,?,?,?,?) ON DUPLICATE KEY UPDATE task_id=task_id
                """, id(newId()), route.campaign(), route.epoch(), reservation, target);
        wakeAfterCommit();
    }

    void appendBatch(CampaignRuntime.Route route, List<Long> reservations, String target) {
        if (reservations.isEmpty()) return;
        var rows = new ArrayList<Object[]>(reservations.size());
        for (long reservation : reservations) {
            rows.add(new Object[]{id(newId()), route.campaign(), route.epoch(), reservation, target});
        }
        int[] counts = db.batchUpdate("""
                INSERT INTO campaign_projection_task(task_id,campaign_id,epoch,reservation_id,target)
                VALUES (?,?,?,?,?) ON DUPLICATE KEY UPDATE task_id=task_id
                """, rows);
        if (counts == null || counts.length != rows.size()) {
            throw new LocalEvents.BatchUpdateCountException("campaign_projection_task.appendBatch length mismatch");
        }
        for (int i = 0; i < counts.length; i++) {
            if (counts[i] < 0) {
                throw new LocalEvents.BatchUpdateCountException("campaign_projection_task.appendBatch unknown count=" + counts[i]);
            }
        }
        wakeAfterCommit();
    }

    private void wakeAfterCommit() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() { wake(); }
            });
        }
    }

    long append(CampaignRuntime.Route route,long reservation,String target) {
        appendNoLookup(route, reservation, target);
        return db.queryForObject("""
                SELECT task_id FROM campaign_projection_task WHERE epoch=? AND reservation_id=? AND target=?
                """,Long.class,route.epoch(),reservation,target);
    }

    void reject(CampaignRuntime.Route route,long reservation,String reason) {
        CampaignReservations.requireOne(db.update("""
                UPDATE campaign_intent SET state='REJECTED',reason=?,next_check_at=NULL
                 WHERE reservation_id=? AND state='QUEUED'
                """,reason,reservation));
        append(route,reservation,"RELEASED");
        var bucket=db.queryForObject("SELECT queue_bucket FROM campaign_intent WHERE reservation_id=?",Integer.class,reservation);
        runtime.releaseQueueSlot(route,reservation,bucket);
        if ("QUEUE_EXPIRED".equals(reason)) afterCommitCount("ai.campaign.intent.expired");
        if ("CAMPAIGN_SOLD_OUT".equals(reason)) {
            runtime.invalidateAfterCommit(route.campaign());
            afterCommitCount("ai.campaign.stock.diff");
        }
    }

    boolean repairQueueCount(long campaign,long epoch) {
        return repairQueueCount(campaign,epoch,false);
    }

    private boolean repairQueueCount(long campaign,long epoch,boolean scheduled) {
        var work=scheduled ? CampaignDbBudget.Work.PRESSURE : CampaignDbBudget.Work.QUEUE;
        return Boolean.TRUE.equals(budget.runWithPermit(work,() -> tx.execute(status -> {
            var current=scheduled ? runtime.tryLock(campaign) : runtime.lock(campaign);
            if (current==null || current.mode()!=CampaignRuntime.Mode.REDIS_MQ || current.epoch()!=epoch ||
                    "REBUILDING".equals(current.state()) || "PREPARING".equals(current.state()) ||
                    (scheduled && !current.open())) return false;
            String reason=scheduled ? "Scheduled queue count mismatch" : "Queue slot release failed";
            if (!runtime.reconcileQueueCountAndPause(current,"queue-recovery",reason)) return false;
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() {
                    LOG.warn("Campaign queue count repaired campaign={} epoch={} reason={}",campaign,epoch,reason);
                    meters.counter("ai.campaign.queue.count.repaired").increment();
                }
            });
            return true;
        })));
    }

    @Scheduled(fixedDelayString="${ai.campaign.queue-count.scan-ms:15000}",scheduler="campaignAdmissionScheduler")
    void scanQueueCounts() {
        record Candidate(long campaign,long epoch) {}
        try {
            var candidates=budget.runWithPermit(CampaignDbBudget.Work.PRESSURE,() -> db.query("""
                    SELECT c.campaign_id,c.epoch,
                           IF(a.bucket_count>1,(SELECT SUM(b.queued) FROM campaign_queue_bucket b
                               WHERE b.campaign_id=c.campaign_id AND b.epoch=c.epoch),a.queued) AS total_queued,
                           (SELECT COUNT(*) FROM campaign_intent i
                            WHERE i.campaign_id=c.campaign_id AND i.epoch=c.epoch AND i.state='QUEUED') AS actual,
                           IF(a.bucket_count>1,(SELECT COUNT(*) FROM campaign_queue_bucket b
                               WHERE b.campaign_id=c.campaign_id AND b.epoch=c.epoch),1) AS layout_size,a.bucket_count
                      FROM campaign_runtime c JOIN campaign s USING(campaign_id)
                      LEFT JOIN campaign_admission_control a USING(campaign_id,epoch)
                     WHERE c.mode='REDIS_MQ' AND c.state='OPEN' AND s.status='ACTIVE' AND s.end_at>UTC_TIMESTAMP(3)
                    HAVING total_queued IS NULL OR total_queued<>actual OR layout_size<>bucket_count
                     ORDER BY total_queued DESC,c.campaign_id LIMIT 16
                    """,(r,i) -> new Candidate(r.getLong(1),r.getLong(2))));
            for (var candidate : candidates) {
                try {
                    repairQueueCount(candidate.campaign(),candidate.epoch(),true);
                } catch (DataAccessException | TransactionException | RejectedExecutionException deferred) {
                    LOG.warn("Campaign queue count repair deferred campaign={} epoch={} type={}",
                            candidate.campaign(),candidate.epoch(),deferred.getClass().getSimpleName());
                }
            }
        } catch (DataAccessException | RejectedExecutionException deferred) {
            LOG.warn("Campaign queue count scan deferred type={}",deferred.getClass().getSimpleName());
        }
    }

    record Guard(String decision,Long task) {}
    private record Stored(long campaign,long epoch,String decision) {}

    Guard decide(CampaignRuntime.Route route,long reservation) {
        return budget.runWithPermit(CampaignDbBudget.Work.QUEUE,() -> tx.execute(status -> {
            var current = runtime.share(route.campaign());
            if (!current.matches(route) || "REBUILDING".equals(current.state())) return new Guard("UNKNOWN",null);
            boolean inserted = false;
            try {
                inserted = db.update("""
                        INSERT INTO campaign_hold_guard(reservation_id,campaign_id,epoch,decision)
                        VALUES (?,?,?,'ABORTED')
                        """,reservation,route.campaign(),route.epoch())==1;
            } catch (org.springframework.dao.DuplicateKeyException decided) {
                // The existing decision is read under its row lock.
            }
            var guard = db.queryForObject("""
                    SELECT campaign_id,epoch,decision FROM campaign_hold_guard WHERE reservation_id=? FOR UPDATE
                    """,(r,i) -> new Stored(r.getLong(1),r.getLong(2),r.getString(3)),reservation);
            if (guard.campaign()!=route.campaign() || guard.epoch()!=route.epoch()) return new Guard("MISMATCH",null);
            if ("ABORTED".equals(guard.decision())) {
                if (inserted) afterCommitCount("ai.campaign.guard.aborted");
                return new Guard("ABORTED",append(route,reservation,"RELEASED"));
            }
            var state = db.queryForList("""
                    SELECT i.state FROM campaign_intent i JOIN purchase_request p USING(purchase_no)
                     WHERE i.reservation_id=? AND i.campaign_id=? AND i.epoch=? AND p.reservation_id=i.reservation_id
                       AND p.admission_mode='REDIS_MQ' AND p.user_id=i.user_id
                    """,String.class,reservation,route.campaign(),route.epoch());
            if (state.isEmpty()) return new Guard("MISMATCH",null);
            return new Guard("COMMITTED",append(route,reservation,"QUEUED"));
        }));
    }

    void recover(CampaignRuntime.Route route,long reservation) {
        var decision = decide(route,reservation);
        if ("MISMATCH".equals(decision.decision())) {
            LOG.error("Campaign guard does not match durable purchase campaign={} reservation={}",route.campaign(),reservation);
            pause(route);
        } else if (decision.task()!=null) {
            process(decision.task());
        }
    }

    void pause(CampaignRuntime.Route route) {
        budget.runWithPermit(CampaignDbBudget.Work.QUEUE,() -> tx.execute(status -> {
            runtime.pause(route);
            return null;
        }));
    }

    private void afterCommitCount(String name) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCommit() { meters.counter(name).increment(); }
        });
    }

    record Task(long id,long campaign,long epoch,long reservation,String target,long version,int attempts) {}
    private record Claimed(Task task,CampaignQueueRedis.Projection projection,boolean stockMismatch) {}

    @Scheduled(fixedDelayString="${ai.campaign.projection.scan-ms:${ai.campaign.queue-projection-ms:500}}",
            scheduler="campaignProjectionScheduler")
    void wake() {
        scheduled.forEach(this::signal);
    }

    private void signal(AtomicBoolean worker) {
        if (!worker.compareAndSet(false,true)) return;
        try {
            scheduler.execute(() -> {
                boolean full;
                try {
                    full = drain();
                } finally {
                    worker.set(false);
                }
                if (full) signal(worker);
            });
        } catch (RejectedExecutionException stopped) {
            worker.set(false);
        }
    }

    boolean drain() {
        try {
            int remaining=workPerScan;
            while (remaining>0) {
                int processed=processBatch(null,Math.min(remaining,claimSize));
                if (processed==0) return false;
                remaining-=processed;
            }
            return true;
        } catch (RejectedExecutionException busy) {
            return false;
        } catch (DataAccessException | TransactionException unavailable) {
            LOG.warn("Campaign projection database unavailable type={}",unavailable.getClass().getSimpleName());
            return false;
        }
    }

    boolean process(Long taskId) {
        return processBatch(taskId,1)>0;
    }

    private record Result(Task task,String error) {}

    private int processBatch(Long taskId,int limit) {
        var wave = budget.runWithPermit(CampaignDbBudget.Work.QUEUE,() -> tx.execute(status -> claim(taskId,limit)));
        if (wave.isEmpty()) return 0;
        // Batch-check rebuild coverage once per distinct (campaign, epoch) instead of per task.
        record Scope(long campaign, long epoch) {}
        Set<Scope> coveredScopes = budget.runWithPermit(CampaignDbBudget.Work.QUEUE, () -> {
            var scopes = wave.stream().map(c -> new Scope(c.task().campaign(), c.task().epoch())).distinct().toList();
            var covered = new HashSet<Scope>();
            for (var scope : scopes) {
                if (isCovered(scope.campaign(), scope.epoch())) covered.add(scope);
            }
            return covered;
        });
        var results = new ArrayList<Result>(wave.size());
        var readyToApply = new ArrayList<Claimed>(wave.size());
        var batchCalls = new ArrayList<CampaignQueueRedis.BatchApply>(wave.size());
        for (var claimed : wave) {
            var task = claimed.task();
            if (coveredScopes.contains(new Scope(task.campaign(), task.epoch()))) continue;
            var route = new CampaignRuntime.Route(task.campaign(), CampaignRuntime.Mode.REDIS_MQ, task.epoch(), "OPEN");
            if (claimed.stockMismatch() || claimed.projection() == null) {
                String error = apply(claimed, route);
                if (error != null) meters.counter("ai.campaign.projection.retry", "reason", error).increment();
                results.add(new Result(task, error));
                continue;
            }
            readyToApply.add(claimed);
            batchCalls.add(new CampaignQueueRedis.BatchApply(route, claimed.projection()));
        }
        if (!readyToApply.isEmpty()) {
            List<CampaignQueueRedis.Result> outcomes = null;
            try {
                outcomes = redis.applyBatch(batchCalls);
            } catch (DataAccessException failure) {
                // Pause once per distinct route if pipeline failed.
                var paused = new HashSet<Scope>();
                for (int i = 0; i < readyToApply.size(); i++) {
                    var task = readyToApply.get(i).task();
                    var route = batchCalls.get(i).route();
                    if (paused.add(new Scope(task.campaign(), task.epoch()))) {
                        projectionFault(route, task, "REDIS_UNAVAILABLE");
                    }
                    meters.counter("ai.campaign.projection.retry", "reason", "REDIS_UNAVAILABLE").increment();
                    results.add(new Result(task, "REDIS_UNAVAILABLE"));
                }
            }
            if (outcomes != null) {
                for (int i = 0; i < readyToApply.size(); i++) {
                    var task = readyToApply.get(i).task();
                    var route = batchCalls.get(i).route();
                    var outcome = outcomes.get(i);
                    String error = outcome == CampaignQueueRedis.Result.OK ? null : projectionFault(route, task, outcome.name());
                    if (error != null) meters.counter("ai.campaign.projection.retry", "reason", error).increment();
                    results.add(new Result(task, error));
                }
            }
        }
        if (results.isEmpty()) return wave.size();
        try {
            budget.runWithPermit(CampaignDbBudget.Work.QUEUE,() -> tx.execute(status -> {
                var batchArgs = new ArrayList<Object[]>(results.size());
                for (var result : results) {
                    var task = result.task();
                    String error = result.error();
                    int delay = "DB_BUDGET_BUSY".equals(error) ? 1 : Math.min(60, 1 << Math.min(6, task.attempts()));
                    batchArgs.add(new Object[]{error == null ? "DONE" : "PENDING", error, delay, task.id(), task.version()});
                }
                db.batchUpdate("""
                        UPDATE campaign_projection_task SET state=?,lease_until=NULL,last_error=?,
                               next_check_at=TIMESTAMPADD(SECOND,?,UTC_TIMESTAMP(3))
                         WHERE task_id=? AND state='RUNNING' AND lease_version=? AND lease_until>UTC_TIMESTAMP(3)
                        """, batchArgs);
                return null;
            }));
        } catch (RejectedExecutionException busy) {
            meters.counter("ai.campaign.projection.retry","reason","DB_BUDGET_BUSY").increment();
            throw busy;
        } catch (DataAccessException | TransactionException unavailable) {
            meters.counter("ai.campaign.projection.retry","reason","DATABASE_UNAVAILABLE").increment();
            throw unavailable;
        }
        return wave.size();
    }

    private String apply(Claimed claimed,CampaignRuntime.Route route) {
        if (claimed.stockMismatch() || claimed.projection()==null) {
            try {
                pause(route);
            } catch (RejectedExecutionException busy) {
                return "DB_BUDGET_BUSY";
            } catch (DataAccessException | TransactionException unavailable) {
                return "DATABASE_UNAVAILABLE";
            }
            if (claimed.projection()==null) return "BUSINESS_MISMATCH";
        }
        CampaignQueueRedis.Result result;
        try {
            result = redis.apply(route,claimed.projection());
        } catch (DataAccessException failure) {
            return projectionFault(route,claimed.task(),"REDIS_UNAVAILABLE");
        }
        return result==CampaignQueueRedis.Result.OK ? null : projectionFault(route,claimed.task(),result.name());
    }

    private String projectionFault(CampaignRuntime.Route route,Task task,String reason) {
        LOG.warn("Campaign projection fault campaign={} task={} reason={}",task.campaign(),task.id(),reason);
        try {
            pause(route);
        } catch (RejectedExecutionException | DataAccessException | TransactionException unavailable) {
            LOG.warn("Campaign projection pause deferred campaign={} epoch={} type={}",route.campaign(),route.epoch(),
                    unavailable.getClass().getSimpleName());
        }
        return reason;
    }

    private void finish(Task task,String error) {
        int delay = "DB_BUDGET_BUSY".equals(error) ? 1 : Math.min(60,1<<Math.min(6,task.attempts()));
        db.update("""
                UPDATE campaign_projection_task SET state=?,lease_until=NULL,last_error=?,
                       next_check_at=TIMESTAMPADD(SECOND,?,UTC_TIMESTAMP(3))
                 WHERE task_id=? AND state='RUNNING' AND lease_version=? AND lease_until>UTC_TIMESTAMP(3)
                """,error==null ? "DONE" : "PENDING",error,delay,
                task.id(),task.version());
    }

    private List<Claimed> claim(Long taskId,int limit) {
        String select = """
                SELECT t.task_id,t.campaign_id,t.epoch,t.reservation_id,t.target,t.lease_version,t.attempts
                  FROM campaign_projection_task t WHERE t.state=? AND t.next_check_at<=UTC_TIMESTAMP(3)
                   AND NOT EXISTS(SELECT 1 FROM campaign_rebuild_attempt a WHERE a.campaign_id=t.campaign_id
                                   AND a.state='COMMITTED' AND a.source_epoch>=t.epoch)
                   AND NOT EXISTS(SELECT 1 FROM campaign_runtime c WHERE c.campaign_id=t.campaign_id AND c.state='REBUILDING')
                """;
        List<Task> rows = List.of();
        for (String state : List.of("RUNNING","PENDING")) {
            String suffix = taskId == null ? "" : " AND task_id=?";
            Object[] args = taskId == null ? new Object[]{state,limit} : new Object[]{state,taskId,limit};
            rows = db.query(select+suffix+" ORDER BY next_check_at,task_id LIMIT ? FOR UPDATE SKIP LOCKED",
                    (r,i) -> new Task(r.getLong(1),r.getLong(2),r.getLong(3),r.getLong(4),r.getString(5),
                            r.getLong(6)+1,r.getInt(7)+1),args);
            if (!rows.isEmpty()) break;
        }
        if (rows.isEmpty()) return List.of();
        var updateArgs = new ArrayList<Object[]>(rows.size());
        for (var result : rows) {
            updateArgs.add(new Object[]{result.version(), result.attempts(), result.id()});
        }
        int[] updated = db.batchUpdate("""
                UPDATE campaign_projection_task SET state='RUNNING',lease_version=?,attempts=?,
                       lease_until=UTC_TIMESTAMP(3)+INTERVAL 15 SECOND,
                       next_check_at=UTC_TIMESTAMP(3)+INTERVAL 15 SECOND WHERE task_id=?
                """, updateArgs);
        for (int count : updated) CampaignReservations.requireOne(count);
        return readBusinessBatch(rows);
    }

    private boolean isCovered(long campaign, long epoch) {
        return Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM campaign_rebuild_attempt WHERE campaign_id=? AND state='COMMITTED' AND source_epoch>=?)
                """,Boolean.class,campaign,epoch));
    }

    private List<Claimed> readBusinessBatch(List<Task> tasks) {
        record Proof(long taskId,Long purchase,Long user,String intent,String reason,Long durablePurchase,boolean ownerMatches,
                     Long formalPurchase,boolean formalOwnerMatches,String formalState,String guard) {}
        String placeholders = String.join(",", Collections.nCopies(tasks.size(), "?"));
        Object[] ids = tasks.stream().map(Task::id).toArray();
        Map<Long, Proof> proofs = new HashMap<>(tasks.size() * 2);
        db.query("""
                SELECT t.task_id,i.purchase_no,i.user_id,i.state,i.reason,p.purchase_no,
                       p.purchase_no=i.purchase_no AND p.user_id=i.user_id AND p.admission_mode='REDIS_MQ',
                       r.purchase_no,r.purchase_no=i.purchase_no AND r.user_id=i.user_id,r.status,g.decision
                  FROM campaign_projection_task t
                  LEFT JOIN campaign_intent i ON i.reservation_id=t.reservation_id AND i.campaign_id=t.campaign_id
                  LEFT JOIN purchase_request p ON p.reservation_id=t.reservation_id
                  LEFT JOIN campaign_reservation r ON r.reservation_id=t.reservation_id AND r.campaign_id=t.campaign_id
                  LEFT JOIN campaign_hold_guard g ON g.reservation_id=t.reservation_id AND g.campaign_id=t.campaign_id
                    AND g.epoch=t.epoch
                 WHERE t.task_id IN (""" + placeholders + ")",
                r -> {
                    var proof = new Proof(r.getLong(1), r.getObject(2, Long.class), r.getObject(3, Long.class),
                            r.getString(4), r.getString(5), r.getObject(6, Long.class), r.getBoolean(7),
                            r.getObject(8, Long.class), r.getBoolean(9), r.getString(10), r.getString(11));
                    proofs.put(proof.taskId(), proof);
                }, ids);
        var wave = new ArrayList<Claimed>(tasks.size());
        for (var task : tasks) {
            var proof = proofs.get(task.id());
            if (proof == null) {
                wave.add(new Claimed(task, null, false));
                continue;
            }
            boolean valid = proof.ownerMatches() && switch (task.target()) {
                case "QUEUED" -> true;
                case "CONFIRMED" -> "CONFIRMED".equals(proof.intent()) && proof.formalOwnerMatches();
                case "SOLD" -> proof.formalOwnerMatches() && "SOLD".equals(proof.formalState());
                case "RELEASED" -> ("REJECTED".equals(proof.intent()) && proof.formalPurchase()==null)
                        || (proof.formalOwnerMatches() && "RELEASED".equals(proof.formalState()));
                default -> false;
            };
            boolean orphan = proof.purchase()==null && proof.durablePurchase()==null && proof.formalPurchase()==null
                    && "ABORTED".equals(proof.guard()) && "RELEASED".equals(task.target());
            var projection = valid || orphan
                    ? new CampaignQueueRedis.Projection(task.reservation(),task.target(),proof.purchase(),proof.user()) : null;
            wave.add(new Claimed(task,projection,"CAMPAIGN_SOLD_OUT".equals(proof.reason())));
        }
        return wave;
    }
}
