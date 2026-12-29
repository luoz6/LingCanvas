package com.lingcanvas.ai.campaign;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.lingcanvas.ai.trade.TradeMessages;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.LinkedHashSet;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicLong;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Timer;
import org.springframework.beans.factory.annotation.Qualifier;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import static com.lingcanvas.ai.trade.Trade.*;

@Component
class ReservationRecovery {
    private static final int MAX_TERMINATIONS=5;
    private static final int MAX_CREATE_REPLAYS=3;
    private static final int MAX_BATCHES_PER_SCAN=8;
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
    private final AtomicLong dueCount=new AtomicLong();
    private final AtomicLong oldestDueSeconds=new AtomicLong();
    private final AtomicLong terminalHintDue=new AtomicLong();
    private final AtomicLong terminalHintOldest=new AtomicLong();
    private final AtomicLong unboundDue=new AtomicLong();
    private final AtomicLong unboundOldest=new AtomicLong();
    private final AtomicLong boundDue=new AtomicLong();
    private final AtomicLong boundOldest=new AtomicLong();
    private final ArrayBlockingQueue<Due> deferred = new ArrayBlockingQueue<>(MAX_BATCHES_PER_SCAN*RecoveryScheduling.BATCH_SIZE);
    private final ConcurrentHashMap<Long,Due> inFlight = new ConcurrentHashMap<>();
    private final Counter budgetRejected;
    private final Counter retryOverflow;
    private final Counter completedChecks;

    ReservationRecovery(JdbcTemplate db,TransactionTemplate tx,TradeMessages messages,
                        CampaignOrders orders,ReservationEvents events,
                        @Qualifier("reservationLookups") ExecutorService lookups,MeterRegistry registry,
                        CampaignDbBudget budget,CampaignRuntime runtime) {
        this.db=db;
        this.tx=new TransactionTemplate(tx.getTransactionManager());
        this.tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.tx.setTimeout(3);
        this.messages=messages;
        this.orders=orders;
        this.events=events;
        this.lookups=lookups;
        this.registry=registry;
        this.budget=budget;
        this.runtime=runtime;
        this.lookupTime=registry.timer("lingcanvas.campaign.order.lookup");
        this.scanDuration=registry.timer("lingcanvas.campaign.recovery.scan.duration");
        registry.gauge("lingcanvas.campaign.recovery.due",dueCount);
        registry.gauge("lingcanvas.campaign.recovery.oldest.due.seconds",oldestDueSeconds);
        registry.gauge("lingcanvas.campaign.recovery.due.by_kind",io.micrometer.core.instrument.Tags.of("kind","terminal_hint"),terminalHintDue);
        registry.gauge("lingcanvas.campaign.recovery.due.by_kind",io.micrometer.core.instrument.Tags.of("kind","unbound"),unboundDue);
        registry.gauge("lingcanvas.campaign.recovery.due.by_kind",io.micrometer.core.instrument.Tags.of("kind","bound"),boundDue);
        registry.gauge("lingcanvas.campaign.recovery.oldest.seconds.by_kind",io.micrometer.core.instrument.Tags.of("kind","terminal_hint"),terminalHintOldest);
        registry.gauge("lingcanvas.campaign.recovery.oldest.seconds.by_kind",io.micrometer.core.instrument.Tags.of("kind","unbound"),unboundOldest);
        registry.gauge("lingcanvas.campaign.recovery.oldest.seconds.by_kind",io.micrometer.core.instrument.Tags.of("kind","bound"),boundOldest);
        registry.gauge("lingcanvas.campaign.recovery.inflight",inFlight,java.util.Map::size);
        registry.gauge("lingcanvas.campaign.recovery.deferred",deferred,java.util.Collection::size);
        registry.gauge("lingcanvas.campaign.recovery.unresolved.age.seconds",this,ReservationRecovery::oldestUnresolved);
        budgetRejected=registry.counter("lingcanvas.campaign.recovery.budget.rejected");
        retryOverflow=registry.counter("lingcanvas.campaign.recovery.retry.overflow");
        completedChecks=registry.counter("lingcanvas.campaign.recovery.success");
    }

    private record Due(long reservation,long campaign,String purchase,long user,LocalDateTime createBy,LocalDateTime createdAt,
                       String kind,LocalDateTime claimedUntil, long claimedAtNanos, long ageAtClaimSeconds) {
        Due claim(LocalDateTime now, long sampledAt) {
            LocalDateTime until = now.plusSeconds(60);
            if (createBy.isAfter(now)) {
                var shortLease = now.plusSeconds(15);
                until = createBy.isBefore(shortLease) ? createBy : shortLease;
            }
            return new Due(reservation,campaign,purchase,user,createBy,createdAt,kind,until,sampledAt,
                    Duration.between(createdAt,now).toSeconds());
        }

        long age(long nowNanos) {
            return ageAtClaimSeconds+java.util.concurrent.TimeUnit.NANOSECONDS.toSeconds(nowNanos-claimedAtNanos);
        }
    }

    private long oldestUnresolved() {
        long now = System.nanoTime();
        return java.util.stream.Stream.concat(inFlight.values().stream(),deferred.stream())
                .mapToLong(due -> due.age(now)).reduce(oldestDueSeconds.get(),Math::max);
    }

    @Scheduled(fixedDelayString="${ai.campaign.recovery-ms:1000}",scheduler="reservationScheduler")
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
        for (int batch=0;batch<MAX_BATCHES_PER_SCAN;batch++) {
            var due=budget.runWithPermit(CampaignDbBudget.Work.TERMINAL,this::claim);
            if (due.isEmpty()) break;
            due.forEach(row -> inFlight.put(row.reservation(),row));
            reconcileWave(due);
            if (due.size()<RecoveryScheduling.BATCH_SIZE) break;
        }
        budget.terminal(() -> db.query("""
                SELECT COUNT(*),
                       COALESCE(TIMESTAMPDIFF(SECOND,MIN(created_at),UTC_TIMESTAMP(3)),0),
                       COALESCE(SUM(CASE WHEN order_no IS NULL AND unverified_order_no IS NOT NULL THEN 1 ELSE 0 END),0),
                       COALESCE(TIMESTAMPDIFF(SECOND,MIN(CASE WHEN order_no IS NULL AND unverified_order_no IS NOT NULL THEN created_at END),UTC_TIMESTAMP(3)),0),
                       COALESCE(SUM(CASE WHEN order_no IS NULL AND unverified_order_no IS NULL THEN 1 ELSE 0 END),0),
                       COALESCE(TIMESTAMPDIFF(SECOND,MIN(CASE WHEN order_no IS NULL AND unverified_order_no IS NULL THEN created_at END),UTC_TIMESTAMP(3)),0),
                       COALESCE(SUM(CASE WHEN order_no IS NOT NULL THEN 1 ELSE 0 END),0),
                       COALESCE(TIMESTAMPDIFF(SECOND,MIN(CASE WHEN order_no IS NOT NULL THEN created_at END),UTC_TIMESTAMP(3)),0)
                  FROM campaign_reservation WHERE status='RESERVED' AND next_check_at<=UTC_TIMESTAMP(3)
                """,rs->{
            dueCount.set(rs.getLong(1));
            oldestDueSeconds.set(Math.max(0,rs.getLong(2)));
            terminalHintDue.set(rs.getLong(3));
            terminalHintOldest.set(Math.max(0,rs.getLong(4)));
            unboundDue.set(rs.getLong(5));
            unboundOldest.set(Math.max(0,rs.getLong(6)));
            boundDue.set(rs.getLong(7));
            boundOldest.set(Math.max(0,rs.getLong(8)));
        }));
    }

    private record PendingBind(Due due, OrderView view) {}

    private void reconcileWave(List<Due> due) {
        CampaignOrders.BatchOrders batchOrders = null;
        if (due.size() > 1) {
            try {
                var purchaseNos = due.stream().map(Due::purchase).distinct().toList();
                batchOrders = lookupTime.record(() -> orders.lookupBatch(purchaseNos));
                if (batchOrders != null) {
                    registry.counter("lingcanvas.campaign.recovery.rpc", "path", "batch", "outcome", "ok").increment();
                }
            } catch (RuntimeException unavailable) {
                registry.counter("lingcanvas.campaign.recovery.rpc", "path", "batch", "outcome", "error").increment();
                LoggerFactory.getLogger(ReservationRecovery.class)
                        .warn("Batch order lookup deferred ({})", unavailable.getClass().getSimpleName());
                for (var row : due) inFlight.remove(row.reservation(), row);
                return;
            }
        }
        if (batchOrders == null) {
            // Single item or unit test where only single lookup() is stubbed.
            CompletableFuture.allOf(due.stream()
                    .map(row -> CompletableFuture.runAsync(() -> check(row), lookups))
                    .toArray(CompletableFuture[]::new)).join();
            return;
        }
        var found = batchOrders.orders();
        var pureBindings = new ArrayList<PendingBind>(due.size());
        var individual = new ArrayList<Due>();
        for (var row : due) {
            var view = found.get(row.purchase());
            if (view != null
                    && Long.toString(row.reservation()).equals(view.reservationId())
                    && ("PENDING_PAYMENT".equals(view.orderStatus()) || "CLOSING".equals(view.orderStatus()))) {
                pureBindings.add(new PendingBind(row, view));
            } else {
                individual.add(row);
            }
        }
        if (!pureBindings.isEmpty()) {
            try {
                budget.terminal(() -> tx.executeWithoutResult(s -> bindBatch(pureBindings)));
                completedChecks.increment(pureBindings.size());
                for (var b : pureBindings) {
                    registry.counter("lingcanvas.campaign.recovery.recheck", "kind", b.due().kind(), "outcome", "bound").increment();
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
                LoggerFactory.getLogger(ReservationRecovery.class)
                        .warn("Batch reservation bind deferred ({})", retryLater.getClass().getSimpleName());
            } finally {
                for (var b : pureBindings) inFlight.remove(b.due().reservation(), b.due());
            }
        }
        if (!individual.isEmpty()) {
            CompletableFuture.allOf(individual.stream()
                    .map(row -> CompletableFuture.runAsync(() -> checkWithView(row, found.get(row.purchase())), lookups))
                    .toArray(CompletableFuture[]::new)).join();
        }
    }

    private void bindBatch(List<PendingBind> bindings) {
        // Lock runtimes in stable campaign order before locking reservations.
        var frozen = new java.util.HashSet<Long>();
        bindings.stream().map(b -> b.due().campaign()).distinct().sorted().forEach(campaign -> {
            if (runtime.share(campaign).freezeTerminal()) frozen.add(campaign);
        });
        var eligible = bindings.stream().filter(b -> !frozen.contains(b.due().campaign())).toList();
        if (eligible.isEmpty()) return;
        String placeholders = String.join(",", java.util.Collections.nCopies(eligible.size(), "?"));
        Object[] resIds = eligible.stream().map(b -> b.due().reservation()).toArray();
        record Meta(long res, long campaign, long user, long purchase, long credits, long amount,
                    String status, Long orderNo, Long unverified) {}
        var metaMap = new java.util.HashMap<Long, Meta>(eligible.size() * 2);
        db.query("""
                SELECT r.reservation_id,r.campaign_id,r.user_id,r.purchase_no,
                       p.snapshot->>'$.credits',p.snapshot->>'$.amountFen',
                       r.status,r.order_no,r.unverified_order_no
                  FROM campaign_reservation r JOIN purchase_request p ON p.purchase_no=r.purchase_no
                 WHERE r.reservation_id IN (""" + placeholders + ") ORDER BY r.reservation_id FOR UPDATE",
                rs -> {
                    var m = new Meta(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4),
                            rs.getLong(5), rs.getLong(6), rs.getString(7),
                            rs.getObject(8, Long.class), rs.getObject(9, Long.class));
                    metaMap.put(m.res(), m);
                }, resIds);
        var updates = new ArrayList<Object[]>(eligible.size());
        for (var b : eligible) {
            var m = metaMap.get(b.due().reservation());
            var v = b.view();
            long orderNo = id(v.orderNo());
            if (m == null) {
                events.exception(b.due().reservation(), orderNo, "UNKNOWN_RESERVATION");
                continue;
            }
            if (m.purchase() != id(b.due().purchase()) || m.user() != b.due().user()
                    || m.credits() != v.credits() || m.amount() != v.amountFen()) {
                events.exception(m.res(), orderNo, "ORDER_SNAPSHOT_MISMATCH");
                continue;
            }
            if (m.orderNo() != null) {
                if (!java.util.Objects.equals(m.orderNo(), orderNo)) {
                    events.exception(m.res(), orderNo, "ORDER_NUMBER_MISMATCH");
                }
                continue;
            }
            if (!"RESERVED".equals(m.status())) continue;
            if (m.unverified() != null && !java.util.Objects.equals(m.unverified(), orderNo)) {
                events.exception(m.res(), m.unverified(), "ORDER_NUMBER_MISMATCH");
            }
            updates.add(new Object[]{orderNo, m.res()});
        }
        if (!updates.isEmpty()) {
            db.batchUpdate("""
                    UPDATE campaign_reservation SET order_no=?,unverified_order_no=NULL
                     WHERE reservation_id=? AND order_no IS NULL
                    """, updates);
        }
    }

    private void checkWithView(Due due, OrderView view) {
        try {
            applyView(due, view);
            completedChecks.increment();
        } catch (RejectedExecutionException busy) {
            budgetRejected.increment();
            if (!deferred.offer(due)) retryOverflow.increment();
        } catch (RuntimeException retryLater) {
            LoggerFactory.getLogger(ReservationRecovery.class).warn("Reservation {} is still pending ({})",
                    due.reservation(), retryLater.getClass().getSimpleName());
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
            LoggerFactory.getLogger(ReservationRecovery.class).warn("Reservation {} is still pending ({})",
                    due.reservation(),retryLater.getClass().getSimpleName());
        } finally {
            inFlight.remove(due.reservation(),due);
        }
    }

    private void rescheduleDeferred() {
        if (deferred.isEmpty()) return;
        var retries = List.copyOf(deferred);
        budget.terminal(() -> {
            for (Due due : retries) {
                boolean settled = Boolean.TRUE.equals(tx.execute(status -> {
                    if (runtime.share(due.campaign()).freezeTerminal()) return false;
                    long delayMicros = 2_000_000 + Math.floorMod(due.reservation(),1_000_000L);
                    db.update("""
                            UPDATE campaign_reservation
                               SET next_check_at=LEAST(next_check_at,TIMESTAMPADD(MICROSECOND,?,UTC_TIMESTAMP(3)))
                             WHERE reservation_id=? AND status='RESERVED' AND next_check_at=?
                            """,delayMicros,due.reservation(),due.claimedUntil());
                    return true;
                }));
                if (settled) deferred.remove(due);
            }
        });
    }

    record Locator(long reservation,long campaign) {}

    List<Locator> candidates() {
        // A terminal message cannot establish the first binding. Reserve a quarter of each
        // page for those lookups while continuing to drain the oldest ordinary checks.
        int limit=RecoveryScheduling.BATCH_SIZE;
        var due=new LinkedHashSet<>(db.query("""
                SELECT r.reservation_id,r.campaign_id FROM campaign_reservation r FORCE INDEX (ix_terminal_binding)
                  JOIN campaign_runtime c ON c.campaign_id=r.campaign_id
                 WHERE r.status='RESERVED' AND r.unverified_order_no IS NOT NULL AND r.order_no IS NULL
                   AND r.next_check_at<=UTC_TIMESTAMP(3) AND c.freeze_t3=FALSE
                 ORDER BY r.next_check_at,r.reservation_id LIMIT ?
                """,(r,i) -> new Locator(r.getLong(1),r.getLong(2)),limit/4));
        due.addAll(db.query("""
                SELECT r.reservation_id,r.campaign_id FROM campaign_reservation r FORCE INDEX (ix_reservation_check)
                  JOIN campaign_runtime c ON c.campaign_id=r.campaign_id
                 WHERE r.status='RESERVED' AND r.next_check_at<=UTC_TIMESTAMP(3) AND c.freeze_t3=FALSE
                 ORDER BY r.next_check_at,r.reservation_id LIMIT ?
                """,(r,i) -> new Locator(r.getLong(1),r.getLong(2)),limit));
        return due.stream().limit(limit).toList();
    }

    private List<Due> claim() {
        var due=candidates();
        if (due.isEmpty()) return List.of();
        // One short claim transaction per page. Lock runtimes in a stable order before
        // taking any reservation locks. All Order RPCs run after the page commits.
        return tx.execute(status -> {
            var frozen=new java.util.HashSet<Long>();
            due.stream().map(Locator::campaign).distinct().sorted().forEach(campaign -> {
                if (runtime.share(campaign).freezeTerminal()) frozen.add(campaign);
            });
            var claimed=new ArrayList<Due>(due.size());
            for (var candidate : due) {
                if (frozen.contains(candidate.campaign())) continue;
                var row=claim(candidate.reservation(),candidate.campaign());
                if (row!=null) claimed.add(row);
            }
            return claimed;
        });
    }

    private Due claim(long reservation,long campaign) {
        var rows=db.query("""
                SELECT purchase_no,user_id,create_by,created_at,order_no,unverified_order_no FROM campaign_reservation
                 WHERE reservation_id=? AND campaign_id=? AND status='RESERVED' AND next_check_at<=UTC_TIMESTAMP(3)
                 FOR UPDATE SKIP LOCKED
                """,(r,i) -> {
            Long orderNo = r.getObject(5, Long.class);
            Long unverified = r.getObject(6, Long.class);
            String kind = orderNo != null ? "bound" : (unverified != null ? "terminal_hint" : "unbound");
            return new Due(reservation,campaign,r.getString(1),r.getLong(2),r.getObject(3,LocalDateTime.class),
                    r.getObject(4,LocalDateTime.class),kind,null,0,0);
        },reservation,campaign);
        if (rows.isEmpty()) return null;
        long sampledAt=System.nanoTime();
        var now=db.queryForObject("SELECT UTC_TIMESTAMP(3)",LocalDateTime.class);
        var row=rows.get(0).claim(now,sampledAt);
        db.update("UPDATE campaign_reservation SET next_check_at=? WHERE reservation_id=?",row.claimedUntil(),reservation);
        return row;
    }

    private void reconcile(Due due) {
        OrderView view;
        try {
            view=lookupTime.record(()->orders.lookup(due.purchase(),due.user()));
            registry.counter("lingcanvas.campaign.recovery.rpc","path","single","outcome","ok").increment();
        } catch (RuntimeException failure) {
            registry.counter("lingcanvas.campaign.recovery.rpc","path","single","outcome","error").increment();
            throw failure;
        }
        applyView(due, view);
    }

    private void applyView(Due due, OrderView view) {
        if (view==null) {
            budget.terminal(() -> tx.executeWithoutResult(s->missing(due)));
            registry.counter("lingcanvas.campaign.recovery.recheck","kind",due.kind(),"outcome","missing").increment();
            return;
        }
        long order=id(view.orderNo());
        if (!Long.toString(due.reservation()).equals(view.reservationId())) {
            budget.terminal(() -> events.exception(due.reservation(),order,"ORDER_RESERVATION_MISMATCH"));
            registry.counter("lingcanvas.campaign.recovery.recheck","kind",due.kind(),"outcome","exception").increment();
            return;
        }
        Boolean sold=switch(view.orderStatus()) {
            case "PAID" -> true;
            case "CLOSED" -> false;
            case "PENDING_PAYMENT","CLOSING" -> null;
            default -> throw new IllegalStateException("Unexpected order status");
        };
        budget.terminal(() -> tx.executeWithoutResult(s->events.observe(new ReservationEvents.Evidence(due.reservation(),order,
                id(due.purchase()),due.user(),view.credits(),view.amountFen(),sold))));
        String outcome = sold == null ? "bound" : (sold ? "sold" : "released");
        registry.counter("lingcanvas.campaign.recovery.recheck","kind",due.kind(),"outcome",outcome).increment();
    }

    private record Missing(int terminations,int replays,boolean expired,Long boundOrder) {}

    private void missing(Due due) {
        var route=runtime.terminal(due.campaign());
        var rows=db.query("""
                SELECT terminate_count,create_replay_count,create_by<=UTC_TIMESTAMP(3),order_no
                  FROM campaign_reservation WHERE reservation_id=? AND status='RESERVED' FOR UPDATE
                """,(r,i)->new Missing(r.getInt(1),r.getInt(2),r.getBoolean(3),r.getObject(4,Long.class)),due.reservation());
        if (rows.isEmpty()) return;
        var row=rows.get(0);
        if (row.boundOrder()!=null) {
            events.exception(due.reservation(),row.boundOrder(),"BOUND_ORDER_NOT_FOUND");
            return;
        }
        if (route.mode()==CampaignRuntime.Mode.REDIS_MQ) {
            db.update("UPDATE campaign_reservation SET order_missing=TRUE WHERE reservation_id=? AND order_missing=FALSE",
                    due.reservation());
        }
        if (row.expired()) {
            terminate(due,row.terminations());
        } else if (row.replays()<MAX_CREATE_REPLAYS) {
            replayCreate(due);
        }
    }

    private record Outbox(String id,String payload) {}

    private void replayCreate(Due due) {
        var candidates=db.query("""
                SELECT event_id,payload FROM outbox_event WHERE topic=? AND biz_id=?
                   AND state IN ('SENT','FAILED') AND attempts<13 AND next_send_at<=UTC_TIMESTAMP(3)
                   AND COALESCE(last_error,'') NOT IN ('DEADLINE_EXPIRED','INVALID_BUSINESS_ID','INVALID_PAYLOAD')
                 FOR UPDATE
                """,(r,i)->new Outbox(r.getString(1),r.getString(2)),CREATE,due.purchase());
        if (candidates.isEmpty()) return;
        if (candidates.size()!=1 || !matches(candidates.get(0),due)) {
            events.exception(due.reservation(),null,"CREATE_OUTBOX_MISMATCH");
            return;
        }
        int changed=db.update("""
                UPDATE outbox_event SET state='PENDING'
                 WHERE event_id=? AND EXISTS (SELECT 1 FROM campaign_reservation WHERE reservation_id=?
                       AND create_by>UTC_TIMESTAMP(3) AND status='RESERVED' AND order_no IS NULL)
                """,candidates.get(0).id(),due.reservation());
        if (changed==1) db.update("UPDATE campaign_reservation SET create_replay_count=create_replay_count+1 WHERE reservation_id=?",
                due.reservation());
    }

    private boolean matches(Outbox event,Due due) {
        try {
            var json=messages.json();
            var envelope=json.readTree(event.payload());
            var trace=envelope.path("traceId").textValue();
            return envelope.path("schemaVersion").isIntegralNumber() && envelope.path("schemaVersion").asInt()==1
                    && event.id().equals(envelope.path("eventId").textValue())
                    && event.id().equals(UUID.fromString(event.id()).toString())
                    && due.purchase().equals(envelope.path("bizId").textValue())
                    && trace!=null && !trace.isBlank() && trace.length()<=128 && trace.equals(trace.strip())
                    && command(due).equals(json.treeToValue(envelope.path("payload"),Create.class));
        } catch (JsonProcessingException | IllegalArgumentException invalid) {
            return false;
        }
    }

    private void terminate(Due due,int attempts) {
        if (attempts>=MAX_TERMINATIONS) {
            events.exception(due.reservation(),null,"ORDER_TERMINATION_UNRESOLVED");
            db.update("""
                    UPDATE campaign_reservation SET next_check_at=UTC_TIMESTAMP(3)+INTERVAL 15 MINUTE
                     WHERE reservation_id=?
                    """,due.reservation());
            return;
        }
        if (Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM outbox_event WHERE topic=? AND biz_id=? AND state IN ('PENDING','SENDING'))
                """,Boolean.class,TERMINATE,due.purchase()))) return;
        messages.events().append(TERMINATE,due.purchase(),due.purchase(),command(due),null);
        db.update("UPDATE campaign_reservation SET terminate_count=terminate_count+1 WHERE reservation_id=?",
                due.reservation());
    }

    private Create command(Due due) {
        var snapshot=db.queryForObject("SELECT snapshot FROM purchase_request WHERE purchase_no=? AND reservation_id=?",
                String.class,id(due.purchase()),due.reservation());
        try {
            return new Create(due.purchase(),Long.toString(due.user()),"SECKILL",
                    messages.json().readValue(snapshot,Snapshot.class),Long.toString(due.reservation()),
                    due.createBy().toInstant(ZoneOffset.UTC));
        } catch (JsonProcessingException invalid) {
            throw new IllegalStateException("Invalid original purchase snapshot",invalid);
        }
    }
}
