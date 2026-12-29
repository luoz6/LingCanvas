package com.lingcanvas.ai.pay;

import com.lingcanvas.ai.outbox.LocalEvents;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import static com.lingcanvas.ai.trade.Trade.*;
import static org.springframework.http.HttpStatus.*;

@Service
class AlipayPaymentService {
    private static final Logger LOG = LoggerFactory.getLogger(AlipayPaymentService.class);
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final LocalEvents events;
    private final AlipaySandboxClient client;
    private final boolean mockEnabled;
    private final String configuredDefault;
    private final MeterRegistry meters;

    AlipayPaymentService(
            JdbcTemplate db,
            TransactionTemplate tx,
            LocalEvents events,
            AlipaySandboxClient client,
            @Value("${AI_MOCK_PAYMENT:true}") boolean mockEnabled,
            @Value("${AI_PAYMENT_CHANNEL:MOCK}") String configuredDefault) {
        this(db, tx, events, client, mockEnabled, configuredDefault, (MeterRegistry) null);
    }

    @Autowired
    AlipayPaymentService(
            JdbcTemplate db,
            TransactionTemplate tx,
            LocalEvents events,
            AlipaySandboxClient client,
            @Value("${AI_MOCK_PAYMENT:true}") boolean mockEnabled,
            @Value("${AI_PAYMENT_CHANNEL:MOCK}") String configuredDefault,
            ObjectProvider<MeterRegistry> meters) {
        this(db, tx, events, client, mockEnabled, configuredDefault, meters == null ? null : meters.getIfAvailable());
    }

    AlipayPaymentService(
            JdbcTemplate db,
            TransactionTemplate tx,
            LocalEvents events,
            AlipaySandboxClient client,
            boolean mockEnabled,
            String configuredDefault,
            MeterRegistry meters) {
        this.db = db;
        this.tx = tx;
        this.events = events;
        this.client = client;
        this.mockEnabled = mockEnabled;
        this.configuredDefault = configuredDefault.trim().toUpperCase();
        this.meters = meters;
    }

    PaymentChannels channels() {
        boolean alipayReady = client.isConfigured();
        String effectiveDefault = (AlipaySandboxClient.CHANNEL.equals(configuredDefault) && alipayReady)
                ? AlipaySandboxClient.CHANNEL
                : (mockEnabled ? "MOCK" : (alipayReady ? AlipaySandboxClient.CHANNEL : "MOCK"));
        return new PaymentChannels(mockEnabled, alipayReady, effectiveDefault);
    }

    String resolveChannel(String requested) {
        if (requested != null && !requested.isBlank()) {
            String upper = requested.trim().toUpperCase();
            if ("MOCK".equals(upper)) {
                if (!mockEnabled) throw new ResponseStatusException(CONFLICT, "PAYMENT_CHANNEL_DISABLED");
                return "MOCK";
            }
            if (AlipaySandboxClient.CHANNEL.equals(upper)) {
                if (!client.isConfigured()) throw new ResponseStatusException(SERVICE_UNAVAILABLE, "ALIPAY_NOT_CONFIGURED");
                return AlipaySandboxClient.CHANNEL;
            }
            throw new ResponseStatusException(BAD_REQUEST, "UNSUPPORTED_PAYMENT_CHANNEL");
        }
        return channels().defaultChannel();
    }

    Payment initiate(PaymentRequest request) {
        if (!client.isConfigured()) {
            throw new ResponseStatusException(SERVICE_UNAVAILABLE, "ALIPAY_NOT_CONFIGURED");
        }
        if (request.amountFen() <= 0 || request.expireAt() == null) throw new IllegalArgumentException();
        long order = id(request.orderNo());
        var deadline = LocalDateTime.ofInstant(request.expireAt(), ZoneOffset.UTC);

        record Claimed(String paymentNo, String status, long amountFen, Instant expireAt) {}
        Claimed claimed = tx.execute(status -> {
            db.update("""
                    INSERT INTO payment(order_no,payment_no,channel,amount_fen,expire_at,status)
                    VALUES (?,?,'ALIPAY_SANDBOX',?,?,'INIT') ON DUPLICATE KEY UPDATE order_no=order_no
                    """, order, id(newId()), request.amountFen(), deadline);
            var row = db.queryForObject("""
                    SELECT payment_no,amount_fen,expire_at,status,channel FROM payment WHERE order_no=? FOR UPDATE
                    """, (r, i) -> {
                if (r.getLong(2) != request.amountFen() || !deadline.equals(r.getObject(3, LocalDateTime.class))) {
                    throw new ResponseStatusException(CONFLICT, "PAYMENT_MISMATCH");
                }
                if (!AlipaySandboxClient.CHANNEL.equals(r.getString(5))) {
                    throw new ResponseStatusException(CONFLICT, "PAYMENT_CHANNEL_MISMATCH");
                }
                return new Claimed(r.getString(1), r.getString(4), r.getLong(2),
                        r.getObject(3, LocalDateTime.class).toInstant(ZoneOffset.UTC));
            }, order);
            if ("PAID".equals(row.status())) return row;
            if ("PAYING".equals(row.status())) {
                if (!Instant.now().isBefore(row.expireAt())) {
                    throw new ResponseStatusException(CONFLICT, "PAYMENT_NOT_ALLOWED");
                }
                return row;
            }
            int updated = db.update("""
                    UPDATE payment SET status='PAYING',next_check_at=UTC_TIMESTAMP(3)+INTERVAL 10 SECOND,version=version+1
                     WHERE order_no=? AND status='INIT' AND expire_at>UTC_TIMESTAMP(3)
                    """, order);
            if (updated != 1) throw new ResponseStatusException(CONFLICT, "PAYMENT_NOT_ALLOWED");
            return new Claimed(row.paymentNo(), "PAYING", row.amountFen(), row.expireAt());
        });

        if ("PAID".equals(claimed.status())) {
            return new Payment(request.orderNo(), claimed.paymentNo(), "PAID", AlipaySandboxClient.CHANNEL, null, null);
        }
        String subject = "灵绘 LingCanvas 算力充值 (" + request.orderNo() + ")";
        String formHtml = client.buildPagePayForm(claimed.paymentNo(), claimed.amountFen(), claimed.expireAt(), subject);
        return new Payment(request.orderNo(), claimed.paymentNo(), "PAYING",
                AlipaySandboxClient.CHANNEL, "REDIRECT_FORM", formHtml);
    }

    Payment syncOrder(String orderNoStr) {
        long order = id(orderNoStr);
        record Row(String paymentNo, String channel, String status, long amountFen, LocalDateTime expireAt) {}
        var rows = db.query("""
                SELECT payment_no,channel,status,amount_fen,expire_at FROM payment WHERE order_no=?
                """, (r, i) -> new Row(r.getString(1), r.getString(2), r.getString(3), r.getLong(4),
                r.getObject(5, LocalDateTime.class)), order);
        if (rows.isEmpty()) throw new ResponseStatusException(NOT_FOUND, "PAYMENT_NOT_FOUND");
        var row = rows.get(0);
        if (!AlipaySandboxClient.CHANNEL.equals(row.channel()) || "PAID".equals(row.status()) || "CLOSED".equals(row.status())) {
            return new Payment(orderNoStr, row.paymentNo(), row.status(), row.channel(), null, null);
        }
        if (!client.isConfigured()) {
            return new Payment(orderNoStr, row.paymentNo(), row.status(), row.channel(), null, null);
        }
        try {
            var q = client.queryTrade(row.paymentNo());
            if (q.isPaid()) {
                if (q.tradeNo() == null || q.tradeNo().isBlank() || !amountMatches(row.amountFen(), q.totalAmount())) {
                    recordException(order, q.tradeNo() == null ? "MISSING" : q.tradeNo(), "QUERY_AMOUNT_MISMATCH");
                    throw new ResponseStatusException(CONFLICT, "PAYMENT_MISMATCH");
                }
                markPaid(order, row.paymentNo(), q.tradeNo(), row.amountFen());
                return new Payment(orderNoStr, row.paymentNo(), "PAID", AlipaySandboxClient.CHANNEL, null, null);
            }
            if (q.isClosed()) {
                markClosed(order, row.amountFen(), row.expireAt().toInstant(ZoneOffset.UTC), row.paymentNo(), false);
                return new Payment(orderNoStr, row.paymentNo(), "CLOSED", AlipaySandboxClient.CHANNEL, null, null);
            }
            return new Payment(orderNoStr, row.paymentNo(), row.status(), AlipaySandboxClient.CHANNEL, null, null);
        } catch (ResponseStatusException e) {
            throw e;
        } catch (Exception failure) {
            LOG.warn("Alipay trade query failed for order={} ({})", orderNoStr, failure.getClass().getSimpleName());
            throw new ResponseStatusException(SERVICE_UNAVAILABLE, "STATUS_UNAVAILABLE", failure);
        }
    }

    boolean handleAsyncNotify(Map<String, String> params) {
        var sample = meters == null ? null : Timer.start(meters);
        String outcome = "rejected";
        try {
            if (!client.verifyNotify(params)) {
                LOG.warn("Rejected Alipay async notify with invalid RSA2 signature");
                return false;
            }
            if (!client.appId().equals(params.get("app_id"))) {
                LOG.warn("Rejected Alipay async notify with mismatched app_id");
                return false;
            }
            String tradeStatus = params.get("trade_status");
            if (!"TRADE_SUCCESS".equals(tradeStatus) && !"TRADE_FINISHED".equals(tradeStatus)) {
                outcome = "ignored";
                return true;
            }
            String outTradeNo = params.get("out_trade_no");
            String tradeNo = params.get("trade_no");
            String totalAmount = params.get("total_amount");
            if (outTradeNo == null || tradeNo == null || totalAmount == null) return false;

            record Target(long orderNo, long amountFen) {}
            var targets = db.query("SELECT order_no,amount_fen FROM payment WHERE payment_no=? AND channel='ALIPAY_SANDBOX'",
                    (r, i) -> new Target(r.getLong(1), r.getLong(2)), id(outTradeNo));
            if (targets.isEmpty()) {
                LOG.warn("Alipay notify referenced unknown out_trade_no={}", outTradeNo);
                return false;
            }
            var target = targets.get(0);
            if (!amountMatches(target.amountFen(), totalAmount)) {
                recordException(target.orderNo(), tradeNo, "NOTIFY_AMOUNT_MISMATCH");
                return false;
            }
            markPaid(target.orderNo(), outTradeNo, tradeNo, target.amountFen());
            outcome = "ok";
            return true;
        } finally {
            if (sample != null) sample.stop(meters.timer("ai.pay.stage", "stage", "alipay_notify", "outcome", outcome));
        }
    }

    /** Called by PaymentClosure when an order with channel=ALIPAY_SANDBOX receives a close request. */
    void closeOrReconcileAlipay(long order, String paymentNo, long amountFen, Instant expireAt, boolean early, String trace) {
        if (!client.isConfigured()) {
            db.update("""
                    UPDATE payment SET status='CLOSING',next_check_at=UTC_TIMESTAMP(3)+INTERVAL 60 SECOND,version=version+1
                     WHERE order_no=? AND status IN ('PAYING','UNKNOWN','CLOSING')
                    """, order);
            return;
        }
        try {
            var q = client.queryTrade(paymentNo);
            if (q.isPaid() && q.tradeNo() != null && amountMatches(amountFen, q.totalAmount())) {
                markPaid(order, paymentNo, q.tradeNo(), amountFen);
                return;
            }
            if (q.isWaitBuyerPay()) {
                if (client.closeTrade(paymentNo)) {
                    markClosed(order, amountFen, expireAt, paymentNo, early);
                    return;
                }
            } else if (q.isClosed() || (q.isNotExist() && (early || !Instant.now().isBefore(expireAt)))) {
                markClosed(order, amountFen, expireAt, paymentNo, early);
                return;
            }
        } catch (Exception failure) {
            LOG.warn("Alipay close/query deferred for order={} ({})", order, failure.getClass().getSimpleName());
        }
        db.update("""
                UPDATE payment SET status='CLOSING',next_check_at=UTC_TIMESTAMP(3)+INTERVAL 30 SECOND,version=version+1
                 WHERE order_no=? AND status IN ('PAYING','UNKNOWN','CLOSING')
                """, order);
    }

    @Scheduled(fixedDelayString = "${ai.pay.alipay-poll-ms:10000}")
    void pollPendingAlipayOrders() {
        if (!client.isConfigured()) return;
        record Pending(long orderNo, String paymentNo, String status, long amountFen, LocalDateTime expireAt) {}
        var due = db.query("""
                SELECT order_no,payment_no,status,amount_fen,expire_at FROM payment
                 WHERE channel='ALIPAY_SANDBOX' AND status IN ('PAYING','UNKNOWN','CLOSING')
                   AND (next_check_at IS NULL OR next_check_at<=UTC_TIMESTAMP(3))
                 ORDER BY COALESCE(next_check_at,created_at),order_no LIMIT 16
                """, (r, i) -> new Pending(r.getLong(1), r.getString(2), r.getString(3), r.getLong(4),
                r.getObject(5, LocalDateTime.class)));
        for (var p : due) {
            try {
                if ("CLOSING".equals(p.status())) {
                    closeOrReconcileAlipay(p.orderNo(), p.paymentNo(), p.amountFen(),
                            p.expireAt().toInstant(ZoneOffset.UTC), false, Long.toString(p.orderNo()));
                } else {
                    syncOrder(Long.toString(p.orderNo()));
                    db.update("""
                            UPDATE payment SET next_check_at=UTC_TIMESTAMP(3)+INTERVAL 15 SECOND
                             WHERE order_no=? AND status IN ('PAYING','UNKNOWN')
                            """, p.orderNo());
                }
            } catch (RuntimeException deferred) {
                LOG.debug("Alipay poll deferred for order={}", p.orderNo());
            }
        }
    }

    private void markPaid(long order, String paymentNo, String channelTradeNo, long amountFen) {
        tx.executeWithoutResult(status -> {
            record Current(String state, String tradeNo) {}
            var cur = db.queryForObject("SELECT status,channel_trade_no FROM payment WHERE order_no=? FOR UPDATE",
                    (r, i) -> new Current(r.getString(1), r.getString(2)), order);
            if ("PAID".equals(cur.state())) {
                if (!channelTradeNo.equals(cur.tradeNo())) {
                    recordException(order, channelTradeNo, "DUPLICATE_DIFFERENT_TRADE");
                }
                return;
            }
            if ("CLOSED".equals(cur.state())) {
                recordException(order, channelTradeNo, "LATE_PAID_AFTER_CLOSE");
                return;
            }
            int changed = db.update("""
                    UPDATE payment SET status='PAID',channel_trade_no=?,next_check_at=NULL,version=version+1
                     WHERE order_no=? AND status IN ('INIT','PAYING','UNKNOWN','CLOSING')
                    """, channelTradeNo, order);
            if (changed != 1) throw new IllegalStateException("Cannot mark Alipay payment PAID");
            String orderStr = Long.toString(order);
            events.append(CONFIRMED, orderStr, orderStr,
                    new Confirmed(orderStr, paymentNo, channelTradeNo, amountFen), null);
        });
    }

    private void markClosed(long order, long amountFen, Instant expireAt, String paymentNo, boolean early) {
        tx.executeWithoutResult(status -> {
            String current = db.queryForObject("SELECT status FROM payment WHERE order_no=? FOR UPDATE", String.class, order);
            if ("PAID".equals(current) || "CLOSED".equals(current)) return;
            int changed = db.update("""
                    UPDATE payment SET status='CLOSED',closed_at=UTC_TIMESTAMP(3),next_check_at=NULL,version=version+1
                     WHERE order_no=? AND status IN ('INIT','PAYING','UNKNOWN','CLOSING') AND channel_trade_no IS NULL
                    """, order);
            if (changed != 1) return;
            Instant closedAt = db.queryForObject("SELECT closed_at FROM payment WHERE order_no=?",
                    LocalDateTime.class, order).toInstant(ZoneOffset.UTC);
            String orderStr = Long.toString(order);
            events.append(PAYMENT_CLOSED, orderStr, orderStr,
                    new PaymentClosed(orderStr, amountFen, expireAt, paymentNo, closedAt,
                            early || closedAt.isBefore(expireAt)), null);
        });
    }

    private void recordException(long order, String tradeNo, String reason) {
        db.update("""
                INSERT INTO payment_exception(exception_id,order_no,channel,channel_trade_no,reason)
                VALUES (?,?,'ALIPAY_SANDBOX',?,?) ON DUPLICATE KEY UPDATE reason=reason
                """, id(newId()), order, tradeNo, reason);
    }

    private static boolean amountMatches(long expectedFen, String alipayAmount) {
        if (alipayAmount == null || alipayAmount.isBlank()) return false;
        try {
            return new BigDecimal(alipayAmount.trim()).compareTo(BigDecimal.valueOf(expectedFen, 2)) == 0;
        } catch (NumberFormatException invalid) {
            return false;
        }
    }
}
