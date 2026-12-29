package com.lingcanvas.ai.order;

import com.lingcanvas.ai.trade.TradeMessages;
import com.fasterxml.jackson.core.JsonProcessingException;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.concurrent.TimeUnit;
import org.apache.rocketmq.client.apis.ClientException;
import org.apache.rocketmq.client.apis.consumer.PushConsumer;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

import static com.lingcanvas.ai.trade.Trade.*;

@Configuration(proxyBeanMethods = false)
class OrderEvents {
    private final JdbcTemplate db;
    private final TradeMessages messages;
    private final MeterRegistry meters;

    OrderEvents(JdbcTemplate db, TradeMessages messages) {
        this(db, messages, (MeterRegistry) null);
    }

    @Autowired
    OrderEvents(JdbcTemplate db, TradeMessages messages, ObjectProvider<MeterRegistry> meters) {
        this(db, messages, meters == null ? null : meters.getIfAvailable());
    }

    OrderEvents(JdbcTemplate db, TradeMessages messages, MeterRegistry meters) {
        this.db = db;
        this.messages = messages;
        this.meters = meters;
    }

    @Bean(destroyMethod = "close")
    PushConsumer newOrders() throws ClientException {
        return messages.listen("order-create", CREATE, Create.class, this::create);
    }

    @Bean(destroyMethod = "close")
    PushConsumer terminatedPurchases() throws ClientException {
        return messages.listen("order-terminate", TERMINATE, Create.class, this::terminate);
    }

    @Bean(destroyMethod = "close")
    PushConsumer paidOrders() throws ClientException {
        return messages.listen("order-payment", CONFIRMED, Confirmed.class, this::confirm);
    }

    @Bean(destroyMethod = "close")
    PushConsumer fulfilledOrders() throws ClientException {
        return messages.listen("order-fulfillment", GRANTED, Granted.class, this::fulfill);
    }

    void create(Create c, String trace) {
        timed("create", () -> save(c, trace, false));
    }

    void terminate(Create c, String trace) {
        timed("terminate", () -> {
            if (!"SECKILL".equals(c.orderType())) throw new IllegalArgumentException("No campaign reservation");
            if (pastDeadline(c.createBy())) save(c, trace, true);
        });
    }

    private void timed(String stage, Runnable work) {
        var sample = meters == null ? null : Timer.start(meters);
        String outcome = "error";
        try {
            work.run();
            outcome = "ok";
        } finally {
            if (sample != null) sample.stop(meters.timer("ai.order.stage", "stage", stage, "outcome", outcome));
        }
    }

    private boolean pastDeadline(Instant deadline) {
        return deadline != null && Boolean.TRUE.equals(db.queryForObject(
                "SELECT UTC_TIMESTAMP(3)>=?",Boolean.class,LocalDateTime.ofInstant(deadline,ZoneOffset.UTC)));
    }

    private record Created(String number, LocalDateTime expireAt) {}

    private void save(Create c, String trace, boolean terminating) {
        var s = c.snapshot();
        String snapshot;
        try { snapshot = messages.json().writeValueAsString(s); }
        catch (JsonProcessingException e) { throw new IllegalArgumentException(e); }
        String candidate = newId();
        Long reservation = c.reservationId()==null ? null : id(c.reservationId());
        LocalDateTime createBy = c.createBy()==null ? null : LocalDateTime.ofInstant(c.createBy(),ZoneOffset.UTC);
        db.update("""
                INSERT INTO orders(order_no,purchase_no,user_id,order_type,reservation_id,snapshot,amount_fen,credits,status,expire_at,create_by)
                VALUES (?,?,?,?,?,?,?,?,'PENDING_PAYMENT',UTC_TIMESTAMP(3)+INTERVAL 15 MINUTE,?)
                ON DUPLICATE KEY UPDATE order_no=order_no
                """, id(candidate), id(c.purchaseNo()), id(c.userId()), c.orderType(), reservation, snapshot,
                s.amountFen(), s.credits(),createBy);
        // A business replay must not extend the deadline or replace a previous price.
        var match = db.query("""
                SELECT order_no,expire_at FROM orders
                 WHERE purchase_no=? AND user_id=? AND order_type=? AND reservation_id <=> ?
                   AND create_by <=> ? AND snapshot=CAST(? AS JSON)
                 FOR UPDATE
                """, (r,i) -> new Created(r.getString(1),r.getObject(2, LocalDateTime.class)),
                id(c.purchaseNo()), id(c.userId()), c.orderType(), reservation, createBy,snapshot);
        if (match.size()!=1) throw new IllegalStateException("Conflicting purchase snapshot");
        if (candidate.equals(match.get(0).number())) {
            // The new row is still invisible to Pay. A late create or a termination can close it safely.
            if (terminating || pastDeadline(c.createBy())) {
                db.update("UPDATE orders SET status='CLOSED',expire_at=NULL WHERE order_no=?",id(candidate));
                messages.events().append(ORDER_CLOSED,candidate,trace,
                        new OrderClosed(candidate,c.purchaseNo(),c.reservationId()),null);
            } else {
                var expireAt = match.get(0).expireAt().toInstant(ZoneOffset.UTC);
                messages.events().append(EXPIRE, candidate, trace, new Expire(candidate,expireAt), expireAt);
            }
        }
    }

    private record Locked(String user, long amount, long credits, String status, String fulfillment,
                          String paymentNo, String tradeNo, String reservation, String purchase) {}
    private Locked lock(String no) {
        return db.queryForObject("""
                SELECT user_id,amount_fen,credits,status,fulfillment_status,payment_no,channel_trade_no,reservation_id,purchase_no
                  FROM orders WHERE order_no=? FOR UPDATE
                """, (r, i) -> new Locked(r.getString(1), r.getLong(2), r.getLong(3), r.getString(4), r.getString(5),
                        r.getString(6),r.getString(7),r.getString(8),r.getString(9)),
                id(no));
    }

    private record LatePaymentAfterClose(String orderNo, String purchaseNo, String reservationId,
                                         String paymentNo, String channelTradeNo, long amountFen,
                                         long orderAmountFen, String orderStatus,
                                         String disposition, boolean allowReopen, boolean allowAutoRefund) {}

    void confirm(Confirmed payment, String trace) {
        timed("paid", () -> {
            var row = lock(payment.orderNo());
            if (payment.channelTradeNo() == null || payment.channelTradeNo().isBlank()
                    || payment.channelTradeNo().length()>128) throw new IllegalArgumentException("Invalid trade number");
            id(payment.paymentNo());
            if ("CLOSED".equals(row.status())) {
                OrderExceptions.record(db, messages, payment.orderNo(), "PAYMENT_AFTER_CLOSE",
                        new LatePaymentAfterClose(payment.orderNo(), row.purchase(), row.reservation(),
                                payment.paymentNo(), payment.channelTradeNo(), payment.amountFen(),
                                row.amount(), row.status(), "PENDING_RECEIPT_VERIFICATION", false, false));
                return;
            }
            if (row.amount()!=payment.amountFen()
                    || ("PAID".equals(row.status()) && (!payment.paymentNo().equals(row.paymentNo())
                    || !payment.channelTradeNo().equals(row.tradeNo())))) {
                OrderExceptions.record(db,messages,payment.orderNo(),"PAYMENT_MISMATCH",payment);
                return;
            }
            if ("PAID".equals(row.status())) return;
            int changed = db.update("""
                    UPDATE orders SET status='PAID', paid_at=UTC_TIMESTAMP(3), fulfillment_status='PENDING',
                           payment_no=?,channel_trade_no=?,check_count=0,next_check_at=UTC_TIMESTAMP(3)+INTERVAL 5 MINUTE
                    WHERE order_no=? AND status IN ('PENDING_PAYMENT','CLOSING') AND amount_fen=?
                    """, id(payment.paymentNo()),payment.channelTradeNo(),id(payment.orderNo()), payment.amountFen());
            if (changed != 1) throw new IllegalStateException("Order cannot accept payment");
            messages.events().append(PAID, payment.orderNo(), trace,
                    new Paid(payment.orderNo(),row.user(),row.reservation(),row.credits(),
                            row.reservation()==null ? null : row.purchase()),null);
        });
    }

    void fulfill(Granted grant, String trace) {
        timed("fulfill", () -> {
            var row = lock(grant.orderNo());
            id(grant.ledgerId());
            if (!"PAID".equals(row.status()) || row.credits() != grant.credits()) {
                throw new IllegalStateException("Grant mismatch");
            }
            if ("GRANTED".equals(row.fulfillment())) return;
            int changed = db.update("""
                    UPDATE orders SET fulfillment_status='GRANTED',next_check_at=NULL
                    WHERE order_no=? AND status='PAID' AND fulfillment_status='PENDING'
                    """, id(grant.orderNo()));
            if (changed != 1) throw new IllegalStateException("Cannot mark fulfilled");
            if (meters != null) {
                Long lagMs = db.queryForObject("""
                        SELECT TIMESTAMPDIFF(MICROSECOND,paid_at,UTC_TIMESTAMP(3)) DIV 1000
                          FROM orders WHERE order_no=? AND paid_at IS NOT NULL
                        """, Long.class, id(grant.orderNo()));
                if (lagMs != null && lagMs >= 0) {
                    meters.timer("ai.order.paid.to.fulfilled").record(lagMs, TimeUnit.MILLISECONDS);
                }
            }
        });
    }
}
