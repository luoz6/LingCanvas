package com.lingcanvas.ai.pay;

import com.lingcanvas.ai.outbox.LocalEvents;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import static com.lingcanvas.ai.trade.Trade.*;
import static org.springframework.http.HttpStatus.*;

@RestController
class MockPaymentController {
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final LocalEvents events;
    private final AlipayPaymentService alipay;
    private final MeterRegistry meters;

    MockPaymentController(JdbcTemplate db, TransactionTemplate tx, LocalEvents events) {
        this(db, tx, events, null, (MeterRegistry) null);
    }

    MockPaymentController(JdbcTemplate db, TransactionTemplate tx, LocalEvents events, AlipayPaymentService alipay) {
        this(db, tx, events, alipay, (MeterRegistry) null);
    }

    @Autowired
    MockPaymentController(JdbcTemplate db, TransactionTemplate tx, LocalEvents events, AlipayPaymentService alipay,
                          ObjectProvider<MeterRegistry> meters) {
        this(db, tx, events, alipay, meters == null ? null : meters.getIfAvailable());
    }

    MockPaymentController(JdbcTemplate db, TransactionTemplate tx, LocalEvents events, AlipayPaymentService alipay,
                          MeterRegistry meters) {
        this.db = db;
        this.tx = tx;
        this.events = events;
        this.alipay = alipay;
        this.meters = meters;
    }

    @GetMapping("/internal/payments/{no}")
    Payment lookup(@PathVariable("no") String no) {
        long order = id(no);
        // A snapshot can miss an uncommitted payment. Wait for the writer before deciding it is absent.
        try {
            return tx.execute(status -> db.query("""
                    SELECT payment_no,status,channel FROM payment WHERE order_no=?
                       AND (channel IN ('MOCK','ALIPAY_SANDBOX') OR (channel IS NULL AND status='CLOSED')) FOR SHARE
                    """, statement -> {
                statement.setLong(1, order);
                statement.setQueryTimeout(2); // Shorter than the Order client's 4-second read timeout.
            }, (r, i) -> new Payment(no, r.getString(1), r.getString(2), r.getString(3), null, null))
                    .stream().findFirst().orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "PAYMENT_NOT_FOUND")));
        } catch (DataAccessException failure) {
            throw new ResponseStatusException(SERVICE_UNAVAILABLE, "STATUS_UNAVAILABLE", failure);
        }
    }

    @PostMapping("/internal/payments")
    Payment pay(@RequestBody PaymentRequest request) {
        var sample = meters == null ? null : Timer.start(meters);
        String outcome = "error";
        try {
            if (request.amountFen() <= 0 || request.expireAt() == null) throw new IllegalArgumentException();
            if (alipay != null && AlipaySandboxClient.CHANNEL.equals(alipay.resolveChannel(request.channel()))) {
                Payment result = alipay.initiate(request);
                outcome = "ok";
                return result;
            }
            long order = id(request.orderNo());
            var deadline = LocalDateTime.ofInstant(request.expireAt(), ZoneOffset.UTC);
            // The local simulator has no remote side effect. Claim, simulated receipt and event commit together.
            Payment result = tx.execute(status -> {
                db.update("""
                        INSERT INTO payment(order_no,payment_no,channel,amount_fen,expire_at,status)
                        VALUES (?,?,'MOCK',?,?,'INIT') ON DUPLICATE KEY UPDATE order_no=order_no
                        """, order, id(newId()), request.amountFen(), deadline);
                Payment payment = db.queryForObject("""
                        SELECT payment_no,amount_fen,expire_at,status,channel FROM payment WHERE order_no=? FOR UPDATE
                        """, (r, i) -> {
                    if (r.getLong(2) != request.amountFen() || !deadline.equals(r.getObject(3, LocalDateTime.class))
                            || !"MOCK".equals(r.getString(5))) throw new ResponseStatusException(CONFLICT, "PAYMENT_MISMATCH");
                    return new Payment(request.orderNo(), r.getString(1), r.getString(4), "MOCK", null, null);
                }, order);
                if ("PAID".equals(payment.status())) return payment;
                int claimed = db.update("""
                        UPDATE payment SET status='PAYING', version=version+1
                        WHERE order_no=? AND status='INIT' AND expire_at>UTC_TIMESTAMP(3)
                        """, order);
                if (claimed != 1) throw new ResponseStatusException(CONFLICT, "PAYMENT_NOT_ALLOWED");
                String receipt = "MOCK-" + payment.paymentNo();
                int changed = db.update("""
                        UPDATE payment SET status='PAID',channel_trade_no=?,version=version+1
                        WHERE order_no=? AND status='PAYING'
                        """, receipt, order);
                if (changed != 1) throw new IllegalStateException("Mock payment lost claim");
                events.append(CONFIRMED, request.orderNo(), request.orderNo(),
                        new Confirmed(request.orderNo(), payment.paymentNo(), receipt, request.amountFen()), null);
                return new Payment(request.orderNo(), payment.paymentNo(), "PAID", "MOCK", null, null);
            });
            outcome = "ok";
            return result;
        } finally {
            if (sample != null) sample.stop(meters.timer("ai.pay.stage", "stage", "mock_pay", "outcome", outcome));
        }
    }
}
