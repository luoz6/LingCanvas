package com.lingcanvas.ai.campaign;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.lingcanvas.ai.trade.TradeMessages;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicLong;
import io.micrometer.core.instrument.MeterRegistry;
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
    private final Timer lookupTime;
    private final AtomicLong dueCount=new AtomicLong();
    private final AtomicLong oldestDueSeconds=new AtomicLong();

    ReservationRecovery(JdbcTemplate db,TransactionTemplate tx,TradeMessages messages,
                        CampaignOrders orders,ReservationEvents events,
                        @Qualifier("reservationLookups") ExecutorService lookups,MeterRegistry registry) {
        this.db=db;
        this.tx=new TransactionTemplate(tx.getTransactionManager());
        this.tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.messages=messages;
        this.orders=orders;
        this.events=events;
        this.lookups=lookups;
        this.lookupTime=registry.timer("lingcanvas.campaign.order.lookup");
        registry.gauge("lingcanvas.campaign.recovery.due",dueCount);
        registry.gauge("lingcanvas.campaign.recovery.oldest.due.seconds",oldestDueSeconds);
    }

    private record Due(long reservation, String purchase, long user, LocalDateTime createBy) {}

    @Scheduled(fixedDelayString="${ai.campaign.recovery-ms:2000}",scheduler="reservationScheduler")
    void scan() {
        for (int batch=0;batch<MAX_BATCHES_PER_SCAN;batch++) {
            var due=claim();
            CompletableFuture.allOf(due.stream()
                    .map(row->CompletableFuture.runAsync(()->check(row),lookups))
                    .toArray(CompletableFuture[]::new)).join();
            if (due.size()<RecoveryScheduling.BATCH_SIZE) break;
        }
        db.query("""
                SELECT COUNT(*),COALESCE(TIMESTAMPDIFF(SECOND,MIN(created_at),UTC_TIMESTAMP(3)),0)
                  FROM campaign_reservation WHERE status='RESERVED' AND next_check_at<=UTC_TIMESTAMP(3)
                """,rs->{
            dueCount.set(rs.getLong(1));
            oldestDueSeconds.set(Math.max(0,rs.getLong(2)));
        });
    }

    private void check(Due due) {
        try {
            reconcile(due);
        } catch (RuntimeException retryLater) {
            LoggerFactory.getLogger(ReservationRecovery.class).warn("Reservation {} is still pending ({})",
                    due.reservation(),retryLater.getClass().getSimpleName());
        }
    }

    private List<Due> claim() {
        return tx.execute(status -> {
            var due=db.query("""
                    SELECT reservation_id,purchase_no,user_id,create_by FROM campaign_reservation
                     FORCE INDEX (ix_reservation_check)
                     WHERE status='RESERVED' AND next_check_at<=UTC_TIMESTAMP(3)
                     ORDER BY next_check_at,reservation_id LIMIT ? FOR UPDATE SKIP LOCKED
                    """,(r,i)->new Due(r.getLong(1),r.getString(2),r.getLong(3),r.getObject(4,LocalDateTime.class)),
                    RecoveryScheduling.BATCH_SIZE);
            for (var row : due) {
                db.update("""
                        UPDATE campaign_reservation SET next_check_at=CASE
                            WHEN create_by>UTC_TIMESTAMP(3) THEN LEAST(create_by,UTC_TIMESTAMP(3)+INTERVAL 15 SECOND)
                            ELSE UTC_TIMESTAMP(3)+INTERVAL 60 SECOND END
                         WHERE reservation_id=?
                        """,row.reservation());
            }
            return due;
        });
    }

    private void reconcile(Due due) {
        var view=lookupTime.record(()->orders.lookup(due.purchase(),due.user()));
        if (view==null) {
            tx.executeWithoutResult(s->missing(due));
            return;
        }
        long order=id(view.orderNo());
        if (!Long.toString(due.reservation()).equals(view.reservationId())) {
            events.exception(due.reservation(),order,"ORDER_RESERVATION_MISMATCH");
            return;
        }
        Boolean sold=switch(view.orderStatus()) {
            case "PAID" -> true;
            case "CLOSED" -> false;
            case "PENDING_PAYMENT","CLOSING" -> null;
            default -> throw new IllegalStateException("Unexpected order status");
        };
        tx.executeWithoutResult(s->events.observe(new ReservationEvents.Evidence(due.reservation(),order,
                id(due.purchase()),due.user(),view.credits(),view.amountFen(),sold)));
    }

    private record Missing(int terminations,int replays,boolean expired,Long boundOrder) {}

    private void missing(Due due) {
        var rows=db.query("""
                SELECT terminate_count,create_replay_count,create_by<=UTC_TIMESTAMP(3),order_no
                  FROM campaign_reservation WHERE reservation_id=? AND status='RESERVED' FOR UPDATE
                """,(r,i)->new Missing(r.getInt(1),r.getInt(2),r.getBoolean(3),r.getObject(4,Long.class)),due.reservation());
        if (rows.isEmpty()) return;
        var row=rows.get(0);
        if (row.boundOrder()!=null) {
            events.exception(due.reservation(),row.boundOrder(),"BOUND_ORDER_NOT_FOUND");
        } else if (row.expired()) {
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
