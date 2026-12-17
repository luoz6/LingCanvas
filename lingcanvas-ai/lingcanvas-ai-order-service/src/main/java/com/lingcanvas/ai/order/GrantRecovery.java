package com.lingcanvas.ai.order;

import com.lingcanvas.ai.trade.TradeMessages;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;

import static com.lingcanvas.ai.trade.Trade.*;

@Component
class GrantRecovery {
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final RestClient creation;
    private final TradeMessages messages;
    private final OrderEvents orders;

    GrantRecovery(JdbcTemplate db, TransactionTemplate tx, RestClient client, TradeMessages messages,
                  OrderEvents orders, @Value("${AI_CREATION_URL:http://127.0.0.1:16104}") String url) {
        this.db = db;
        this.tx = tx;
        this.creation = client.mutate().baseUrl(url).build();
        this.messages = messages;
        this.orders = orders;
    }

    @Scheduled(fixedDelayString = "${ai.order.grant-scan-ms:10000}")
    void scan() {
        var due = db.queryForList("""
                SELECT order_no FROM orders FORCE INDEX (ix_recheck)
                 WHERE status='PAID' AND fulfillment_status='PENDING' AND next_check_at<=UTC_TIMESTAMP(3)
                 ORDER BY next_check_at,order_no LIMIT 32
                """,String.class);
        for (String no : due) {
            try {
                // No database locks during HTTP. Only a definitive 204 authorizes redelivery.
                var result = creation.get().uri("/internal/grants/{no}",no).retrieve().toEntity(GrantEvidence.class);
                if (result.getStatusCode().value()==204) {
                    reconcile(no,null);
                } else if (result.getStatusCode().value()==200 && result.getBody()!=null) {
                    reconcile(no,result.getBody());
                } else {
                    throw new IllegalStateException("Unexpected ledger response");
                }
            } catch (RuntimeException failure) {
                db.update("""
                        UPDATE orders SET next_check_at=UTC_TIMESTAMP(3)+INTERVAL 5 MINUTE
                         WHERE order_no=? AND status='PAID' AND fulfillment_status='PENDING'
                           AND next_check_at<=UTC_TIMESTAMP(3)
                        """,id(no));
                LoggerFactory.getLogger(GrantRecovery.class).warn("Grant check failed for order {}",no,failure);
            }
        }
    }

    private record Due(String user,long credits,int checks,String reservation,String purchase) {}
    private record Event(String eventId,String state,int attempts,boolean ready,boolean matches) {}

    private void reconcile(String no, GrantEvidence evidence) {
        tx.executeWithoutResult(s -> {
            var due = db.query("""
                    SELECT user_id,credits,check_count,reservation_id,purchase_no FROM orders
                     WHERE order_no=? AND status='PAID' AND fulfillment_status='PENDING'
                       AND next_check_at<=UTC_TIMESTAMP(3) FOR UPDATE
                    """,(r,i) -> new Due(r.getString(1),r.getLong(2),r.getInt(3),r.getString(4),r.getString(5)),id(no));
            if (due.isEmpty()) return; // Another scanner or the original receipt got here first.
            var order = due.get(0);
            if (evidence!=null) {
                if (!no.equals(evidence.orderNo()) || !order.user().equals(evidence.userId())
                        || order.credits()!=evidence.credits()) {
                    stop(no,"GRANT_MISMATCH",evidence);
                    return;
                }
                orders.fulfill(new Granted(no,evidence.ledgerId(),evidence.credits()),no);
                return;
            }
            var events = db.query("""
                    SELECT event_id,state,attempts,next_send_at<=UTC_TIMESTAMP(3),
                           payload->>'$.eventId'=event_id AND payload->>'$.bizId'=biz_id
                           AND payload->>'$.payload.orderNo'=biz_id AND payload->>'$.payload.userId'=?
                           AND payload->>'$.payload.credits'=? AND payload->>'$.schemaVersion'='1'
                           AND (NULLIF(payload->>'$.payload.reservationId','null') <=> ?)
                           AND (? IS NULL OR payload->>'$.payload.purchaseNo'=?)
                      FROM outbox_event WHERE topic=? AND biz_id=? FOR UPDATE
                    """,(r,i) -> new Event(r.getString(1),r.getString(2),r.getInt(3),r.getBoolean(4),r.getBoolean(5)),
                    order.user(),Long.toString(order.credits()),order.reservation(),order.reservation(),order.purchase(),PAID,no);
            if (events.size()!=1 || !events.get(0).matches()) {
                stop(no,"PAID_EVENT_MISMATCH",events);
                return;
            }
            var event = events.get(0);
            boolean retry = event.ready() && ("FAILED".equals(event.state()) || "SENT".equals(event.state()));
            if (retry && (order.checks()>=3 || event.attempts()>=13)) {
                stop(no,"GRANT_UNRESOLVED",event);
                return;
            }
            if (retry) {
                // Preserve the original envelope, consumer deduplication key and lifetime attempt count.
                db.update("UPDATE outbox_event SET state='PENDING' WHERE event_id=?",event.eventId());
            }
            db.update("""
                    UPDATE orders SET check_count=check_count+?,next_check_at=UTC_TIMESTAMP(3)+INTERVAL 5 MINUTE
                     WHERE order_no=?
                    """,retry ? 1 : 0,id(no));
        });
    }

    private void stop(String no,String reason,Object evidence) {
        db.update("UPDATE orders SET next_check_at=NULL WHERE order_no=?",id(no));
        OrderExceptions.record(db,messages,no,reason,evidence);
    }
}
