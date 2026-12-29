package com.lingcanvas.ai.order;

import com.lingcanvas.ai.trade.TradeMessages;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import org.apache.rocketmq.client.apis.ClientException;
import org.apache.rocketmq.client.apis.consumer.PushConsumer;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import static com.lingcanvas.ai.trade.Trade.*;
import static org.springframework.http.HttpStatus.NOT_FOUND;

@Configuration(proxyBeanMethods = false)
class OrderExpiry {
    static final int MAX_RECHECKS = 6;
    private final JdbcTemplate db;
    private final TradeMessages messages;
    private final TransactionTemplate scanTx;
    private final MeterRegistry meters;

    OrderExpiry(JdbcTemplate db, TradeMessages messages, TransactionTemplate tx) {
        this(db, messages, tx, (MeterRegistry) null);
    }

    @Autowired
    OrderExpiry(JdbcTemplate db, TradeMessages messages, TransactionTemplate tx, ObjectProvider<MeterRegistry> meters) {
        this(db, messages, tx, meters == null ? null : meters.getIfAvailable());
    }

    OrderExpiry(JdbcTemplate db, TradeMessages messages, TransactionTemplate tx, MeterRegistry meters) {
        this.db = db;
        this.messages = messages;
        this.scanTx = new TransactionTemplate(tx.getTransactionManager());
        this.scanTx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.meters = meters;
    }

    @Bean(destroyMethod = "close")
    PushConsumer dueOrders() throws ClientException {
        return messages.listen("order-expire", EXPIRE, Expire.class, this::expire);
    }

    @Bean(destroyMethod = "close")
    PushConsumer closedPayments() throws ClientException {
        return messages.listen("order-close", PAYMENT_CLOSED, PaymentClosed.class, this::closed);
    }

    // All message handlers already run in the consumer's local transaction.
    void expire(Expire event, String trace) {
        var sample = meters == null ? null : Timer.start(meters);
        String outcome = "error";
        try {
            var due = db.query("""
                    SELECT order_no,amount_fen,expire_at FROM orders
                     WHERE order_no=? AND status='PENDING_PAYMENT' AND expire_at=? AND expire_at<=UTC_TIMESTAMP(3)
                     FOR UPDATE
                    """, OrderExpiry::request, id(event.orderNo()), utc(event.expireAt()));
            if (!due.isEmpty()) {
                begin(due.get(0),trace);
                outcome = "closing";
            } else {
                outcome = "noop";
            }
        } finally {
            if (sample != null) sample.stop(meters.timer("ai.order.stage", "stage", "expire", "outcome", outcome));
        }
    }

    private static CloseRequest request(java.sql.ResultSet row, int index) throws java.sql.SQLException {
        return new CloseRequest(row.getString(1),row.getLong(2),
                row.getObject(3, LocalDateTime.class).toInstant(ZoneOffset.UTC));
    }

    private static LocalDateTime utc(Instant time) {
        return LocalDateTime.ofInstant(time, ZoneOffset.UTC);
    }

    private void begin(CloseRequest request, String trace) {
        var sample = meters == null ? null : Timer.start(meters);
        if (db.update("""
                UPDATE orders SET status='CLOSING',close_early=?,check_count=0,next_check_at=UTC_TIMESTAMP(3)+INTERVAL 60 SECOND
                 WHERE order_no=? AND status='PENDING_PAYMENT'
                   AND expire_at=? AND (? OR expire_at<=UTC_TIMESTAMP(3))
                """,request.early(),id(request.orderNo()),utc(request.expireAt()),request.early()) == 1) {
            messages.events().append(CLOSE_REQUEST, request.orderNo(), trace, request, null);
            if (sample != null) sample.stop(meters.timer("ai.order.stage", "stage", "close_begin", "outcome", "ok"));
        }
    }

    void cancel(String orderNo,long user) {
        scanTx.executeWithoutResult(s->{
            var states=db.queryForList("SELECT status FROM orders WHERE order_no=? AND user_id=? FOR UPDATE",
                    String.class,id(orderNo),user);
            if (states.isEmpty()) throw new ResponseStatusException(NOT_FOUND,"ORDER_NOT_FOUND");
            if (!"PENDING_PAYMENT".equals(states.get(0))) return;
            var order=db.queryForObject("SELECT order_no,amount_fen,expire_at FROM orders WHERE order_no=?",
                    OrderExpiry::request,id(orderNo));
            begin(new CloseRequest(order.orderNo(),order.amountFen(),order.expireAt(),true),orderNo);
        });
    }

    @Scheduled(fixedDelayString = "${ai.order.expiry-scan-ms:5000}")
    void scan() {
        scanTx.executeWithoutResult(status -> {
            var overdue = db.query("""
                    SELECT order_no,amount_fen,expire_at FROM orders FORCE INDEX (ix_expire)
                     WHERE status='PENDING_PAYMENT' AND expire_at<=UTC_TIMESTAMP(3)-INTERVAL 10 SECOND
                     ORDER BY expire_at,order_no LIMIT 32 FOR UPDATE SKIP LOCKED
                    """, OrderExpiry::request);
            overdue.forEach(row -> begin(row,row.orderNo()));
        });

        // A lost close request or reply must not leave an order permanently waiting.
        // A fresh check has its own event ID. An Outbox retry retains the old one.
        scanTx.executeWithoutResult(status -> {
            var pending = db.query("""
                    SELECT order_no,amount_fen,expire_at,check_count,close_early FROM orders o FORCE INDEX (ix_recheck)
                     WHERE status='CLOSING' AND next_check_at<=UTC_TIMESTAMP(3)
                       AND (close_early OR expire_at<=UTC_TIMESTAMP(3))
                       AND NOT EXISTS (SELECT 1 FROM outbox_event e WHERE e.topic=?
                           AND e.biz_id=CAST(o.order_no AS CHAR) AND e.state IN ('PENDING','SENDING'))
                     ORDER BY next_check_at,order_no LIMIT 32 FOR UPDATE OF o SKIP LOCKED
                    """, (r,i) -> new Check(new CloseRequest(r.getString(1),r.getLong(2),
                            r.getObject(3,LocalDateTime.class).toInstant(ZoneOffset.UTC),r.getBoolean(5)),r.getInt(4)), CLOSE_REQUEST);
            for (var check : pending) {
                var row = check.request();
                if (check.count() >= MAX_RECHECKS) {
                    db.update("UPDATE orders SET next_check_at=NULL WHERE order_no=?",id(row.orderNo()));
                    OrderExceptions.record(db,messages,row.orderNo(),"CLOSE_UNRESOLVED",row);
                    continue;
                }
                int delay = Math.min(1800,120 << check.count());
                db.update("""
                        UPDATE orders SET next_check_at=TIMESTAMPADD(SECOND,?,UTC_TIMESTAMP(3)),
                               check_count=check_count+1 WHERE order_no=?
                        """,delay,id(row.orderNo()));
                messages.events().append(CLOSE_REQUEST,row.orderNo(),row.orderNo(),row,null);
            }
        });
    }

    private record Check(CloseRequest request,int count) {}

    void closed(PaymentClosed event, String trace) {
        var sample = meters == null ? null : Timer.start(meters);
        String outcome = "error";
        try {
            long no = id(event.orderNo());
            record Receipt(String purchase,String reservation,String state,String payment,boolean matches,boolean early) {}
            var row = db.queryForObject("""
                    SELECT purchase_no,reservation_id,status,payment_no,amount_fen=? AND expire_at=?,close_early
                      FROM orders WHERE order_no=? FOR UPDATE
                    """, (r,n) -> new Receipt(r.getString(1),r.getString(2),r.getString(3),r.getString(4),r.getBoolean(5),r.getBoolean(6)),
                    event.amountFen(),utc(event.expireAt()),no);
            if (!row.matches() || (event.early() && !row.early()) || "PAID".equals(row.state()) ||
                    ("CLOSED".equals(row.state()) && !java.util.Objects.equals(row.payment(),event.paymentNo()))) {
                OrderExceptions.record(db,messages,event.orderNo(),"CLOSURE_MISMATCH",event);
                outcome = "mismatch";
                return;
            }
            if ("CLOSED".equals(row.state())) {
                outcome = "duplicate";
                return;
            }
            if (db.update("""
                    UPDATE orders SET status='CLOSED',next_check_at=NULL,payment_no=? WHERE order_no=? AND status='CLOSING'
                     AND (close_early OR expire_at<=UTC_TIMESTAMP(3))
                    """, event.paymentNo()==null ? null : id(event.paymentNo()),no) != 1)
                throw new IllegalStateException("Order cannot accept closure");
            messages.events().append(ORDER_CLOSED,event.orderNo(),trace,
                    new OrderClosed(event.orderNo(),row.purchase(),row.reservation()),null);
            outcome = "ok";
        } finally {
            if (sample != null) sample.stop(meters.timer("ai.order.stage", "stage", "closed", "outcome", outcome));
        }
    }
}
