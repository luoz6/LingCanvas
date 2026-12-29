package com.lingcanvas.ai.pay;

import com.lingcanvas.ai.trade.TradeMessages;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import org.apache.rocketmq.client.apis.ClientException;
import org.apache.rocketmq.client.apis.consumer.PushConsumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

import static com.lingcanvas.ai.trade.Trade.*;

/** Serializes payment closure across MOCK and ALIPAY_SANDBOX channels. */
@Configuration(proxyBeanMethods = false)
class PaymentClosure {
    private static final Logger LOG = LoggerFactory.getLogger(PaymentClosure.class);
    private final JdbcTemplate db;
    private final TradeMessages messages;
    private final AlipayPaymentService alipay;
    private final MeterRegistry meters;

    PaymentClosure(JdbcTemplate db, TradeMessages messages) {
        this(db, messages, null, (MeterRegistry) null);
    }

    PaymentClosure(JdbcTemplate db, TradeMessages messages, AlipayPaymentService alipay) {
        this(db, messages, alipay, (MeterRegistry) null);
    }

    @Autowired
    PaymentClosure(JdbcTemplate db, TradeMessages messages, AlipayPaymentService alipay,
                   ObjectProvider<MeterRegistry> meters) {
        this(db, messages, alipay, meters == null ? null : meters.getIfAvailable());
    }

    PaymentClosure(JdbcTemplate db, TradeMessages messages, AlipayPaymentService alipay, MeterRegistry meters) {
        this.db = db;
        this.messages = messages;
        this.alipay = alipay;
        this.meters = meters;
    }

    @Bean(destroyMethod = "close")
    PushConsumer closeRequests() throws ClientException {
        return messages.listen("pay-close", CLOSE_REQUEST, CloseRequest.class, this::close);
    }

    private record Locked(String state, String number, String trade, Instant closedAt, String channel) {}

    // The payment PK serializes this with the mock payment transaction, including first insertion.
    void close(CloseRequest request, String trace) {
        var sample = meters == null ? null : Timer.start(meters);
        String outcome = "error";
        try {
            long order = id(request.orderNo());
            var deadline = LocalDateTime.ofInstant(request.expireAt(),ZoneOffset.UTC);
            db.update("""
                    INSERT INTO payment(order_no,amount_fen,expire_at,status,closed_at,version)
                    SELECT ?,?,?,'CLOSED',UTC_TIMESTAMP(3),1 FROM DUAL WHERE ? OR ?<=UTC_TIMESTAMP(3)
                    ON DUPLICATE KEY UPDATE order_no=order_no
                    """, order,request.amountFen(),deadline,request.early(),deadline);
            var row = db.queryForObject("""
                    SELECT status,payment_no,channel_trade_no,closed_at,channel FROM payment
                     WHERE order_no=? AND amount_fen=? AND expire_at=? AND (? OR expire_at<=UTC_TIMESTAMP(3))
                       AND (channel IN ('MOCK','ALIPAY_SANDBOX') OR (channel IS NULL AND payment_no IS NULL AND status='CLOSED'))
                     FOR UPDATE
                    """, (r,n) -> {
                var closed = r.getObject(4,LocalDateTime.class);
                return new Locked(r.getString(1),r.getString(2),r.getString(3),
                        closed == null ? null : closed.toInstant(ZoneOffset.UTC), r.getString(5));
            },order,request.amountFen(),deadline,request.early());
            switch (row.state()) {
                case "PAID" -> {
                    // Republish the original receipt even if its first delivery was lost.
                    id(row.number());
                    messages.events().append(CONFIRMED,request.orderNo(),trace,
                            new Confirmed(request.orderNo(),row.number(),row.trade(),request.amountFen()),null);
                    outcome = "paid";
                }
                case "INIT", "CLOSED" -> {
                    Instant closed = row.closedAt();
                    if ("INIT".equals(row.state())) {
                        if (db.update("""
                                UPDATE payment SET status='CLOSED',closed_at=UTC_TIMESTAMP(3),version=version+1
                                 WHERE order_no=? AND status='INIT' AND channel_trade_no IS NULL
                                """,order)!=1) throw new IllegalStateException("Cannot close payment");
                        closed = db.queryForObject("SELECT closed_at FROM payment WHERE order_no=?",
                                LocalDateTime.class,order).toInstant(ZoneOffset.UTC);
                    }
                    messages.events().append(PAYMENT_CLOSED,request.orderNo(),trace,
                            new PaymentClosed(request.orderNo(),request.amountFen(),request.expireAt(),row.number(),closed,
                                    closed.isBefore(request.expireAt())),null);
                    outcome = "closed";
                }
                case "PAYING", "UNKNOWN", "CLOSING" -> {
                    if (AlipaySandboxClient.CHANNEL.equals(row.channel()) && alipay != null) {
                        db.update("""
                                UPDATE payment SET status='CLOSING',next_check_at=UTC_TIMESTAMP(3),version=version+1
                                 WHERE order_no=?
                                """, order);
                        LOG.info("Scheduled Alipay reconciliation/close for order {}", order);
                    } else {
                        // No authoritative result. A subsequent check can only use a confirmed terminal state.
                        db.update("""
                                UPDATE payment SET status='CLOSING',next_check_at=UTC_TIMESTAMP(3)+INTERVAL 60 SECOND,
                                       version=version+1 WHERE order_no=?
                                """,order);
                        LOG.warn("Payment needs reconciliation for order {}",order);
                    }
                    outcome = "deferred";
                }
                default -> throw new IllegalStateException("Unsupported payment state");
            }
        } finally {
            if (sample != null) sample.stop(meters.timer("ai.pay.stage", "stage", "close", "outcome", outcome));
        }
    }
}
