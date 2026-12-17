package com.lingcanvas.ai.creation;

import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.ApplicationEventPublisherAware;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import static com.lingcanvas.ai.trade.Trade.*;

/** Short database transitions. Only the deterministic, local provider may resume an interrupted render. */
@Component
class TaskQueue implements ApplicationEventPublisherAware {
    record SlotReleased(long provider) {}
    private ApplicationEventPublisher publisher;

    @Override
    public void setApplicationEventPublisher(ApplicationEventPublisher publisher) {
        this.publisher=publisher;
    }
    record Claim(long task, long user, long amount, long attempt, long version, String prompt, boolean delivering, long provider, String upstream) {
        Claim onProvider(long selected) {
            return new Claim(task,user,amount,attempt,version,prompt,delivering,selected,upstream);
        }
        String key() { return "ai-assets/" + user + "/" + task + "/" + attempt + "/image-0.png"; }
    }
    record Output(byte[] png, byte[] digest, boolean verified, int failures) {}
    private record Slot(int number, boolean free, long version) {}

    private static final int LEASE_SECONDS = 90;
    // Divisible by each supported weight, so persisted position updates use integers.
    static final int DISPATCH_STRIDE = 840;
    private static final long LOCAL_PROVIDER = 401;
    private static final List<String> RETRY_PHASES = List.of("DELIVERING", "RUNNING", "SUBMITTING");
    private final AtomicInteger retryCursor = new AtomicInteger();
    private final String worker = UUID.randomUUID().toString();
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final TaskCredits credits;
    private final CostBudget budget;
    private final WanConcurrency wanConcurrency;
    private final int maxWait;
    private final WanClient wan;
    private final boolean fairLocal;
    private final int liveUserLimit;
    private final DispatchScope scope;
    private final ModelDispatch models;
    private final ProviderRouting routing;
    private final ProviderBreaker breaker;

    TaskQueue(JdbcTemplate db, TransactionTemplate transactions, TaskCredits credits, CostBudget budget,
              WanConcurrency wanConcurrency,int maxWait,WanClient wan,boolean fairLocal,int liveUserLimit) {
        this(db,transactions,credits,budget,wanConcurrency,maxWait,wan,fairLocal,liveUserLimit,
                new DispatchScope(db,"PROVIDER"),new ModelDispatch(db),null);
    }

    @Autowired
    TaskQueue(JdbcTemplate db, TransactionTemplate transactions, TaskCredits credits, CostBudget budget,
              WanConcurrency wanConcurrency,
              @Value("${ai.creation.queue-seconds:300}") int maxWait, WanClient wan,
              @Value("${AI_CREATION_FAIR_DISPATCH:true}") boolean fairLocal,
              @Value("${AI_LIVE_USER_LIMIT:2}") int liveUserLimit,
              DispatchScope scope,ModelDispatch models,ProviderRouting routing) {
        this.wan = wan;
        if (maxWait <= 0 || liveUserLimit <= 0) throw new IllegalArgumentException("Invalid queue limits");
        this.db = db;
        this.tx = new TransactionTemplate(transactions.getTransactionManager());
        this.tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.credits = credits;
        this.budget = budget;
        this.wanConcurrency = wanConcurrency;
        this.maxWait = maxWait;
        this.fairLocal = fairLocal;
        this.liveUserLimit = liveUserLimit;
        this.scope=scope;
        this.models=models;
        this.routing=routing;
        this.breaker=new ProviderBreaker(db);
    }

    static long localArrival(JdbcTemplate db) {
        // Capture one round of lead time at admission. Later arrivals cannot keep resetting
        // to the position of the oldest ready user, even when the queue never empties.
        return Math.addExact(db.queryForObject("""
                SELECT virtual_position FROM creation_dispatch_clock WHERE provider_id=?
                """,Long.class,LOCAL_PROVIDER),DISPATCH_STRIDE);
    }

    /** An unavailable route must not prevent timeout or cancellation from releasing the freeze. */
    @Scheduled(fixedDelayString = "${ai.creation.expiry-scan-ms:3000}")
    int expireQueued() {
        return tx.execute(status -> {
            var expired = db.query("""
                    SELECT task_id,user_id,cost_credits FROM creation_task
                     WHERE status='QUEUED' AND created_at<=TIMESTAMPADD(SECOND,?,UTC_TIMESTAMP(3))
                     ORDER BY next_run_at,task_id LIMIT 16 FOR UPDATE SKIP LOCKED
                    """, (r, i) -> new long[]{r.getLong(1), r.getLong(2), r.getLong(3)}, -maxWait);
            for (long[] row : expired) {
                requireOne(db.update("""
                        UPDATE creation_task SET status='FAILED',failure_code=?,terminal_at=UTC_TIMESTAMP(3)
                         WHERE task_id=? AND status='QUEUED'
                        """,TaskFailure.QUEUE_TIMEOUT.name(),row[0]));
                credits.settle(row[1], row[0], row[2], false);
            }
            return expired.size();
        });
    }

    Claim next() {
        try {
            return claimNext();
        } catch (CannotAcquireLockException conflict) {
            if (!(conflict.getMostSpecificCause() instanceof SQLException sql) || sql.getErrorCode() != 1213
                    || TransactionSynchronizationManager.isActualTransactionActive()) throw conflict;
            // InnoDB rolled back the claim. Retry in a fresh transaction before any provider I/O.
            return claimNext();
        }
    }

    private Claim claimNext() {
        var initial=tx.execute(status -> {
            var retry = nextRetry();
            Claim c = retry==null ? null : retry.claim();
            if (c!=null && c.provider()==402 && !c.delivering() && retry.lostWorker()) {
                isolate(c);
            }
            if (c==null && (scope.model() || !scope.permitsNewWork())) return null;
            if (c == null && wan.user > 0) c = reserve(402);
            if (c == null) c = reserve(401);
            return assign(c,retry!=null,status);
        });
        if (initial!=null || !scope.model()) return initial;
        var candidates=models.readyModels(maxWait,wan.user>0,routing==null ? "401" : routing.demoProviders());
        if (candidates.isEmpty()) return null;
        int limit=16/candidates.size();
        for (long model : candidates) {
            var claimed=tx.execute(status -> {
                if (!scope.permitsNewWork()) return null;
                return assign(models.reserve(model,limit,maxWait,wan,this::reserveModelSlot),false,status);
            });
            if (claimed!=null) return claimed;
        }
        return null;
    }

    private Claim assign(Claim claim,boolean retry,TransactionStatus status) {
        if (claim==null) return null;
        int assigned=db.update("""
                UPDATE creation_task SET worker_id=?,lease_version=?,heartbeat_at=UTC_TIMESTAMP(3),
                       lease_until=TIMESTAMPADD(SECOND,?,UTC_TIMESTAMP(3))
                 WHERE task_id=? AND current_attempt_id=?
                   AND (? OR (created_at>TIMESTAMPADD(SECOND,?,UTC_TIMESTAMP(3))
                       AND next_run_at<=UTC_TIMESTAMP(3)))
                """,worker,claim.version(),LEASE_SECONDS,claim.task(),claim.attempt(),retry,-maxWait);
        if (assigned!=1) {
            if (retry) throw new IllegalStateException("Task changed during lease recovery");
            // Slot, attempt, budget and both kinds of fairness progress roll back together.
            status.setRollbackOnly();
            return null;
        }
        if (!retry && routing!=null && !routing.active()) routing.record(claim);
        return claim;
    }

    private record Retry(Claim claim,boolean lostWorker) {}

    private Retry nextRetry() {
        // A single status keeps ORDER BY on ix_lease. A cross-status filesort locks the whole backlog.
        int first = Math.floorMod(retryCursor.getAndIncrement(), RETRY_PHASES.size());
        for (int offset=0; offset<RETRY_PHASES.size(); offset++) {
            String phase = RETRY_PHASES.get((first+offset)%RETRY_PHASES.size());
            var retries = db.query("""
                    SELECT t.task_id,t.user_id,t.cost_credits,t.current_attempt_id,t.lease_version,
                           t.params->>'$.prompt',t.status,a.provider_id,a.upstream_task_id,t.worker_id
                      FROM creation_task t FORCE INDEX (ix_lease)
                      STRAIGHT_JOIN task_attempt a ON a.attempt_id=t.current_attempt_id
                        AND a.task_id=t.task_id AND a.status=t.status
                     WHERE t.status=? AND (t.status='DELIVERING' OR (t.status='SUBMITTING' AND a.provider_id<>402)
                         OR (t.status='RUNNING' AND a.provider_id=402 AND a.upstream_task_id IS NOT NULL))
                       AND (t.lease_until IS NULL OR t.lease_until<=UTC_TIMESTAMP(3))
                     ORDER BY t.lease_until,t.task_id LIMIT 1 FOR UPDATE OF t SKIP LOCKED
                    """, (r, i) -> new Retry(new Claim(r.getLong(1), r.getLong(2), r.getLong(3), r.getLong(4),
                    r.getLong(5)+1, r.getString(6), "DELIVERING".equals(r.getString(7)),r.getLong(8),r.getString(9)),
                    r.getString(10)!=null), phase);
            if (!retries.isEmpty()) return retries.get(0);
        }
        return null;
    }

    private Claim reserve(long provider) {
        if (provider==LOCAL_PROVIDER && fairLocal) {
            long position=db.queryForObject("""
                    SELECT virtual_position FROM creation_dispatch_clock WHERE provider_id=? FOR UPDATE
                    """,Long.class,provider);
            var job=nextFairLocal(position);
            if (job==null) return null;
            var claimed=reserveSlot(job.claim());
            if (claimed!=null) advanceFairLocal(position,job.arrival(),claimed.user());
            return claimed;
        }
        var jobs = db.query("""
                SELECT t.task_id,t.user_id,t.cost_credits,t.lease_version,t.params->>'$.prompt'
                  FROM creation_task t JOIN ai_model_route r ON r.model_id=t.model_id
                 WHERE t.status='QUEUED' AND t.next_run_at<=UTC_TIMESTAMP(3)
                   AND t.created_at>TIMESTAMPADD(SECOND,?,UTC_TIMESTAMP(3))
                   AND r.provider_id=? AND r.upstream_model=? AND r.status='ACTIVE'
                   AND ((?=402 AND t.model_id=302 AND t.user_id=? AND t.params->>'$.workspace'=?) OR (?=401 AND t.model_id<>302))
                   AND (t.model_id=302 OR NOT EXISTS (SELECT 1 FROM task_attempt a WHERE a.task_id=t.task_id AND a.provider_id=401))
                 ORDER BY t.next_run_at,t.task_id LIMIT 1 FOR UPDATE OF t SKIP LOCKED FOR SHARE OF r
                """, (r, i) -> new Claim(r.getLong(1), r.getLong(2), r.getLong(3), id(newId()),
                r.getLong(4)+1, r.getString(5), false, provider, null), -maxWait, provider,
                provider == 402 ? WanClient.MODEL : "demo-illustration-v1", provider, wan.user, wan.workspace, provider);
        return jobs.isEmpty() ? null : reserveSlot(jobs.get(0));
    }

    private record RankedClaim(Claim claim,long arrival) {}

    private RankedClaim nextFairLocal(long clock) {
        // Aggregate before joining positions. The sorted input is one row per ready user.
        var users=db.queryForList("""
                SELECT q.user_id FROM (
                    SELECT t.user_id,MIN(t.dispatch_arrival) AS arrival,MIN(t.next_run_at) AS ready_at
                      FROM creation_task t JOIN ai_model_route r ON r.model_id=t.model_id AND r.provider_id=401
                     WHERE t.status='QUEUED' AND t.next_run_at<=UTC_TIMESTAMP(3)
                       AND t.created_at>TIMESTAMPADD(SECOND,?,UTC_TIMESTAMP(3))
                       AND t.model_id<>302 AND r.upstream_model='demo-illustration-v1' AND r.status='ACTIVE'
                       AND NOT EXISTS (SELECT 1 FROM task_attempt a WHERE a.task_id=t.task_id AND a.provider_id=401)
                     GROUP BY t.user_id
                ) q LEFT JOIN creation_dispatch_user u ON u.provider_id=401 AND u.user_id=q.user_id
                ORDER BY GREATEST(COALESCE(u.next_position,0),q.arrival,?),q.ready_at,q.user_id
                """,Long.class,-maxWait,clock);
        for (long user:users) {
            var jobs=db.query("""
                    SELECT t.task_id,t.user_id,t.cost_credits,t.lease_version,t.params->>'$.prompt',t.dispatch_arrival
                      FROM creation_task t FORCE INDEX (ix_dispatch_user)
                      STRAIGHT_JOIN ai_model_route r ON r.model_id=t.model_id AND r.provider_id=401
                     WHERE t.user_id=? AND t.status='QUEUED' AND t.next_run_at<=UTC_TIMESTAMP(3)
                       AND t.created_at>TIMESTAMPADD(SECOND,?,UTC_TIMESTAMP(3))
                       AND t.model_id<>302 AND r.upstream_model='demo-illustration-v1' AND r.status='ACTIVE'
                       AND NOT EXISTS (SELECT 1 FROM task_attempt a WHERE a.task_id=t.task_id AND a.provider_id=401)
                     ORDER BY t.next_run_at,t.task_id LIMIT 1 FOR UPDATE OF t SKIP LOCKED FOR SHARE OF r
                    """,(r,i)->new RankedClaim(new Claim(r.getLong(1),r.getLong(2),r.getLong(3),id(newId()),
                    r.getLong(4)+1,r.getString(5),false,LOCAL_PROVIDER,null),r.getLong(6)),user,-maxWait);
            if (!jobs.isEmpty()) return jobs.get(0);
        }
        return null;
    }

    private void advanceFairLocal(long clock,long arrival,long user) {
        db.update("""
                INSERT INTO creation_dispatch_user(provider_id,user_id) VALUES (?,?)
                ON DUPLICATE KEY UPDATE user_id=user_id
                """,LOCAL_PROVIDER,user);
        record UserPosition(long next,int weight) {}
        var position=db.queryForObject("""
                SELECT next_position,dispatch_weight FROM creation_dispatch_user
                 WHERE provider_id=? AND user_id=? FOR UPDATE
                """,(r,i)->new UserPosition(r.getLong(1),r.getInt(2)),LOCAL_PROVIDER,user);
        long start=Math.max(Math.max(clock,arrival),position.next());
        requireOne(db.update("UPDATE creation_dispatch_user SET next_position=? WHERE provider_id=? AND user_id=?",
                Math.addExact(start,DISPATCH_STRIDE/position.weight()),LOCAL_PROVIDER,user));
        if (start>clock) {
            requireOne(db.update("UPDATE creation_dispatch_clock SET virtual_position=? WHERE provider_id=?",start,LOCAL_PROVIDER));
        }
    }

    private Claim reserveSlot(Claim c) {
        return reserveSlot(c,0,null);
    }

    private Claim reserveModelSlot(long model,Claim claim) {
        if (routing==null || !routing.active()) {
            return routeEnabled(model,claim) && (model==302 || !tried(claim)) ? reserveSlot(claim) : null;
        }
        if (model!=302 && db.queryForObject("""
                SELECT COUNT(*) FROM creation_task FORCE INDEX(ix_dispatch_user)
                 WHERE user_id=? AND status='SUBMITTING' AND model_id=?
                """,Integer.class,claim.user(),model)>=liveUserLimit) return null;

        var plan=routing.plan(claim,model);
        for (var candidate : plan.policy().rank(plan.candidates())) {
            Claim selected=claim.onProvider(candidate.providerId());
            if (!routeEnabled(model,selected)) continue;
            Claim reserved=reserveSlot(selected,model,plan);
            if (reserved!=null) return reserved;
        }
        return null;
    }

    private boolean routeEnabled(long model,Claim claim) {
        return !db.queryForList("""
                SELECT r.provider_id FROM ai_model_route r
                 WHERE r.model_id=? AND r.provider_id=? AND r.status='ACTIVE' AND r.upstream_model=? FOR SHARE
                """,Long.class,model,claim.provider(),model==302 ? WanClient.MODEL : "demo-illustration-v1").isEmpty();
    }

    private boolean tried(Claim claim) {
        return Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM task_attempt WHERE task_id=? AND provider_id=?)
                """,Boolean.class,claim.task(),claim.provider()));
    }

    private Claim reserveSlot(Claim c,long model,ProviderRouting.Plan plan) {
        long provider=c.provider();
        // Hold the limit stable. Lock all slots in one order, including those above a lowered limit.
        var limits = db.query("""
                SELECT concurrency_limit FROM ai_provider WHERE provider_id=? AND status='ACTIVE' FOR SHARE
                """, (r, i) -> r.getInt(1), provider);
        if (limits.isEmpty() || limits.get(0) <= 0) return null;
        int limit = limits.get(0);
        List<Slot> slots = db.query("""
                SELECT slot_no,status,version FROM provider_slot WHERE provider_id=? ORDER BY slot_no FOR UPDATE
                """, (r, i) -> new Slot(r.getInt(1), "FREE".equals(r.getString(2)),r.getLong(3)), provider);
        var window=provider==402 ? wanConcurrency.window(limit) : null;
        int effectiveLimit=window==null ? limit : window.limit();
        if (slots.stream().filter(s -> !s.free()).count() >= effectiveLimit) return null;
        // Any free configured slot can be used. A busy higher-numbered slot counts against the same window.
        var slot = slots.stream().filter(s -> s.free() && s.number() >= 1 && s.number() <= limit).findFirst();
        if (slot.isEmpty()) return null;
        // The channel slot locks serialize personal binding changes across workers.
        if (provider == 402 && db.queryForObject("SELECT COUNT(*) FROM live_user_slot WHERE user_id=?",
                Integer.class, c.user()) >= liveUserLimit) return null;
        var breakerState=plan==null ? null : breaker.lock(provider);
        if (plan!=null && (breakerState==null || !breakerState.permitsClaim())) return null;
        if (provider==402 && !budget.reserve(c)) {
            delayForBudget(c.task());
            return null;
        }
        int attemptNo = db.queryForObject("""
                SELECT COALESCE(MAX(attempt_no),0)+1 FROM task_attempt WHERE task_id=?
                """, Integer.class, c.task());
        db.update("""
                INSERT INTO task_attempt(attempt_id,task_id,attempt_no,provider_id,status)
                VALUES (?,?,?,?,'SUBMITTING')
                """, c.attempt(), c.task(), attemptNo, provider);
        if (provider == 402) {
            db.update("INSERT INTO wan_submission(attempt_id,workspace,throttle_epoch) VALUES (?,?,?)",
                    c.attempt(),wan.workspace,window.epoch());
            db.update("INSERT INTO live_user_slot(user_id,slot_no,attempt_id) VALUES (?,?,?)",
                    c.user(),slot.get().number(),c.attempt());
        }
        requireOne(db.update("""
                UPDATE provider_slot SET task_id=?,attempt_id=?,status='OCCUPIED',
                       occupied_at=UTC_TIMESTAMP(3),version=version+1
                 WHERE provider_id=? AND slot_no=? AND version=? AND status='FREE'
                """, c.task(), c.attempt(), provider, slot.get().number(),slot.get().version()));
        requireOne(db.update("""
                UPDATE creation_task SET status='SUBMITTING',current_attempt_id=?
                 WHERE task_id=? AND status='QUEUED'
                """, c.attempt(), c.task()));
        if (plan!=null) {
            routing.recordActive(c,model,window==null ? null : window.epoch(),breaker.claim(c,breakerState),plan);
        }
        return c;
    }

    void wanSucceeded(Claim c) {
        wanConcurrency.succeeded(c.attempt());
        breaker.feedback(c,ProviderBreaker.Feedback.SUCCESS);
    }

    void wanThrottled(Claim c) {
        wanConcurrency.throttled(c.attempt());
    }

    void providerFeedback(Claim c,ProviderBreaker.Feedback outcome) {
        breaker.feedback(c,outcome);
    }

    boolean permitsProviderAuthorization(Claim c) {
        return breaker.permitsAuthorization(c);
    }

    private void delayForBudget(long task) {
        requireOne(db.update("""
                UPDATE creation_task SET next_run_at=UTC_TIMESTAMP(3)+INTERVAL 30 SECOND
                 WHERE task_id=? AND status='QUEUED'
                """, task));
    }

    void deferUnsent(Claim c) {
        requeue(c, "SUBMITTING", 30);
    }

    boolean canRetryAfter(Claim c, int seconds) {
        return Boolean.TRUE.equals(db.queryForObject("""
                SELECT TIMESTAMPADD(SECOND,?,UTC_TIMESTAMP(3))<TIMESTAMPADD(SECOND,?,created_at)
                  FROM creation_task WHERE task_id=?
                """, Boolean.class, seconds, maxWait, c.task()));
    }

    void requeue(Claim c, String phase, int seconds) {
        requireOne(db.update("UPDATE task_attempt SET status='FAILED' WHERE attempt_id=? AND status=?",
                c.attempt(), phase));
        requireOne(db.update("""
                UPDATE creation_task SET status='QUEUED',current_attempt_id=NULL,worker_id=NULL,lease_until=NULL,
                       next_run_at=TIMESTAMPADD(SECOND,?,UTC_TIMESTAMP(3))
                 WHERE task_id=? AND current_attempt_id=? AND status=?
                """, seconds, c.task(), c.attempt(), phase));
        release(c);
    }

    boolean owns(Claim c, String phase) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            return tx.execute(s -> ownsLocked(c,phase));
        }
        return ownsLocked(c,phase);
    }

    private boolean ownsLocked(Claim c,String phase) {
        // MySQL evaluates UTC_TIMESTAMP at statement start, before a possible row lock wait.
        var locked = db.queryForList("""
                SELECT status FROM creation_task WHERE task_id=? AND current_attempt_id=?
                 AND worker_id=? AND lease_version=? FOR UPDATE
                """,String.class,c.task(),c.attempt(),worker,c.version());
        return !locked.isEmpty() && (phase==null || phase.equals(locked.get(0)))
                && Boolean.TRUE.equals(db.queryForObject("""
                    SELECT lease_until>UTC_TIMESTAMP(3) FROM creation_task WHERE task_id=? FOR UPDATE
                    """,Boolean.class,c.task()));
    }

    boolean renew(Claim c) {
        return tx.execute(s -> ownsLocked(c,null) && db.update("""
                UPDATE creation_task SET heartbeat_at=UTC_TIMESTAMP(3),
                       lease_until=TIMESTAMPADD(SECOND,?,UTC_TIMESTAMP(3))
                 WHERE task_id=? AND current_attempt_id=? AND worker_id=? AND lease_version=?
                   AND lease_until>UTC_TIMESTAMP(3) AND status IN ('SUBMITTING','RUNNING','DELIVERING')
                """,LEASE_SECONDS,c.task(),c.attempt(),worker,c.version())==1);
    }

    // The task is already locked. Execute this after writes that may have waited on other rows.
    boolean advanceWorker(Claim c, String from, String to, boolean keepWorker, Integer delay,
                          TransactionStatus transaction) {
        return advanceWorker(c, from, to, keepWorker, delay, null, transaction);
    }

    private boolean advanceWorker(Claim c, String from, String to, boolean keepWorker, Integer delay,
                                  TaskFailure failure, TransactionStatus transaction) {
        int changed = db.update("""
                UPDATE creation_task SET status=?,failure_code=?,worker_id=IF(?,worker_id,NULL),
                       lease_until=TIMESTAMPADD(SECOND,?,UTC_TIMESTAMP(3)),
                       terminal_at=IF(? IN ('SUCCEEDED','FAILED','CANCELLED'),UTC_TIMESTAMP(3),terminal_at)
                 WHERE task_id=? AND current_attempt_id=? AND status=?
                   AND worker_id=? AND lease_version=? AND lease_until>UTC_TIMESTAMP(3)
                """, to, failure == null ? null : failure.name(), keepWorker, delay, to,
                c.task(), c.attempt(), from, worker, c.version());
        if (changed==1) return true;
        transaction.setRollbackOnly();
        return false;
    }

    boolean startDelivery(Claim c, String phase, TransactionStatus transaction) {
        return advanceWorker(c, phase, "DELIVERING", true, LEASE_SECONDS, transaction);
    }

    private boolean verifyWorker(Claim c, String phase, TransactionStatus transaction) {
        if (ownsLocked(c, phase)) return true;
        transaction.setRollbackOnly();
        return false;
    }

    record Binding(int number,long version,boolean isolated) {}

    Binding binding(Claim c) {
        return db.query("""
                SELECT slot_no,version,status FROM provider_slot
                 WHERE provider_id=? AND task_id=? AND attempt_id=? FOR UPDATE
                """,(r,i)->new Binding(r.getInt(1),r.getLong(2),"ISOLATED".equals(r.getString(3))),
                c.provider(),c.task(),c.attempt()).stream().findFirst().orElse(null);
    }

    void isolate(Claim c) {
        transition(c, "ISOLATED");
    }

    void monitor(Claim c) {
        transition(c, "OCCUPIED");
    }

    private void transition(Claim c,String state) {
        var slot = binding(c);
        if (slot==null) throw new IllegalStateException("Missing slot binding");
        if (!slot.isolated() && "OCCUPIED".equals(state)) return;
        requireOne(db.update("""
                UPDATE provider_slot SET status=?,version=version+1,
                       isolated_until=IF(?='ISOLATED',UTC_TIMESTAMP(3)+INTERVAL 60 SECOND,NULL)
                 WHERE provider_id=? AND slot_no=? AND task_id=? AND attempt_id=? AND version=?
                """,state,state,c.provider(),slot.number(),c.task(),c.attempt(),slot.version()));
    }

    void release(Claim c) {
        var slot = binding(c);
        if (slot==null) throw new IllegalStateException("Missing slot binding");
        requireOne(db.update("""
                UPDATE provider_slot SET task_id=NULL,attempt_id=NULL,status='FREE',
                       occupied_at=NULL,isolated_until=NULL,version=version+1
                 WHERE provider_id=? AND slot_no=? AND attempt_id=? AND task_id=? AND version=?
                """, c.provider(),slot.number(),c.attempt(),c.task(),slot.version()));
        if (c.provider() == 402) {
            requireOne(db.update("DELETE FROM live_user_slot WHERE user_id=? AND slot_no=? AND attempt_id=?",
                    c.user(),slot.number(),c.attempt()));
        }
        if (publisher!=null) publisher.publishEvent(new SlotReleased(c.provider()));
    }

    boolean stage(Claim c, byte[] png, byte[] digest) {
        ImagePayload.checkSize(png.length);
        return tx.execute(status -> {
            String phase = c.provider()==402 ? "DELIVERING" : "SUBMITTING";
            if (!owns(c, phase)) return false;
            db.update("INSERT INTO task_delivery(attempt_id,png,digest) VALUES (?,?,?)", c.attempt(), png, digest);
            if (c.provider()==402) {
                requireOne(db.update("UPDATE wan_submission SET result_url=NULL WHERE attempt_id=?", c.attempt()));
                return verifyWorker(c, phase, status);
            }
            requireOne(db.update("UPDATE task_attempt SET status='DELIVERING' WHERE attempt_id=? AND status=?", c.attempt(), phase));
            release(c);
            breaker.feedback(c,ProviderBreaker.Feedback.SUCCESS);
            return startDelivery(c, phase, status);
        });
    }

    Output output(Claim c) {
        return db.query("""
                SELECT d.png,d.digest,d.verified,d.failures FROM task_delivery d
                  JOIN creation_task t ON t.current_attempt_id=d.attempt_id
                 WHERE d.attempt_id=? AND t.task_id=? AND t.status='DELIVERING'
                   AND t.worker_id=? AND t.lease_version=? AND t.lease_until>UTC_TIMESTAMP(3)
                """, (r, i) -> new Output(r.getBytes(1), r.getBytes(2), r.getBoolean(3), r.getInt(4)),
                c.attempt(), c.task(), worker, c.version()).stream().findFirst().orElse(null);
    }

    boolean verified(Claim c) {
        return tx.execute(status -> {
            if (!owns(c, "DELIVERING")) return false;
            requireOne(db.update("UPDATE task_delivery SET verified=TRUE WHERE attempt_id=?", c.attempt()));
            return verifyWorker(c, "DELIVERING", status);
        });
    }

    void retryDelivery(Claim c, int delay) {
        tx.executeWithoutResult(status -> {
            if (!owns(c, "DELIVERING")) return;
            requireOne(db.update("UPDATE task_delivery SET failures=failures+1 WHERE attempt_id=?", c.attempt()));
            advanceWorker(c, "DELIVERING", "DELIVERING", false, delay, status);
        });
    }

    void finish(Claim c, String phase, byte[] digest) {
        java.util.Objects.requireNonNull(digest);
        tx.executeWithoutResult(status -> {
            if (!owns(c, phase)) return;
            requireOne(db.update("""
                    INSERT INTO asset(asset_id,task_id,attempt_id,owner_id,image_index,object_key,digest,visibility)
                    SELECT ?,?,?,?,0,?,digest,'PRIVATE' FROM task_delivery
                     WHERE attempt_id=? AND verified=TRUE AND digest=?
                    """, id(newId()), c.task(), c.attempt(), c.user(), c.key(), c.attempt(), digest));
            settleLocked(c, phase, null, false, status);
        });
    }

    void failClaim(Claim c, String phase, TaskFailure failure) {
        tx.executeWithoutResult(status -> {
            if (owns(c, phase)) failWorker(c, phase, failure, status);
        });
    }

    void generationFailed(Claim c) {
        tx.executeWithoutResult(status -> {
            if (!owns(c,"SUBMITTING")) return;
            boolean switchChannel=routing!=null && routing.active() && canRetryAfter(c,0)
                    && db.queryForObject("SELECT COUNT(*) FROM task_attempt WHERE task_id=?",Integer.class,c.task())==1
                    && routing.hasAlternate(c);
            if (switchChannel) {
                if (binding(c)==null || !verifyWorker(c,"SUBMITTING",status)) return;
                requeue(c,"SUBMITTING",0);
            } else {
                failWorker(c,"SUBMITTING",TaskFailure.GENERATION_FAILED,status);
            }
            breaker.feedback(c,ProviderBreaker.Feedback.FAULT);
        });
    }

    // Caller holds the current task and attempt in the same transaction as the decision.
    void failLocked(Claim c, String phase, TaskFailure failure) {
        settleLocked(c,phase,failure,false,null);
    }

    void refundIsolated(Claim c, String phase) {
        settleLocked(c,phase,TaskFailure.VERIFICATION_TIMEOUT,true,null);
    }

    void failWorker(Claim c, String phase, TaskFailure failure, TransactionStatus transaction) {
        settleLocked(c,phase,java.util.Objects.requireNonNull(failure),false,transaction);
    }

    private void settleLocked(Claim c, String phase, TaskFailure failure, boolean retainSlot, TransactionStatus workerTx) {
        boolean success = failure == null;
        String result = success ? "SUCCEEDED" : "FAILED";
        credits.settle(c.user(), c.task(), c.amount(), success);
        requireOne(db.update("UPDATE task_attempt SET status=? WHERE attempt_id=? AND status=?",
                result, c.attempt(), phase));
        if (!retainSlot && !"DELIVERING".equals(phase)) release(c);
        if ("DELIVERING".equals(phase)) {
            int removed = db.update("DELETE FROM task_delivery WHERE attempt_id=?", c.attempt());
            if (c.provider()!=402 || success) requireOne(removed);
            if (c.provider()==402 && !success) {
                requireOne(db.update("UPDATE wan_submission SET result_url=NULL,reason=? WHERE attempt_id=?",
                        removed==0 ? "DOWNLOAD_FAILED" : "UPLOAD_FAILED", c.attempt()));
            }
        }
        // Account, ledger, slot and delivery locks can outlast the worker's lease.
        // Fence the last write and roll back all side effects, including the asset, on expiry.
        if (workerTx!=null) {
            advanceWorker(c, phase, result, false, null, failure, workerTx);
        } else {
            requireOne(db.update("""
                    UPDATE creation_task SET status=?,failure_code=?,worker_id=NULL,lease_until=NULL,
                           terminal_at=UTC_TIMESTAMP(3)
                     WHERE task_id=? AND current_attempt_id=? AND status=?
                    """, result, success ? null : failure.name(), c.task(), c.attempt(), phase));
        }
    }

    static void requireOne(int changed) {
        if (changed != 1) throw new IllegalStateException("Inconsistent task, delivery or slot");
    }
}
