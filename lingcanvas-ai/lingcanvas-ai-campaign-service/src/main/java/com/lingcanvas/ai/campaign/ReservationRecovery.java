package com.lingcanvas.ai.campaign;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.lingcanvas.ai.trade.TradeMessages;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.Timer;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import static com.lingcanvas.ai.trade.Trade.*;

@Component
class ReservationRecovery {
    private static final Logger LOG = LoggerFactory.getLogger(ReservationRecovery.class);
    private static final int MAX_TERMINATIONS = 5;
    private static final int MAX_CREATE_REPLAYS = 3;
    private static final int MAX_BATCHES_PER_SCAN = 8;
    private static final int MAX_SKIP_RETRIES = 2;

    static final int KIND_TERMINAL_HINT = 0;
    static final int KIND_UNBOUND = 1;
    static final int KIND_BOUND = 2;

    static final int TERMINAL_HINT_QUOTA = RecoveryScheduling.BATCH_SIZE / 4; // 16 (25%)
    static final int UNBOUND_QUOTA = RecoveryScheduling.BATCH_SIZE / 2;       // 32 (50%)
    static final int BOUND_QUOTA = RecoveryScheduling.BATCH_SIZE - TERMINAL_HINT_QUOTA - UNBOUND_QUOTA; // 16 (25%)

    static final Duration PENDING_REVIEW_INTERVAL = Duration.ofMinutes(5);
    static final Duration POST_EXPIRY_GRACE = Duration.ofSeconds(30);
    static final long PENDING_JITTER_MILLIS = 15_000L;
    static final Duration CLOSING_REVIEW_INTERVAL = Duration.ofSeconds(30);
    static final Duration CLOSING_OVERDUE_GRACE = Duration.ofMinutes(2);
    static final long CLOSING_JITTER_MILLIS = 10_000L;
    static final Duration MIN_REVIEW_DELAY = Duration.ofSeconds(15);
    private static final long OVERDUE_WARN_INTERVAL_MILLIS = 30_000L;
    private static final long UNSUPPORTED_WARN_INTERVAL_MILLIS = 60_000L;

    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final TradeMessages messages;
    private final CampaignOrders orders;
    private final ReservationEvents events;
    private final ExecutorService lookups;
    private final MeterRegistry registry;
    private final Timer lookupTime;
    private final Timer scanDuration;
    private final CampaignDbBudget budget;
    private final CampaignRuntime runtime;
    private final Clock clock; // null in production -> uses MySQL UTC_TIMESTAMP(3); non-null in deterministic clock tests

    private final AtomicLong dueCount = new AtomicLong();
    private final AtomicLong oldestDueSeconds = new AtomicLong();
    private final AtomicLong terminalHintStock = new AtomicLong();
    private final AtomicLong unboundStock = new AtomicLong();
    private final AtomicLong boundStock = new AtomicLong();
    private final AtomicLong terminalHintDue = new AtomicLong();
    private final AtomicLong terminalHintOldest = new AtomicLong();
    private final AtomicLong terminalHintOverdue = new AtomicLong();
    private final AtomicLong unboundDue = new AtomicLong();
    private final AtomicLong unboundOldest = new AtomicLong();
    private final AtomicLong unboundOverdue = new AtomicLong();
    private final AtomicLong boundDue = new AtomicLong();
    private final AtomicLong boundOldest = new AtomicLong();
    private final AtomicLong boundOverdue = new AtomicLong();

    private final ArrayBlockingQueue<Due> deferred = new ArrayBlockingQueue<>(MAX_BATCHES_PER_SCAN * RecoveryScheduling.BATCH_SIZE);
    private final ConcurrentHashMap<Long, Due> inFlight = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, AtomicLong> lastOverdueWarnMillis = new ConcurrentHashMap<>();
    private final AtomicLong lastUnsupportedWarnMillis = new AtomicLong(Long.MIN_VALUE / 2);

    private final Counter budgetRejected;
    private final Counter retryOverflow;
    private final Counter completedChecks;
    private final Counter scanWaves;
    private final Counter claimCandidates;
    private final Counter claimAcquired;
    private final Counter claimSkipped;
    private final Counter leaseExpired;
    private final Counter nullCheckRepaired;

    @Autowired
    ReservationRecovery(JdbcTemplate db, TransactionTemplate tx, TradeMessages messages,
                        CampaignOrders orders, ReservationEvents events,
                        @Qualifier("reservationLookups") ExecutorService lookups, MeterRegistry registry,
                        CampaignDbBudget budget, CampaignRuntime runtime) {
        this(db, tx, messages, orders, events, lookups, registry, budget, runtime, null);
    }

    ReservationRecovery(JdbcTemplate db, TransactionTemplate tx, TradeMessages messages,
                        CampaignOrders orders, ReservationEvents events,
                        ExecutorService lookups, MeterRegistry registry,
                        CampaignDbBudget budget, CampaignRuntime runtime, Clock clock) {
        this.db = db;
        this.tx = new TransactionTemplate(tx.getTransactionManager());
        this.tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.tx.setTimeout(3);
        this.messages = messages;
        this.orders = orders;
        this.events = events;
        this.lookups = lookups;
        this.registry = registry;
        this.budget = budget;
        this.runtime = runtime;
        this.clock = clock;

        this.lookupTime = registry.timer("lingcanvas.campaign.order.lookup");
        this.scanDuration = registry.timer("lingcanvas.campaign.recovery.scan.duration");
        registry.gauge("lingcanvas.campaign.recovery.due", dueCount);
        registry.gauge("lingcanvas.campaign.recovery.oldest.due.seconds", oldestDueSeconds);
        registry.gauge("lingcanvas.campaign.recovery.stock.by_kind", Tags.of("kind", "terminal_hint"), terminalHintStock);
        registry.gauge("lingcanvas.campaign.recovery.stock.by_kind", Tags.of("kind", "unbound"), unboundStock);
        registry.gauge("lingcanvas.campaign.recovery.stock.by_kind", Tags.of("kind", "bound"), boundStock);
        registry.gauge("lingcanvas.campaign.recovery.due.by_kind", Tags.of("kind", "terminal_hint"), terminalHintDue);
        registry.gauge("lingcanvas.campaign.recovery.due.by_kind", Tags.of("kind", "unbound"), unboundDue);
        registry.gauge("lingcanvas.campaign.recovery.due.by_kind", Tags.of("kind", "bound"), boundDue);
        registry.gauge("lingcanvas.campaign.recovery.oldest.seconds.by_kind", Tags.of("kind", "terminal_hint"), terminalHintOldest);
        registry.gauge("lingcanvas.campaign.recovery.oldest.seconds.by_kind", Tags.of("kind", "unbound"), unboundOldest);
        registry.gauge("lingcanvas.campaign.recovery.oldest.seconds.by_kind", Tags.of("kind", "bound"), boundOldest);
        registry.gauge("lingcanvas.campaign.recovery.overdue.seconds.by_kind", Tags.of("kind", "terminal_hint"), terminalHintOverdue);
        registry.gauge("lingcanvas.campaign.recovery.overdue.seconds.by_kind", Tags.of("kind", "unbound"), unboundOverdue);
        registry.gauge("lingcanvas.campaign.recovery.overdue.seconds.by_kind", Tags.of("kind", "bound"), boundOverdue);
        registry.gauge("lingcanvas.campaign.recovery.inflight", inFlight, Map::size);
        registry.gauge("lingcanvas.campaign.recovery.deferred", deferred, java.util.Collection::size);
        registry.gauge("lingcanvas.campaign.recovery.unresolved.age.seconds", this, ReservationRecovery::oldestUnresolved);

        budgetRejected = registry.counter("lingcanvas.campaign.recovery.budget.rejected");
        retryOverflow = registry.counter("lingcanvas.campaign.recovery.retry.overflow");
        completedChecks = registry.counter("lingcanvas.campaign.recovery.success");
        scanWaves = registry.counter("lingcanvas.campaign.recovery.waves");
        claimCandidates = registry.counter("lingcanvas.campaign.recovery.claim.candidates");
        claimAcquired = registry.counter("lingcanvas.campaign.recovery.claim.acquired");
        claimSkipped = registry.counter("lingcanvas.campaign.recovery.claim.skipped");
        leaseExpired = registry.counter("lingcanvas.campaign.recovery.lease.expired");
        nullCheckRepaired = registry.counter("lingcanvas.campaign.recovery.null_check.repaired");
    }

    private LocalDateTime currentTime() {
        if (clock != null) {
            return LocalDateTime.ofInstant(clock.instant().truncatedTo(ChronoUnit.MILLIS), ZoneOffset.UTC);
        }
        return db.queryForObject("SELECT UTC_TIMESTAMP(3)", LocalDateTime.class);
    }

    private long nowMillis() {
        return clock != null ? clock.millis() : System.currentTimeMillis();
    }

    record ReviewSchedule(LocalDateTime nextCheckAt, boolean overdue) {}

    static ReviewSchedule computeNextReview(LocalDateTime now, long reservationId, String orderStatus, Instant expireAt) {
        if ("CLOSING".equals(orderStatus)) {
            long jitterMs = Math.floorMod(reservationId, CLOSING_JITTER_MILLIS);
            LocalDateTime closingDeadline = expireAt == null ? null
                    : LocalDateTime.ofInstant(expireAt.truncatedTo(ChronoUnit.MILLIS), ZoneOffset.UTC).plus(CLOSING_OVERDUE_GRACE);
            if (closingDeadline == null || closingDeadline.isAfter(now)) {
                return new ReviewSchedule(now.plus(CLOSING_REVIEW_INTERVAL).plus(jitterMs, ChronoUnit.MILLIS), false);
            }
            long overdueSec = Math.max(0L, Duration.between(closingDeadline, now).getSeconds());
            long backoffSec = overdueSec < 120 ? 30L : (overdueSec < 300 ? 60L : 120L);
            return new ReviewSchedule(now.plusSeconds(backoffSec).plus(jitterMs, ChronoUnit.MILLIS), true);
        }
        // PENDING_PAYMENT
        long jitterMs = Math.floorMod(reservationId, PENDING_JITTER_MILLIS);
        LocalDateTime expiryDeadline = expireAt == null ? null
                : LocalDateTime.ofInstant(expireAt.truncatedTo(ChronoUnit.MILLIS), ZoneOffset.UTC).plus(POST_EXPIRY_GRACE);
        if (expiryDeadline == null || expiryDeadline.isAfter(now)) {
            LocalDateTime base = now.plus(PENDING_REVIEW_INTERVAL);
            if (expiryDeadline != null && expiryDeadline.isBefore(base)) {
                base = expiryDeadline;
            }
            LocalDateTime target = base.plus(jitterMs, ChronoUnit.MILLIS);
            LocalDateTime minAllowed = now.plus(MIN_REVIEW_DELAY);
            if (target.isBefore(minAllowed)) {
                target = minAllowed.plus(jitterMs, ChronoUnit.MILLIS);
            }
            return new ReviewSchedule(target, false);
        }
        long overdueSec = Math.max(0L, Duration.between(expiryDeadline, now).getSeconds());
        long backoffSec = overdueSec < 60 ? 30L : (overdueSec < 180 ? 60L : (overdueSec < 420 ? 120L : 300L));
        return new ReviewSchedule(now.plusSeconds(backoffSec).plus(jitterMs, ChronoUnit.MILLIS), true);
    }

    private ReviewSchedule scheduleReview(LocalDateTime now, long reservationId, OrderView view) {
        var schedule = computeNextReview(now, reservationId, view.orderStatus(), view.expireAt());
        if (schedule.overdue()) {
            registry.counter("lingcanvas.campaign.recovery.overdue.warn", "status", view.orderStatus()).increment();
            long nowMs = nowMillis();
            var tracker = lastOverdueWarnMillis.computeIfAbsent(view.orderStatus(), k -> new AtomicLong(Long.MIN_VALUE / 2));
            long prev = tracker.get();
            if (nowMs - prev >= OVERDUE_WARN_INTERVAL_MILLIS && tracker.compareAndSet(prev, nowMs)) {
                LOG.warn("Bound reservation {} order {} remains {} past review deadline (expireAt={}); scheduling bounded backoff at {}",
                        reservationId, view.orderNo(), view.orderStatus(), view.expireAt(), schedule.nextCheckAt());
            }
        }
        return schedule;
    }

    private record Due(long reservation, long campaign, String purchase, long user, LocalDateTime createBy, LocalDateTime createdAt,
                       String kind, LocalDateTime claimedUntil, long claimedAtNanos, long ageAtClaimSeconds) {
        Due claim(LocalDateTime now, long sampledAt) {
            LocalDateTime until = now.plusSeconds(60);
            if (createBy.isAfter(now)) {
                var shortLease = now.plusSeconds(15);
                until = createBy.isBefore(shortLease) ? createBy : shortLease;
                if (!until.isAfter(now.plusSeconds(1))) {
                    until = now.plusSeconds(1);
                }
            }
            return new Due(reservation, campaign, purchase, user, createBy, createdAt, kind, until, sampledAt,
                    Math.max(0L, Duration.between(createdAt, now).toSeconds()));
        }

        long age(long nowNanos) {
            return ageAtClaimSeconds + java.util.concurrent.TimeUnit.NANOSECONDS.toSeconds(nowNanos - claimedAtNanos);
        }
    }

    private long oldestUnresolved() {
        long now = System.nanoTime();
        return java.util.stream.Stream.concat(inFlight.values().stream(), deferred.stream())
                .mapToLong(due -> due.age(now)).reduce(oldestDueSeconds.get(), Math::max);
    }

    @Scheduled(fixedDelayString = "${ai.campaign.recovery-ms:1000}", scheduler = "reservationScheduler")
    void scan() {
        scanDuration.record(() -> {
            try {
                scanDue();
            } catch (RejectedExecutionException busy) {
                budgetRejected.increment();
            }
        });
    }

    private void scanDue() {
        rescheduleDeferred();
        var skippedInScan = new LinkedHashSet<Long>();
        int emptySkipRetries = 0;
        for (int batch = 0; batch < MAX_BATCHES_PER_SCAN; batch++) {
            var claimed = budget.runWithPermit(CampaignDbBudget.Work.TERMINAL, () -> claim(skippedInScan));
            skippedInScan.addAll(claimed.skippedIds());
            if (claimed.claimed().isEmpty()) {
                if (!claimed.skippedIds().isEmpty()
                        && claimed.candidateCount() >= RecoveryScheduling.BATCH_SIZE
                        && emptySkipRetries < MAX_SKIP_RETRIES) {
                    emptySkipRetries++;
                    continue;
                }
                break;
            }
            emptySkipRetries = 0;
            scanWaves.increment();
            claimed.claimed().forEach(row -> inFlight.put(row.reservation(), row));
            reconcileWave(claimed.claimed());
            if (claimed.candidateCount() < RecoveryScheduling.BATCH_SIZE && claimed.skippedIds().isEmpty()) {
                break;
            }
        }
    }

    private record OldestRow(LocalDateTime createdAt, LocalDateTime nextCheckAt) {}

    /**
     * Independent fast O(log N) oldest-overdue sampler using ix_reservation_recovery_kind LIMIT 1 per kind.
     * Runs on an independent bounded budget and skips cleanly when the database budget is busy.
     */
    @Scheduled(fixedDelayString = "${ai.campaign.recovery.overdue-ms:2000}", scheduler = "reservationScheduler")
    void sampleOldestOverdue() {
        boolean ran = budget.tryBackgroundStats(() -> {
            LocalDateTime now = currentTime();
            long hOld = 0L, hOver = 0L, uOld = 0L, uOver = 0L, bOld = 0L, bOver = 0L;
            var h = queryOldestDueByKind(KIND_TERMINAL_HINT, now);
            if (h != null) {
                hOld = Math.max(0L, Duration.between(h.createdAt(), now).getSeconds());
                hOver = Math.max(0L, Duration.between(h.nextCheckAt(), now).getSeconds());
            }
            var u = queryOldestDueByKind(KIND_UNBOUND, now);
            if (u != null) {
                uOld = Math.max(0L, Duration.between(u.createdAt(), now).getSeconds());
                uOver = Math.max(0L, Duration.between(u.nextCheckAt(), now).getSeconds());
            }
            var b = queryOldestDueByKind(KIND_BOUND, now);
            if (b != null) {
                bOld = Math.max(0L, Duration.between(b.createdAt(), now).getSeconds());
                bOver = Math.max(0L, Duration.between(b.nextCheckAt(), now).getSeconds());
            }
            terminalHintOldest.set(hOld);
            terminalHintOverdue.set(hOver);
            unboundOldest.set(uOld);
            unboundOverdue.set(uOver);
            boundOldest.set(bOld);
            boundOverdue.set(bOver);
            oldestDueSeconds.set(Math.max(hOld, Math.max(uOld, bOld)));
        });
        if (!ran) {
            registry.counter("lingcanvas.campaign.recovery.stats.skipped", "task", "oldest_overdue").increment();
        }
    }

    private OldestRow queryOldestDueByKind(int recoveryKind, LocalDateTime now) {
        var rows = db.query("""
                SELECT created_at, next_check_at
                  FROM campaign_reservation FORCE INDEX (ix_reservation_recovery_kind)
                 WHERE status='RESERVED' AND recovery_kind=? AND next_check_at<=?
                 ORDER BY next_check_at, reservation_id
                 LIMIT 1
                """, (rs, i) -> new OldestRow(rs.getObject(1, LocalDateTime.class), rs.getObject(2, LocalDateTime.class)),
                recoveryKind, now);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /**
     * Low-frequency categorized RESERVED stock and due-count aggregation (15-30s default: 20s).
     * Decoupled from 1s recovery scanning and skipped when the DB budget is busy.
     */
    @Scheduled(fixedDelayString = "${ai.campaign.recovery.stock-ms:20000}", scheduler = "reservationScheduler")
    void sampleStockCounts() {
        boolean ran = budget.tryBackgroundStats(() -> {
            LocalDateTime now = currentTime();
            db.query("""
                    SELECT COALESCE(SUM(CASE WHEN next_check_at<=? THEN 1 ELSE 0 END),0),
                           COALESCE(SUM(CASE WHEN recovery_kind=0 THEN 1 ELSE 0 END),0),
                           COALESCE(SUM(CASE WHEN recovery_kind=1 THEN 1 ELSE 0 END),0),
                           COALESCE(SUM(CASE WHEN recovery_kind=2 THEN 1 ELSE 0 END),0),
                           COALESCE(SUM(CASE WHEN recovery_kind=0 AND next_check_at<=? THEN 1 ELSE 0 END),0),
                           COALESCE(SUM(CASE WHEN recovery_kind=1 AND next_check_at<=? THEN 1 ELSE 0 END),0),
                           COALESCE(SUM(CASE WHEN recovery_kind=2 AND next_check_at<=? THEN 1 ELSE 0 END),0)
                      FROM campaign_reservation WHERE status='RESERVED'
                    """, rs -> {
                dueCount.set(rs.getLong(1));
                terminalHintStock.set(rs.getLong(2));
                unboundStock.set(rs.getLong(3));
                boundStock.set(rs.getLong(4));
                terminalHintDue.set(rs.getLong(5));
                unboundDue.set(rs.getLong(6));
                boundDue.set(rs.getLong(7));
            }, now, now, now, now);
        });
        if (!ran) {
            registry.counter("lingcanvas.campaign.recovery.stats.skipped", "task", "stock_counts").increment();
        }
    }

    /**
     * Decoupled anomalous NULL next_check_at repair check (5-10s default: 10s), bounded and skippable under load.
     */
    @Scheduled(fixedDelayString = "${ai.campaign.recovery.null-repair-ms:10000}", scheduler = "reservationScheduler")
    void repairNullNextCheck() {
        boolean ran = budget.tryBackgroundStats(() -> tx.executeWithoutResult(s -> {
            LocalDateTime now = currentTime();
            var broken = db.queryForList("""
                    SELECT reservation_id FROM campaign_reservation FORCE INDEX (ix_reservation_check)
                     WHERE status='RESERVED' AND next_check_at IS NULL
                     LIMIT ? FOR UPDATE SKIP LOCKED
                    """, Long.class, RecoveryScheduling.BATCH_SIZE);
            if (broken.isEmpty()) return;
            var args = broken.stream().map(id -> new Object[]{now, id}).toList();
            int[] counts = db.batchUpdate("""
                    UPDATE campaign_reservation SET next_check_at=?
                     WHERE reservation_id=? AND status='RESERVED' AND next_check_at IS NULL
                    """, args);
            int repaired = 0;
            for (int c : counts) {
                if (c > 0) repaired += c;
            }
            if (repaired > 0) {
                nullCheckRepaired.increment(repaired);
                LOG.warn("Repaired {} RESERVED reservation(s) with anomalous NULL next_check_at", repaired);
            }
        }));
        if (!ran) {
            registry.counter("lingcanvas.campaign.recovery.stats.skipped", "task", "null_repair").increment();
        }
    }

    private record PendingBind(Due due, String userId, OrderView view) {}
    private record ResolvedRow(Due due, String userId, OrderView view, boolean ownerMismatch) {}
    record BindOp(long reservationId, long orderNo, LocalDateTime claimedUntil, LocalDateTime nextReview) {}

    private void reconcileWave(List<Due> due) {
        CampaignOrders.BatchOrdersV2 batchOrders = null;
        if (due.size() > 1) {
            try {
                var purchaseNos = due.stream().map(Due::purchase).distinct().toList();
                batchOrders = lookupTime.record(() -> orders.lookupBatchV2(purchaseNos));
                if (batchOrders != null) {
                    registry.counter("lingcanvas.campaign.recovery.rpc", "path", "batch_v2", "outcome", "ok").increment();
                }
            } catch (CampaignOrders.BatchLookupV2UnsupportedException unsupported) {
                registry.counter("lingcanvas.campaign.recovery.rpc", "path", "batch_v2", "outcome", "unsupported").increment();
                long nowMs = nowMillis();
                long prev = lastUnsupportedWarnMillis.get();
                if (nowMs - prev >= UNSUPPORTED_WARN_INTERVAL_MILLIS && lastUnsupportedWarnMillis.compareAndSet(prev, nowMs)) {
                    LOG.warn("Order service does not support batch-lookup-v2; falling back to bounded user-filtered single lookup");
                }
                batchOrders = null;
            } catch (RuntimeException unavailable) {
                registry.counter("lingcanvas.campaign.recovery.rpc", "path", "batch_v2", "outcome", "error").increment();
                LOG.warn("Batch order lookup v2 deferred ({})", unavailable.getClass().getSimpleName());
                for (var row : due) {
                    registry.counter("lingcanvas.campaign.recovery.recheck", "kind", row.kind(), "outcome", "error").increment();
                    inFlight.remove(row.reservation(), row);
                }
                return;
            }
        }
        if (batchOrders == null) {
            // Single item, legacy Order service without batch-lookup-v2, or unit test stubbing single lookup().
            CompletableFuture.allOf(due.stream()
                    .map(row -> CompletableFuture.runAsync(() -> check(row), lookups))
                    .toArray(CompletableFuture[]::new)).join();
            return;
        }
        var foundItems = batchOrders.items();
        var pureBindings = new ArrayList<PendingBind>(due.size());
        var individual = new ArrayList<ResolvedRow>();
        for (var row : due) {
            BatchOrderItem item = foundItems == null ? null : foundItems.get(row.purchase());
            if (item == null || item.result() == null) {
                // Missing item in batch response must NEVER be treated as NOT_FOUND.
                LOG.warn("Batch lookup v2 response missing item for reservation {}; deferring", row.reservation());
                registry.counter("lingcanvas.campaign.recovery.recheck", "kind", row.kind(), "outcome", "error").increment();
                inFlight.remove(row.reservation(), row);
                continue;
            }
            if (BatchOrderItem.NOT_FOUND.equals(item.result())) {
                if (item.userId() != null || item.order() != null) {
                    LOG.warn("Batch lookup v2 returned NOT_FOUND with payload for reservation {}; deferring", row.reservation());
                    registry.counter("lingcanvas.campaign.recovery.recheck", "kind", row.kind(), "outcome", "error").increment();
                    inFlight.remove(row.reservation(), row);
                    continue;
                }
                individual.add(new ResolvedRow(row, null, null, false));
                continue;
            }
            if (!BatchOrderItem.FOUND.equals(item.result()) || !isValidFoundItem(item)) {
                LOG.warn("Batch lookup v2 returned incomplete/invalid FOUND item for reservation {}; deferring", row.reservation());
                registry.counter("lingcanvas.campaign.recovery.recheck", "kind", row.kind(), "outcome", "error").increment();
                inFlight.remove(row.reservation(), row);
                continue;
            }
            var view = item.order();
            if (!Long.toString(row.user()).equals(item.userId())) {
                individual.add(new ResolvedRow(row, item.userId(), view, true));
                continue;
            }
            if (Long.toString(row.reservation()).equals(view.reservationId())
                    && ("PENDING_PAYMENT".equals(view.orderStatus()) || "CLOSING".equals(view.orderStatus()))) {
                pureBindings.add(new PendingBind(row, item.userId(), view));
            } else {
                individual.add(new ResolvedRow(row, item.userId(), view, false));
            }
        }
        if (!pureBindings.isEmpty()) {
            try {
                Map<Long, String> outcomes = budget.runWithPermit(CampaignDbBudget.Work.TERMINAL,
                        () -> tx.execute(s -> bindBatch(pureBindings)));
                completedChecks.increment(pureBindings.size());
                for (var b : pureBindings) {
                    String outcome = outcomes == null ? "bound" : outcomes.getOrDefault(b.due().reservation(), "bound");
                    registry.counter("lingcanvas.campaign.recovery.recheck", "kind", b.due().kind(), "outcome", outcome).increment();
                }
            } catch (RejectedExecutionException busy) {
                budgetRejected.increment();
                for (var b : pureBindings) {
                    registry.counter("lingcanvas.campaign.recovery.recheck", "kind", b.due().kind(), "outcome", "deferred").increment();
                    if (!deferred.offer(b.due())) retryOverflow.increment();
                }
            } catch (RuntimeException retryLater) {
                for (var b : pureBindings) {
                    registry.counter("lingcanvas.campaign.recovery.recheck", "kind", b.due().kind(), "outcome", "error").increment();
                }
                LOG.warn("Batch reservation bind deferred ({})", retryLater.getClass().getSimpleName());
            } finally {
                for (var b : pureBindings) inFlight.remove(b.due().reservation(), b.due());
            }
        }
        if (!individual.isEmpty()) {
            CompletableFuture.allOf(individual.stream()
                    .map(resolved -> CompletableFuture.runAsync(() -> checkResolved(resolved), lookups))
                    .toArray(CompletableFuture[]::new)).join();
        }
    }

    private static boolean isValidFoundItem(BatchOrderItem item) {
        try {
            id(item.userId());
            OrderView view = item.order();
            if (view == null) return false;
            id(view.orderNo());
            if (view.reservationId() != null) id(view.reservationId());
            if (view.amountFen() <= 0 || view.credits() <= 0) return false;
            if (view.fulfillmentStatus() == null || view.fulfillmentStatus().isBlank()) return false;
            if (view.orderStatus() == null) return false;
            return switch (view.orderStatus()) {
                case "PENDING_PAYMENT", "CLOSING", "PAID", "CLOSED" -> true;
                default -> false;
            };
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private record CampaignUser(long campaign, long user) {}
    private record QuotaRow(long reservation, String status) {}
    private record Meta(long res, long campaign, long user, long purchase, long credits, long amount,
                        String status, Long orderNo, Long unverified, LocalDateTime nextCheckAt) {}

    private Map<Long, String> bindBatch(List<PendingBind> bindings) {
        LocalDateTime now = currentTime();
        var outcomes = new HashMap<Long, String>(bindings.size() * 2);
        for (var b : bindings) {
            if (!now.isBefore(b.due().claimedUntil())) {
                leaseExpired.increment();
            }
        }
        // Lock runtimes in stable campaign order before locking quotas and reservations.
        var frozen = new HashSet<Long>();
        bindings.stream().map(b -> b.due().campaign()).distinct().sorted().forEach(campaign -> {
            if (runtime.share(campaign).freezeTerminal()) frozen.add(campaign);
        });
        var eligible = bindings.stream().filter(b -> !frozen.contains(b.due().campaign())).toList();
        for (var b : bindings) {
            if (frozen.contains(b.due().campaign())) outcomes.put(b.due().reservation(), "deferred");
        }
        if (eligible.isEmpty()) return outcomes;

        // Lock campaign_user_quota in ascending (campaign_id, user_id) order to match ReservationEvents lock order.
        var quotaKeys = eligible.stream()
                .map(b -> new CampaignUser(b.due().campaign(), b.due().user()))
                .distinct()
                .sorted(Comparator.comparingLong(CampaignUser::campaign).thenComparingLong(CampaignUser::user))
                .toList();
        String tuplePlaceholders = String.join(",", Collections.nCopies(quotaKeys.size(), "(?,?)"));
        Object[] quotaArgs = new Object[quotaKeys.size() * 2];
        for (int i = 0; i < quotaKeys.size(); i++) {
            quotaArgs[i * 2] = quotaKeys.get(i).campaign();
            quotaArgs[i * 2 + 1] = quotaKeys.get(i).user();
        }
        var quotaMap = new HashMap<CampaignUser, QuotaRow>(quotaKeys.size() * 2);
        db.query("""
                SELECT campaign_id,user_id,reservation_id,status
                  FROM campaign_user_quota FORCE INDEX (PRIMARY)
                 WHERE (campaign_id,user_id) IN (""" + tuplePlaceholders + ") ORDER BY campaign_id,user_id FOR UPDATE",
                rs -> {
                    quotaMap.put(new CampaignUser(rs.getLong(1), rs.getLong(2)),
                            new QuotaRow(rs.getLong(3), rs.getString(4)));
                }, quotaArgs);

        // Lock campaign_reservation in ascending reservation_id order (FORCE INDEX PRIMARY avoids table-scan lock waits on peer-locked rows).
        String placeholders = String.join(",", Collections.nCopies(eligible.size(), "?"));
        Object[] resIds = eligible.stream().map(b -> b.due().reservation()).toArray();
        var metaMap = new HashMap<Long, Meta>(eligible.size() * 2);
        db.query("""
                SELECT r.reservation_id,r.campaign_id,r.user_id,r.purchase_no,
                       p.snapshot->>'$.credits',p.snapshot->>'$.amountFen',
                       r.status,r.order_no,r.unverified_order_no,r.next_check_at
                  FROM campaign_reservation r FORCE INDEX (PRIMARY)
                  STRAIGHT_JOIN purchase_request p FORCE INDEX (PRIMARY) ON p.purchase_no=r.purchase_no
                 WHERE r.reservation_id IN (""" + placeholders + ") ORDER BY r.reservation_id FOR UPDATE OF r",
                rs -> {
                    var m = new Meta(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4),
                            rs.getLong(5), rs.getLong(6), rs.getString(7),
                            rs.getObject(8, Long.class), rs.getObject(9, Long.class),
                            rs.getObject(10, LocalDateTime.class));
                    metaMap.put(m.res(), m);
                }, resIds);

        var firstBindOps = new ArrayList<BindOp>(eligible.size());
        var rescheduleOps = new ArrayList<BindOp>(eligible.size());
        for (var b : eligible) {
            var m = metaMap.get(b.due().reservation());
            var v = b.view();
            long orderNo = id(v.orderNo());
            if (m == null) {
                events.exception(b.due().reservation(), orderNo, "UNKNOWN_RESERVATION");
                outcomes.put(b.due().reservation(), "exception");
                continue;
            }
            if (m.user() != b.due().user() || !Long.toString(m.user()).equals(b.userId())) {
                events.exception(m.res(), orderNo, "ORDER_OWNER_MISMATCH");
                outcomes.put(m.res(), "exception");
                continue;
            }
            if (m.purchase() != id(b.due().purchase()) || m.credits() != v.credits() || m.amount() != v.amountFen()) {
                events.exception(m.res(), orderNo, "ORDER_SNAPSHOT_MISMATCH");
                outcomes.put(m.res(), "exception");
                continue;
            }
            if (m.orderNo() != null && !Objects.equals(m.orderNo(), orderNo)) {
                events.exception(m.res(), orderNo, "ORDER_NUMBER_MISMATCH");
                outcomes.put(m.res(), "exception");
                continue;
            }
            if (!"RESERVED".equals(m.status())) {
                outcomes.put(m.res(), "SOLD".equals(m.status()) ? "sold" : "released");
                continue;
            }
            var quota = quotaMap.get(new CampaignUser(m.campaign(), m.user()));
            if (quota == null || quota.reservation() != m.res() || !"RESERVED".equals(quota.status())) {
                events.exception(m.res(), orderNo, "QUOTA_MISMATCH");
                outcomes.put(m.res(), "exception");
                continue;
            }
            if (m.nextCheckAt() == null) {
                nullCheckRepaired.increment();
                LOG.warn("Reserved reservation {} had anomalous NULL next_check_at during bindBatch; repairing", m.res());
            }
            var schedule = scheduleReview(now, m.res(), v);
            if (m.orderNo() == null) {
                if (m.unverified() != null && !Objects.equals(m.unverified(), orderNo)) {
                    events.exception(m.res(), m.unverified(), "ORDER_NUMBER_MISMATCH");
                }
                firstBindOps.add(new BindOp(m.res(), orderNo, b.due().claimedUntil(), schedule.nextCheckAt()));
            } else {
                rescheduleOps.add(new BindOp(m.res(), orderNo, b.due().claimedUntil(), schedule.nextCheckAt()));
            }
            outcomes.put(m.res(), "bound");
        }
        if (!firstBindOps.isEmpty()) {
            var args = firstBindOps.stream()
                    .map(op -> new Object[]{op.orderNo(), op.claimedUntil(), op.nextReview(), op.reservationId()})
                    .toList();
            int[] counts = db.batchUpdate("""
                    UPDATE campaign_reservation
                       SET order_no=?,
                           unverified_order_no=NULL,
                           next_check_at=CASE WHEN next_check_at=? OR next_check_at IS NULL THEN ? ELSE next_check_at END
                     WHERE reservation_id=?
                       AND status='RESERVED' AND order_no IS NULL
                    """, args);
            verifyBindBatchCounts(firstBindOps, counts);
        }
        if (!rescheduleOps.isEmpty()) {
            var args = rescheduleOps.stream()
                    .map(op -> new Object[]{op.claimedUntil(), op.nextReview(), op.reservationId(), op.orderNo()})
                    .toList();
            int[] counts = db.batchUpdate("""
                    UPDATE campaign_reservation
                       SET next_check_at=CASE WHEN next_check_at=? OR next_check_at IS NULL THEN ? ELSE next_check_at END
                     WHERE reservation_id=?
                       AND status='RESERVED' AND order_no=?
                    """, args);
            verifyBindBatchCounts(rescheduleOps, counts);
        }
        return outcomes;
    }

    private record PostBindRow(String status, Long orderNo, LocalDateTime nextCheckAt) {}

    void verifyBindBatchCounts(List<BindOp> ops, int[] counts) {
        boolean verifyAll = counts == null || counts.length != ops.size();
        for (int i = 0; i < ops.size(); i++) {
            int count = verifyAll ? Statement.SUCCESS_NO_INFO : counts[i];
            if (count == 1) continue;
            var op = ops.get(i);
            var rows = db.query("""
                    SELECT status,order_no,next_check_at FROM campaign_reservation WHERE reservation_id=?
                    """, (r, idx) -> new PostBindRow(r.getString(1), r.getObject(2, Long.class),
                    r.getObject(3, LocalDateTime.class)), op.reservationId());
            if (rows.isEmpty()) {
                events.exception(op.reservationId(), op.orderNo(), "UNKNOWN_RESERVATION");
                continue;
            }
            var row = rows.get(0);
            if (row.orderNo() != null && !Objects.equals(row.orderNo(), op.orderNo())) {
                events.exception(op.reservationId(), op.orderNo(), "ORDER_NUMBER_MISMATCH");
                continue;
            }
            if (!"RESERVED".equals(row.status())) {
                // Concurrently committed SOLD or RELEASED with matching or terminal state; do not reschedule.
                continue;
            }
            if (Objects.equals(row.orderNo(), op.orderNo())) {
                if (row.nextCheckAt() == null) {
                    db.update("UPDATE campaign_reservation SET next_check_at=? WHERE reservation_id=? AND status='RESERVED' AND next_check_at IS NULL",
                            op.nextReview(), op.reservationId());
                    nullCheckRepaired.increment();
                    LOG.warn("Repaired NULL next_check_at after bind verification for reservation {}", op.reservationId());
                }
                continue;
            }
            throw new IllegalStateException("Unexpected bind batch count=" + count
                    + " for RESERVED unbound reservation " + op.reservationId());
        }
    }

    private void checkResolved(ResolvedRow resolved) {
        var due = resolved.due();
        try {
            if (resolved.ownerMismatch()) {
                long orderNo = id(resolved.view().orderNo());
                budget.terminal(() -> events.exception(due.reservation(), orderNo, "ORDER_OWNER_MISMATCH"));
                registry.counter("lingcanvas.campaign.recovery.recheck", "kind", due.kind(), "outcome", "exception").increment();
                completedChecks.increment();
                return;
            }
            applyView(due, resolved.view(), resolved.userId() == null ? due.user() : id(resolved.userId()));
            completedChecks.increment();
        } catch (RejectedExecutionException busy) {
            budgetRejected.increment();
            if (!deferred.offer(due)) retryOverflow.increment();
        } catch (RuntimeException retryLater) {
            LOG.warn("Reservation {} is still pending ({})", due.reservation(), retryLater.getClass().getSimpleName());
        } finally {
            inFlight.remove(due.reservation(), due);
        }
    }

    private void check(Due due) {
        try {
            reconcile(due);
            completedChecks.increment();
        } catch (RejectedExecutionException busy) {
            budgetRejected.increment();
            if (!deferred.offer(due)) retryOverflow.increment();
        } catch (RuntimeException retryLater) {
            LOG.warn("Reservation {} is still pending ({})", due.reservation(), retryLater.getClass().getSimpleName());
        } finally {
            inFlight.remove(due.reservation(), due);
        }
    }

    private void rescheduleDeferred() {
        if (deferred.isEmpty()) return;
        var retries = List.copyOf(deferred);
        budget.terminal(() -> {
            LocalDateTime now = currentTime();
            for (Due due : retries) {
                boolean settled = Boolean.TRUE.equals(tx.execute(status -> {
                    if (runtime.share(due.campaign()).freezeTerminal()) return false;
                    long delayMicros = 2_000_000L + Math.floorMod(due.reservation(), 900_000L);
                    db.update("""
                            UPDATE campaign_reservation
                               SET next_check_at=LEAST(next_check_at,TIMESTAMPADD(MICROSECOND,?,?))
                             WHERE reservation_id=? AND status='RESERVED' AND next_check_at=?
                            """, delayMicros, now, due.reservation(), due.claimedUntil());
                    return true;
                }));
                if (settled) {
                    deferred.remove(due);
                    registry.counter("lingcanvas.campaign.recovery.retries", "reason", "deferred").increment();
                }
            }
        });
    }

    record Locator(long reservation, long campaign) {}

    List<Locator> candidates() {
        return candidates(Set.of());
    }

    List<Locator> candidates(Set<Long> excludeIds) {
        int limit = RecoveryScheduling.BATCH_SIZE;
        LocalDateTime now = currentTime();
        int fetchLimit = Math.min(limit + excludeIds.size(), limit * 3);
        var terminalHints = queryKind(KIND_TERMINAL_HINT, now, fetchLimit, excludeIds, limit);
        var unbounds = queryKind(KIND_UNBOUND, now, fetchLimit, excludeIds, limit);
        var bounds = queryKind(KIND_BOUND, now, fetchLimit, excludeIds, limit);

        var selected = new LinkedHashSet<Locator>(limit * 2);
        addUpTo(selected, terminalHints, 0, TERMINAL_HINT_QUOTA, limit);
        addUpTo(selected, unbounds, 0, UNBOUND_QUOTA, limit);
        addUpTo(selected, bounds, 0, BOUND_QUOTA, limit);

        // Borrow unused slots: unbound first (preserves unbound fairness without displacing ordinary unbound with excess hints),
        // then terminal_hint, then bound.
        if (selected.size() < limit) {
            addUpTo(selected, unbounds, UNBOUND_QUOTA, limit, limit);
        }
        if (selected.size() < limit) {
            addUpTo(selected, terminalHints, TERMINAL_HINT_QUOTA, limit, limit);
        }
        if (selected.size() < limit) {
            addUpTo(selected, bounds, BOUND_QUOTA, limit, limit);
        }
        return List.copyOf(selected);
    }

    private List<Locator> queryKind(int recoveryKind, LocalDateTime now, int fetchLimit,
                                    Set<Long> excludeIds, int maxKeep) {
        var rows = db.query("""
                SELECT r.reservation_id,r.campaign_id
                  FROM campaign_reservation r FORCE INDEX (ix_reservation_recovery_kind)
                  STRAIGHT_JOIN campaign_runtime c ON c.campaign_id=r.campaign_id
                 WHERE r.status='RESERVED' AND r.recovery_kind=?
                   AND r.next_check_at<=? AND c.freeze_t3=FALSE
                 ORDER BY r.next_check_at,r.reservation_id LIMIT ?
                """, (r, i) -> new Locator(r.getLong(1), r.getLong(2)), recoveryKind, now, fetchLimit);
        if (excludeIds.isEmpty()) {
            return rows.size() <= maxKeep ? rows : rows.subList(0, maxKeep);
        }
        var kept = new ArrayList<Locator>(Math.min(rows.size(), maxKeep));
        for (var loc : rows) {
            if (!excludeIds.contains(loc.reservation())) {
                kept.add(loc);
                if (kept.size() >= maxKeep) break;
            }
        }
        return kept;
    }

    private static void addUpTo(Set<Locator> target, List<Locator> source, int fromIndex, int count, int maxTotal) {
        int end = Math.min(source.size(), fromIndex + count);
        for (int i = fromIndex; i < end && target.size() < maxTotal; i++) {
            target.add(source.get(i));
        }
    }

    private record ClaimBatch(List<Due> claimed, int candidateCount, List<Long> skippedIds) {}

    private ClaimBatch claim(Set<Long> excludeIds) {
        var due = candidates(excludeIds);
        if (due.isEmpty()) return new ClaimBatch(List.of(), 0, List.of());
        // One short claim transaction per page. Lock runtimes in a stable order before
        // taking any reservation locks. All Order RPCs run after the page commits.
        return tx.execute(status -> {
            LocalDateTime now = currentTime();
            var frozen = new HashSet<Long>();
            due.stream().map(Locator::campaign).distinct().sorted().forEach(campaign -> {
                if (runtime.share(campaign).freezeTerminal()) frozen.add(campaign);
            });
            var claimed = new ArrayList<Due>(due.size());
            var skipped = new ArrayList<Long>();
            int eligibleCount = 0;
            for (var candidate : due) {
                if (frozen.contains(candidate.campaign())) continue;
                eligibleCount++;
                var row = claim(candidate.reservation(), candidate.campaign(), now);
                if (row != null) {
                    claimed.add(row);
                } else {
                    skipped.add(candidate.reservation());
                }
            }
            claimCandidates.increment(eligibleCount);
            claimAcquired.increment(claimed.size());
            claimSkipped.increment(skipped.size());
            return new ClaimBatch(claimed, due.size(), skipped);
        });
    }

    private Due claim(long reservation, long campaign, LocalDateTime now) {
        var rows = db.query("""
                SELECT purchase_no,user_id,create_by,created_at,order_no,unverified_order_no FROM campaign_reservation
                 WHERE reservation_id=? AND campaign_id=? AND status='RESERVED' AND next_check_at<=?
                 FOR UPDATE SKIP LOCKED
                """, (r, i) -> {
            Long orderNo = r.getObject(5, Long.class);
            Long unverified = r.getObject(6, Long.class);
            String kind = orderNo != null ? "bound" : (unverified != null ? "terminal_hint" : "unbound");
            return new Due(reservation, campaign, r.getString(1), r.getLong(2), r.getObject(3, LocalDateTime.class),
                    r.getObject(4, LocalDateTime.class), kind, null, 0, 0);
        }, reservation, campaign, now);
        if (rows.isEmpty()) return null;
        long sampledAt = System.nanoTime();
        var row = rows.get(0).claim(now, sampledAt);
        db.update("UPDATE campaign_reservation SET next_check_at=? WHERE reservation_id=?", row.claimedUntil(), reservation);
        return row;
    }

    private void reconcile(Due due) {
        OrderView view;
        try {
            view = lookupTime.record(() -> orders.lookup(due.purchase(), due.user()));
            registry.counter("lingcanvas.campaign.recovery.rpc", "path", "single", "outcome", "ok").increment();
        } catch (RuntimeException failure) {
            registry.counter("lingcanvas.campaign.recovery.rpc", "path", "single", "outcome", "error").increment();
            throw failure;
        }
        applyView(due, view, due.user());
    }

    private void applyView(Due due, OrderView view, long verifiedUser) {
        if (view == null) {
            budget.terminal(() -> tx.executeWithoutResult(s -> missing(due)));
            registry.counter("lingcanvas.campaign.recovery.recheck", "kind", due.kind(), "outcome", "missing").increment();
            return;
        }
        long order = id(view.orderNo());
        if (!Long.toString(due.reservation()).equals(view.reservationId())) {
            budget.terminal(() -> events.exception(due.reservation(), order, "ORDER_RESERVATION_MISMATCH"));
            registry.counter("lingcanvas.campaign.recovery.recheck", "kind", due.kind(), "outcome", "exception").increment();
            return;
        }
        Boolean sold = switch (view.orderStatus()) {
            case "PAID" -> true;
            case "CLOSED" -> false;
            case "PENDING_PAYMENT", "CLOSING" -> null;
            default -> throw new IllegalStateException("Unexpected order status");
        };
        budget.terminal(() -> tx.executeWithoutResult(s -> {
            LocalDateTime now = currentTime();
            if (!now.isBefore(due.claimedUntil())) {
                leaseExpired.increment();
            }
            LocalDateTime nextReview = sold == null ? scheduleReview(now, due.reservation(), view).nextCheckAt() : null;
            events.observe(new ReservationEvents.Evidence(due.reservation(), order,
                    id(due.purchase()), verifiedUser, view.credits(), view.amountFen(), sold),
                    due.claimedUntil(), nextReview);
        }));
        String outcome = sold == null ? "bound" : (sold ? "sold" : "released");
        registry.counter("lingcanvas.campaign.recovery.recheck", "kind", due.kind(), "outcome", outcome).increment();
    }

    private record Missing(int terminations, int replays, boolean expired, Long boundOrder) {}

    private void missing(Due due) {
        LocalDateTime now = currentTime();
        if (!now.isBefore(due.claimedUntil())) {
            leaseExpired.increment();
        }
        var route = runtime.terminal(due.campaign());
        var rows = db.query("""
                SELECT terminate_count,create_replay_count,create_by<=?,order_no
                  FROM campaign_reservation WHERE reservation_id=? AND status='RESERVED' FOR UPDATE
                """, (r, i) -> new Missing(r.getInt(1), r.getInt(2), r.getBoolean(3), r.getObject(4, Long.class)),
                now, due.reservation());
        if (rows.isEmpty()) return;
        var row = rows.get(0);
        if (row.boundOrder() != null) {
            events.exception(due.reservation(), row.boundOrder(), "BOUND_ORDER_NOT_FOUND");
            return;
        }
        if (route.mode() == CampaignRuntime.Mode.REDIS_MQ) {
            db.update("UPDATE campaign_reservation SET order_missing=TRUE WHERE reservation_id=? AND order_missing=FALSE",
                    due.reservation());
        }
        if (row.expired()) {
            terminate(due, row.terminations(), now);
        } else if (row.replays() < MAX_CREATE_REPLAYS) {
            replayCreate(due, now);
        }
    }

    private record Outbox(String id, String payload) {}

    private void replayCreate(Due due, LocalDateTime now) {
        var candidates = db.query("""
                SELECT event_id,payload FROM outbox_event WHERE topic=? AND biz_id=?
                   AND state IN ('SENT','FAILED') AND attempts<13 AND next_send_at<=?
                   AND COALESCE(last_error,'') NOT IN ('DEADLINE_EXPIRED','INVALID_BUSINESS_ID','INVALID_PAYLOAD')
                 FOR UPDATE
                """, (r, i) -> new Outbox(r.getString(1), r.getString(2)), CREATE, due.purchase(), now);
        if (candidates.isEmpty()) return;
        if (candidates.size() != 1 || !matches(candidates.get(0), due)) {
            events.exception(due.reservation(), null, "CREATE_OUTBOX_MISMATCH");
            return;
        }
        int changed = db.update("""
                UPDATE outbox_event SET state='PENDING'
                 WHERE event_id=? AND EXISTS (SELECT 1 FROM campaign_reservation WHERE reservation_id=?
                       AND create_by>? AND status='RESERVED' AND order_no IS NULL)
                """, candidates.get(0).id(), due.reservation(), now);
        if (changed == 1) {
            db.update("UPDATE campaign_reservation SET create_replay_count=create_replay_count+1 WHERE reservation_id=?",
                    due.reservation());
            registry.counter("lingcanvas.campaign.recovery.retries", "reason", "create_replay").increment();
        }
    }

    private boolean matches(Outbox event, Due due) {
        try {
            var json = messages.json();
            var envelope = json.readTree(event.payload());
            var trace = envelope.path("traceId").textValue();
            return envelope.path("schemaVersion").isIntegralNumber() && envelope.path("schemaVersion").asInt() == 1
                    && event.id().equals(envelope.path("eventId").textValue())
                    && event.id().equals(UUID.fromString(event.id()).toString())
                    && due.purchase().equals(envelope.path("bizId").textValue())
                    && trace != null && !trace.isBlank() && trace.length() <= 128 && trace.equals(trace.strip())
                    && command(due).equals(json.treeToValue(envelope.path("payload"), Create.class));
        } catch (JsonProcessingException | IllegalArgumentException invalid) {
            return false;
        }
    }

    private void terminate(Due due, int attempts, LocalDateTime now) {
        if (attempts >= MAX_TERMINATIONS) {
            events.exception(due.reservation(), null, "ORDER_TERMINATION_UNRESOLVED");
            db.update("""
                    UPDATE campaign_reservation SET next_check_at=?
                     WHERE reservation_id=?
                    """, now.plusMinutes(15), due.reservation());
            return;
        }
        if (Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM outbox_event WHERE topic=? AND biz_id=? AND state IN ('PENDING','SENDING'))
                """, Boolean.class, TERMINATE, due.purchase()))) return;
        messages.events().append(TERMINATE, due.purchase(), due.purchase(), command(due), null);
        db.update("UPDATE campaign_reservation SET terminate_count=terminate_count+1 WHERE reservation_id=?",
                due.reservation());
        registry.counter("lingcanvas.campaign.recovery.retries", "reason", "terminate").increment();
    }

    private Create command(Due due) {
        var snapshot = db.queryForObject("SELECT snapshot FROM purchase_request WHERE purchase_no=? AND reservation_id=?",
                String.class, id(due.purchase()), due.reservation());
        try {
            return new Create(due.purchase(), Long.toString(due.user()), "SECKILL",
                    messages.json().readValue(snapshot, Snapshot.class), Long.toString(due.reservation()),
                    due.createBy().toInstant(ZoneOffset.UTC));
        } catch (JsonProcessingException invalid) {
            throw new IllegalStateException("Invalid original purchase snapshot", invalid);
        }
    }
}
