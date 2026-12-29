package com.lingcanvas.ai.campaign;

import io.micrometer.core.instrument.MeterRegistry;
import java.time.LocalDateTime;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import com.lingcanvas.ai.trade.TradeMessages;
import org.apache.rocketmq.client.apis.ClientException;
import org.apache.rocketmq.client.apis.consumer.PushConsumer;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

import static com.lingcanvas.ai.campaign.CampaignReservations.requireOne;
import static com.lingcanvas.ai.trade.Trade.*;

@Configuration(proxyBeanMethods=false)
class ReservationEvents {
    private final JdbcTemplate db;
    private final TradeMessages messages;
    private final CampaignDbBudget budget;
    private final CampaignRuntime runtime;
    private final CampaignReservations reservations;
    private final CampaignQueueTasks tasks;
    private final MeterRegistry meters;

    ReservationEvents(JdbcTemplate db,TradeMessages messages,CampaignDbBudget budget,CampaignRuntime runtime,
                      CampaignReservations reservations,CampaignQueueTasks tasks) {
        this(db,messages,budget,runtime,reservations,tasks,(MeterRegistry) null);
    }

    @Autowired
    ReservationEvents(JdbcTemplate db,TradeMessages messages,CampaignDbBudget budget,CampaignRuntime runtime,
                      CampaignReservations reservations,CampaignQueueTasks tasks,
                      ObjectProvider<MeterRegistry> meters) {
        this(db,messages,budget,runtime,reservations,tasks,meters.getIfAvailable());
    }

    private ReservationEvents(JdbcTemplate db,TradeMessages messages,CampaignDbBudget budget,CampaignRuntime runtime,
                              CampaignReservations reservations,CampaignQueueTasks tasks,MeterRegistry meters) {
        this.db=db;
        this.messages=messages;
        this.budget=budget;
        this.runtime=runtime;
        this.reservations=reservations;
        this.tasks=tasks;
        this.meters=meters;
    }

    @Bean(destroyMethod="close")
    PushConsumer reservationSold() throws ClientException {
        return messages.listen("campaign-sold",PAID,Paid.class,budget::terminal,(event,trace)->paid(event));
    }

    @Bean(destroyMethod="close")
    PushConsumer reservationReleased() throws ClientException {
        return messages.listen("campaign-release",ORDER_CLOSED,OrderClosed.class,budget::terminal,(event,trace)->closed(event));
    }

    void paid(Paid event) {
        if (event.reservationId()==null) return;
        apply(new Evidence(id(event.reservationId()),id(event.orderNo()),id(event.purchaseNo()),
                id(event.userId()),event.credits(),null,true),false,null,null);
    }

    void closed(OrderClosed event) {
        if (event.reservationId()==null) return;
        apply(new Evidence(id(event.reservationId()),id(event.orderNo()),id(event.purchaseNo()),null,null,null,false),false,null,null);
    }

    record Evidence(long reservation,long order,long purchase,Long user,Long credits,Long amount,Boolean sold) {}
    private record Owner(long campaign,long user,long purchase,long credits,long amount,String mode) {}
    private record Quota(long reservation,String status) {}
    private record Reservation(String status,Long order,Long unverifiedOrder,LocalDateTime nextCheckAt) {}

    // Caller already owns the message or recovery transaction. All flows lock quota before reservation and stock.
    void observe(Evidence event) {
        apply(event,true,null,null);
    }

    void observe(Evidence event,LocalDateTime claimedUntil,LocalDateTime nextReview) {
        apply(event,true,claimedUntil,nextReview);
    }

    private void apply(Evidence event,boolean verifiedByOrder,LocalDateTime claimedUntil,LocalDateTime nextReview) {
        long started = System.nanoTime();
        String action = event.sold()==null ? "bind" : (event.sold() ? "sold" : "released");
        String source = verifiedByOrder ? "recovery" : "event";
        String outcome = "error";
        try {
            outcome = applyInternal(event, verifiedByOrder, claimedUntil, nextReview);
        } finally {
            if (meters != null) {
                meters.timer("ai.campaign.reservation.terminal",
                        "action", action, "source", source, "outcome", outcome)
                        .record(System.nanoTime() - started, TimeUnit.NANOSECONDS);
            }
        }
    }

    private String applyInternal(Evidence event,boolean verifiedByOrder,LocalDateTime claimedUntil,LocalDateTime nextReview) {
        var owners=db.query("""
                SELECT r.campaign_id,r.user_id,r.purchase_no,p.snapshot->>'$.credits',p.snapshot->>'$.amountFen',p.admission_mode
                  FROM campaign_reservation r JOIN purchase_request p ON p.purchase_no=r.purchase_no
                 WHERE r.reservation_id=?
                """,(row,i)->new Owner(row.getLong(1),row.getLong(2),row.getLong(3),row.getLong(4),row.getLong(5),row.getString(6)),
                event.reservation());
        if (owners.isEmpty()) {
            exception(event.reservation(),event.order(),"UNKNOWN_RESERVATION");
            return "exception";
        }
        var owner=owners.get(0);
        var route=runtime.terminal(owner.campaign());
        if (!route.mode().name().equals(owner.mode())) throw new IllegalStateException("Reservation mode does not match runtime");
        if (event.user()!=null && owner.user()!=event.user()) {
            exception(event.reservation(),event.order(),"ORDER_OWNER_MISMATCH");
            return "exception";
        }
        if (owner.purchase()!=event.purchase()
                || (event.credits()!=null && owner.credits()!=event.credits())
                || (event.amount()!=null && owner.amount()!=event.amount())) {
            exception(event.reservation(),event.order(),"ORDER_SNAPSHOT_MISMATCH");
            return "exception";
        }
        var quotas=db.query("""
                SELECT reservation_id,status FROM campaign_user_quota WHERE campaign_id=? AND user_id=? FOR UPDATE
                """,(row,i)->new Quota(row.getLong(1),row.getString(2)),owner.campaign(),owner.user());
        var row=db.queryForObject("""
                SELECT status,order_no,unverified_order_no,next_check_at FROM campaign_reservation WHERE reservation_id=? FOR UPDATE
                """,(r,i)->new Reservation(r.getString(1),r.getObject(2,Long.class),r.getObject(3,Long.class),
                r.getObject(4,LocalDateTime.class)),event.reservation());
        if (row.order()!=null && !Objects.equals(row.order(),event.order())) {
            exception(event.reservation(),event.order(),"ORDER_NUMBER_MISMATCH");
            return "exception";
        }
        String target=event.sold()==null ? null : event.sold() ? "SOLD" : "RELEASED";
        if (!"RESERVED".equals(row.status())) {
            if (target!=null && !target.equals(row.status())) {
                exception(event.reservation(),event.order(),"CONFLICTING_ORDER_RESULT");
                return "exception";
            }
            return "idempotent";
        }
        if (quotas.size()!=1 || quotas.get(0).reservation()!=event.reservation()
                || !"RESERVED".equals(quotas.get(0).status())) {
            exception(event.reservation(),event.order(),"QUOTA_MISMATCH");
            return "exception";
        }
        if (row.nextCheckAt()==null && target==null) {
            LoggerFactory.getLogger(ReservationEvents.class)
                    .warn("Reserved reservation {} had null next_check_at during observe; repairing", event.reservation());
            if (meters != null) meters.counter("lingcanvas.campaign.recovery.null_check.repaired").increment();
        }
        if (row.order()==null) {
            if (!verifiedByOrder) {
                if (row.unverifiedOrder()!=null && !Objects.equals(row.unverifiedOrder(),event.order())) {
                    exception(event.reservation(),event.order(),"ORDER_EVENT_DISAGREEMENT");
                }
                // An event cannot establish the first binding. A short scan verifies it outside this transaction.
                db.update("""
                        UPDATE campaign_reservation SET unverified_order_no=COALESCE(unverified_order_no,?),
                               next_check_at=LEAST(COALESCE(next_check_at,UTC_TIMESTAMP(3)),UTC_TIMESTAMP(3))
                         WHERE reservation_id=?
                        """,event.order(),event.reservation());
                return "unverified_deferred";
            }
            if (row.unverifiedOrder()!=null && !Objects.equals(row.unverifiedOrder(),event.order())) {
                exception(event.reservation(),row.unverifiedOrder(),"ORDER_NUMBER_MISMATCH");
            }
            if (target==null && claimedUntil!=null && nextReview!=null) {
                requireOne(db.update("""
                        UPDATE campaign_reservation
                           SET order_no=?,unverified_order_no=NULL,
                               next_check_at=CASE WHEN next_check_at=? OR next_check_at IS NULL THEN ? ELSE next_check_at END
                         WHERE reservation_id=? AND status='RESERVED' AND order_no IS NULL
                        """,event.order(),claimedUntil,nextReview,event.reservation()));
            } else {
                requireOne(db.update("""
                        UPDATE campaign_reservation SET order_no=?,unverified_order_no=NULL
                         WHERE reservation_id=? AND status='RESERVED' AND order_no IS NULL
                        """,event.order(),event.reservation()));
            }
        } else if (target==null && verifiedByOrder && claimedUntil!=null && nextReview!=null) {
            db.update("""
                    UPDATE campaign_reservation
                       SET next_check_at=CASE WHEN next_check_at=? OR next_check_at IS NULL THEN ? ELSE next_check_at END
                     WHERE reservation_id=? AND status='RESERVED' AND order_no=?
                    """,claimedUntil,nextReview,event.reservation(),event.order());
        }
        if (target==null) return "applied";
        requireOne(db.update("""
                UPDATE campaign_user_quota SET status=?,version=version+1
                 WHERE campaign_id=? AND user_id=? AND reservation_id=? AND status='RESERVED'
                """,target,owner.campaign(),owner.user(),event.reservation()));
        if (!event.sold()) {
            requireOne(db.update("UPDATE campaign SET available=available+1 WHERE campaign_id=? AND available<total",
                    owner.campaign()));
        }
        requireOne(db.update("""
                UPDATE campaign_reservation SET status=?,order_no=?,released_at=IF(?,NULL,UTC_TIMESTAMP(3)),next_check_at=NULL
                 WHERE reservation_id=? AND status='RESERVED'
                """,target,event.order(),event.sold(),event.reservation()));
        reservations.recordStock(owner.campaign(),event.reservation(),event.sold() ? "SELL" : "RELEASE",event.sold() ? 0 : 1);
        if (route.mode()==CampaignRuntime.Mode.REDIS_MQ) {
            tasks.append(route,event.reservation(),target);
        }
        return "applied";
    }

    void exception(long reservation,Long order,String reason) {
        db.update("""
                INSERT INTO reservation_exception(reservation_id,reason,order_no) VALUES (?,?,?)
                ON DUPLICATE KEY UPDATE reason=reason
                """,reservation,reason,order);
    }
}
