package com.lingcanvas.ai.creation;

import com.lingcanvas.ai.trade.OutboxInspection;
import com.lingcanvas.ai.trade.ReconciliationOrders;
import com.lingcanvas.ai.trade.ReconciliationReservations;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import jakarta.annotation.PreDestroy;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import static com.lingcanvas.ai.creation.ReconciliationCases.*;
import static com.lingcanvas.ai.creation.ReconciliationCases.Kind.*;
import static com.lingcanvas.ai.creation.ReconciliationSources.Service.*;

@Component
class ReconciliationScanner {
    private static final Logger LOG=LoggerFactory.getLogger(ReconciliationScanner.class);
    private static final LocalDateTime START=LocalDateTime.of(1970,1,1,0,0);
    record Cursor(LocalDateTime at,String id) {}
    record Lease(String source,String token,LocalDateTime watermark,LocalDateTime until,Cursor after) {}
    record Page(List<Finding> findings,Cursor next) {}

    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final ReconciliationSources sources;
    private final ReconciliationFacts facts;
    private final ReconciliationCases cases;
    private final boolean enabled;
    private final MeterRegistry meters;
    private final ThreadPoolExecutor worker=new ThreadPoolExecutor(1,1,0,TimeUnit.SECONDS,
            new SynchronousQueue<>(),task -> new Thread(task,"creation-reconciliation"),
            new ThreadPoolExecutor.DiscardPolicy());

    ReconciliationScanner(JdbcTemplate db,TransactionTemplate transactions,ReconciliationSources sources,
                          ReconciliationFacts facts,ReconciliationCases cases,
                          boolean enabled) {
        this(db,transactions,sources,facts,cases,enabled,(MeterRegistry) null);
    }

    @Autowired
    ReconciliationScanner(JdbcTemplate db,TransactionTemplate transactions,ReconciliationSources sources,
                          ReconciliationFacts facts,ReconciliationCases cases,
                          @Value("${AI_RECONCILIATION_ENABLED:false}") boolean enabled,
                          ObjectProvider<MeterRegistry> meters) {
        this(db,transactions,sources,facts,cases,enabled,meters==null ? null : meters.getIfAvailable());
    }

    ReconciliationScanner(JdbcTemplate db,TransactionTemplate transactions,ReconciliationSources sources,
                          ReconciliationFacts facts,ReconciliationCases cases,
                          boolean enabled,MeterRegistry meters) {
        this.db=db;
        tx=new TransactionTemplate(transactions.getTransactionManager());
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.sources=sources;
        this.facts=facts;
        this.cases=cases;
        this.enabled=enabled;
        this.meters=meters;
    }

    boolean isEnabled() { return enabled; }

    @Scheduled(fixedDelayString="${ai.reconciliation.tick-ms:5000}")
    void wake() {
        if (enabled) worker.execute(this::scan);
    }

    @PreDestroy
    void stop() { worker.shutdownNow(); }

    void scan() {
        for (var source : List.of(ORDER,PAY)) {
            scanPage(source.name(),true,lease -> payments(source,lease));
        }
        for (var source : ReconciliationSources.Service.values()) {
            for (var state : OutboxInspection.State.values()) {
                scanPage(source.name()+"_"+state.name(),false,lease -> outbox(source,state,lease));
            }
        }
        scanPage("TASKS",false,this::tasks);
        scanPage("COSTS",false,this::costs);
        isolate("DUE_CASES",this::recheck);
    }

    private void scanPage(String source,boolean incremental,Function<Lease,Page> reader) {
        isolate(source,() -> {
            var lease=claim(source,incremental);
            if (lease==null) return;
            var sample=meters==null ? null : Timer.start(meters);
            String outcome="error";
            try {
                LocalDateTime observedAt=now();
                Page page=reader.apply(lease);
                commit(lease,page,observedAt);
                if (meters!=null) {
                    for (var f : page.findings()) {
                        meters.counter("ai.reconciliation.findings","kind",f.key().kind().name(),
                                "status",f.status().name(),"pending",Boolean.toString(f.pending())).increment();
                    }
                }
                outcome="ok";
            } catch (RuntimeException unavailable) {
                db.update("""
                        UPDATE reconcile_checkpoint SET lease_until=NULL,lease_token=NULL,
                               next_run_at=UTC_TIMESTAMP(3)+INTERVAL 30 SECOND WHERE source=? AND lease_token=?
                        """,source,lease.token());
                throw unavailable;
            } finally {
                if (sample!=null) {
                    sample.stop(meters.timer("ai.reconciliation.scan.duration","source",source,"outcome",outcome));
                }
            }
        });
    }

    Lease claim(String source,boolean incremental) {
        return tx.execute(status -> {
            db.update("""
                    INSERT IGNORE INTO reconcile_checkpoint(source) VALUES (?)
                    """,source);
            var rows=db.query("""
                    SELECT watermark,scan_until,cursor_at,cursor_id FROM reconcile_checkpoint
                     WHERE source=? AND next_run_at<=UTC_TIMESTAMP(3)
                       AND (lease_until IS NULL OR lease_until<=UTC_TIMESTAMP(3)) FOR UPDATE SKIP LOCKED
                    """,(r,n) -> new Lease(source,UUID.randomUUID().toString(),r.getObject(1,LocalDateTime.class),
                    r.getObject(2,LocalDateTime.class),new Cursor(r.getObject(3,LocalDateTime.class),r.getString(4))),source);
            if (rows.isEmpty()) return null;
            var saved=rows.get(0);
            LocalDateTime until=saved.until()==null ? now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS) : saved.until();
            Cursor after=saved.after().id()==null
                    ? new Cursor(incremental && saved.watermark()!=null ? saved.watermark().minusMinutes(10) : START,
                    incremental ? "0" : "") : saved.after();
            db.update("""
                    UPDATE reconcile_checkpoint SET scan_until=?,lease_token=?,lease_until=UTC_TIMESTAMP(3)+INTERVAL 1 MINUTE
                     WHERE source=?
                    """,until,saved.token(),source);
            return new Lease(source,saved.token(),saved.watermark(),until,after);
        });
    }

    void commit(Lease lease,Page page,LocalDateTime observedAt) {
        tx.executeWithoutResult(status -> {
            if (db.queryForList("""
                    SELECT source FROM reconcile_checkpoint WHERE source=? AND lease_token=?
                       AND lease_until>UTC_TIMESTAMP(3) FOR UPDATE
                    """,String.class,lease.source(),lease.token()).isEmpty()) return;
            page.findings().forEach(finding -> cases.observe(finding,observedAt));
            var next=page.next();
            if (next==null) {
                db.update("""
                        UPDATE reconcile_checkpoint SET watermark=scan_until,scan_until=NULL,cursor_at=NULL,cursor_id=NULL,
                               lease_token=NULL,lease_until=NULL,next_run_at=UTC_TIMESTAMP(3)+INTERVAL 5 MINUTE WHERE source=?
                        """,lease.source());
            } else {
                db.update("""
                        UPDATE reconcile_checkpoint SET cursor_at=?,cursor_id=?,lease_token=NULL,lease_until=NULL
                         WHERE source=?
                        """,next.at(),next.id(),lease.source());
            }
        });
    }

    private Page payments(ReconciliationSources.Service source,Lease lease) {
        var page=sources.changes(source,lease.after().at(),lease.after().id(),lease.until());
        var changed=index(page.items(),ReconciliationOrders.Fact::orderNo);
        var ids=List.copyOf(changed.keySet());
        var peers=index(sources.orders(source==ORDER ? PAY : ORDER,ids),ReconciliationOrders.Fact::orderNo);
        var grants=facts.grants(ids);
        var reservationOrderCounts=new HashMap<String,Integer>();
        for (var id : ids) {
            var order=source==ORDER ? changed.get(id) : peers.get(id);
            if (order!=null && order.reservationId()!=null) {
                reservationOrderCounts.merge(order.reservationId(),1,Integer::sum);
            }
        }
        var reservationIds=List.copyOf(reservationOrderCounts.keySet());
        boolean reservationsChecked=!reservationIds.isEmpty();
        var reservations=reservationsChecked
                ? index(sources.reservations(reservationIds),ReconciliationReservations.Fact::reservationId)
                : Map.<String,ReconciliationReservations.Fact>of();
        var findings=new ArrayList<Finding>();
        LocalDateTime now=now();
        for (var id : ids.stream().sorted().toList()) {
            try {
                var order=source==ORDER ? changed.get(id) : peers.get(id);
                var pay=source==PAY ? changed.get(id) : peers.get(id);
                var res=order==null || order.reservationId()==null ? null : reservations.get(order.reservationId());
                boolean dupRes=order!=null && order.reservationId()!=null
                        && reservationOrderCounts.getOrDefault(order.reservationId(),0)>1;
                var mismatch=facts.payment(PAYMENT_MISMATCH,id,order,pay,grants.get(id),res,reservationsChecked,dupRes,now);
                if (mismatch!=null) findings.add(mismatch);
                else add(findings,facts.payment(PAID_NO_GRANT,id,order,pay,grants.get(id),res,reservationsChecked,dupRes,now));
            } catch (RuntimeException rowError) {
                LOG.error("Reconciliation row evaluation failed source={} orderNo={} type={}",
                        source,id,rowError.getClass().getSimpleName(),rowError);
                if (meters!=null) {
                    meters.counter("ai.reconciliation.row.errors","source",source.name()).increment();
                }
                findings.add(new Finding(
                        new Key(PAYMENT_MISMATCH,"ORDER",id),
                        Status.MANUAL,
                        Map.of(
                                "conflictType","RECONCILIATION_EVALUATION_ERROR",
                                "source",source.name(),
                                "errorType",rowError.getClass().getSimpleName()),
                        now.plusDays(1)));
            }
        }
        Cursor next=null;
        if (page.hasMore()) {
            var last=page.items().get(page.items().size()-1);
            next=new Cursor(last.updatedAt(),last.orderNo());
        }
        return new Page(findings,next);
    }

    private Page outbox(ReconciliationSources.Service source,OutboxInspection.State state,Lease lease) {
        var page=sources.outbox(source,lease.until(),new OutboxInspection.Cursor(state,lease.after().at(),lease.after().id()));
        var now=now();
        var findings=page.items().stream().map(event -> facts.outbox(source.name(),event,now))
                .filter(java.util.Objects::nonNull).toList();
        var next=page.nextCursor();
        return new Page(findings,next==null ? null : new Cursor(next.at(),next.eventId()));
    }

    private Page tasks(Lease lease) {
        var rows=facts.tasks(afterId(lease),false,lease.until());
        var findings=new ArrayList<Finding>();
        var now=now();
        for (var task : rows) {
            add(findings,facts.task(TASK_LEDGER,task,now));
            add(findings,facts.task(FROZEN_OVERDUE,task,now));
        }
        return new Page(findings,rows.size()<100 ? null : new Cursor(START,rows.get(99).id()));
    }

    private Page costs(Lease lease) {
        var rows=facts.costs(afterId(lease),false,lease.until());
        var now=now();
        return new Page(rows.stream().map(row -> facts.cost(row,now)).filter(java.util.Objects::nonNull).toList(),
                rows.size()<100 ? null : new Cursor(START,rows.get(99).id()));
    }

    void recheck() {
        var checks=cases.claimDue();
        var payments=checks.stream().filter(check -> check.key().type().equals("ORDER")
                && check.key().kind()!=OUTBOX_FAILED).toList();
        checkGroup(payments,() -> {
            var ids=payments.stream().map(check -> check.key().id()).distinct().toList();
            var orders=index(sources.orders(ORDER,ids),ReconciliationOrders.Fact::orderNo);
            var pay=index(sources.orders(PAY,ids),ReconciliationOrders.Fact::orderNo);
            var grants=facts.grants(ids);
            var reservationIds=orders.values().stream()
                    .map(ReconciliationOrders.Fact::reservationId)
                    .filter(Objects::nonNull)
                    .distinct()
                    .toList();
            boolean reservationsChecked=!reservationIds.isEmpty();
            var reservations=reservationsChecked
                    ? index(sources.reservations(reservationIds),ReconciliationReservations.Fact::reservationId)
                    : Map.<String,ReconciliationReservations.Fact>of();
            LocalDateTime now=now();
            return check -> {
                String id=check.key().id();
                if (!orders.containsKey(id) && !pay.containsKey(id)) return ReconciliationFacts.missing(check.key(),now);
                var order=orders.get(id);
                var res=order==null || order.reservationId()==null ? null : reservations.get(order.reservationId());
                return facts.payment(check.key().kind(),id,order,pay.get(id),grants.get(id),res,reservationsChecked,now);
            };
        });
        for (var service : ReconciliationSources.Service.values()) {
            var outbox=checks.stream().filter(check -> check.key().kind()==OUTBOX_FAILED
                    && check.key().type().equals(service.name())).toList();
            checkGroup(outbox,() -> {
                var events=index(sources.events(service,outbox.stream().map(row -> row.key().id()).toList()),
                        OutboxInspection.Event::eventId);
                LocalDateTime now=now();
                return check -> events.containsKey(check.key().id())
                        ? facts.outbox(service.name(),events.get(check.key().id()),now)
                        : ReconciliationFacts.missing(check.key(),now);
            });
        }
        for (var check : checks) {
            if (check.key().kind()==TASK_LEDGER || check.key().kind()==FROZEN_OVERDUE || check.key().kind()==COST_UNKNOWN) {
                checkGroup(List.of(check),() -> this::localCheck);
            }
        }
    }

    private Finding localCheck(Check check) {
        var now=now();
        long id=Long.parseLong(check.key().id());
        if (check.key().kind()==COST_UNKNOWN) {
            var rows=facts.costs(id,true,now);
            return rows.isEmpty() ? ReconciliationFacts.missing(check.key(),now) : facts.cost(rows.get(0),now);
        }
        var rows=facts.tasks(id,true,now);
        return rows.isEmpty() ? ReconciliationFacts.missing(check.key(),now) : facts.task(check.key().kind(),rows.get(0),now);
    }

    private void checkGroup(List<Check> checks,java.util.function.Supplier<Function<Check,Finding>> load) {
        if (checks.isEmpty()) return;
        LocalDateTime observedAt=now();
        Function<Check,Finding> reader;
        try {
            reader=load.get();
        } catch (RuntimeException unavailable) {
            LOG.warn("Reconciliation evidence unavailable for {} ({})",checks.get(0).key().type(),
                    unavailable.getClass().getSimpleName());
            for (var check : checks) {
                isolate("CASE_RETRY",() -> cases.checked(check,null,false,observedAt,now()));
            }
            return;
        }
        for (var check : checks) {
            try {
                var finding=reader.apply(check);
                cases.checked(check,finding,true,observedAt,now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS));
            } catch (RuntimeException rowError) {
                LOG.error("Reconciliation recheck evaluation failed kind={} type={} id={} typeError={}",
                        check.key().kind(),check.key().type(),check.key().id(),rowError.getClass().getSimpleName(),rowError);
                if (meters!=null) {
                    meters.counter("ai.reconciliation.row.errors","source","RECHECK").increment();
                }
                var errorFinding=new Finding(
                        check.key(),
                        Status.MANUAL,
                        Map.of(
                                "conflictType","RECONCILIATION_EVALUATION_ERROR",
                                "source","RECHECK",
                                "errorType",rowError.getClass().getSimpleName()),
                        observedAt.plusDays(1));
                isolate("CASE_ERROR",() -> cases.checked(check,errorFinding,true,observedAt,now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS)));
            }
        }
    }

    private LocalDateTime now() {
        return db.queryForObject("SELECT UTC_TIMESTAMP(6)",(row,n) -> row.getObject(1,LocalDateTime.class));
    }

    private static long afterId(Lease lease) { return lease.after().id().isEmpty() ? 0 : Long.parseLong(lease.after().id()); }
    private static void add(List<Finding> rows,Finding finding) { if (finding!=null) rows.add(finding); }
    private static <T> Map<String,T> index(List<T> list,Function<T,String> key) {
        return list.stream().collect(Collectors.toMap(key,Function.identity()));
    }

    private static void isolate(String source,Runnable action) {
        try { action.run(); }
        catch (RuntimeException error) {
            LOG.warn("Reconciliation scan deferred source={} type={}",source,error.getClass().getSimpleName());
        }
    }
}
