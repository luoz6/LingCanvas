package com.lingcanvas.ai.order;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lingcanvas.ai.outbox.LocalEvents;
import com.lingcanvas.ai.trade.ReconciliationOrders;
import com.lingcanvas.ai.trade.TradeMessages;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import static com.lingcanvas.ai.trade.Trade.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@EnabledIfEnvironmentVariable(named = "AI_CREATION_TEST_PORT", matches = "[0-9]+")
class PaymentAndCloseF09Test {
    private final DriverManagerDataSource source = new DriverManagerDataSource(
            "jdbc:mysql://127.0.0.1:" + System.getenv("AI_CREATION_TEST_PORT")
                    + "/ai_order_db?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&allowPublicKeyRetrieval=true&useSSL=false",
            "task_test", System.getenv("AI_CREATION_TEST_PASSWORD"));
    private final JdbcTemplate db = new JdbcTemplate(source);
    private final TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(source));
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    private final LocalEvents events = mock(LocalEvents.class);
    private final TradeMessages messages = new TradeMessages(null, events, json);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final OrderEvents orderEvents = new OrderEvents(db, messages, meters);
    private final OrderExpiry expiry = new OrderExpiry(db, messages, tx, meters);
    private final List<Long> createdPurchases = new java.util.ArrayList<>();

    @AfterEach
    void cleanup() {
        for (Long p : createdPurchases) {
            db.update("DELETE e FROM order_exception e JOIN orders o ON e.order_no=o.order_no WHERE o.purchase_no=?", p);
            db.update("DELETE FROM orders WHERE purchase_no=?", p);
        }
        meters.close();
    }

    private record CreatedOrder(String orderNo, String purchaseNo, String userId, String reservationId, Instant expireAt) {}

    private CreatedOrder createSeckillOrder() {
        String purchaseNo = newId();
        String userId = newId();
        String reservationId = newId();
        createdPurchases.add(id(purchaseNo));
        Instant createBy = db.queryForObject("SELECT UTC_TIMESTAMP(3)+INTERVAL 5 MINUTE", LocalDateTime.class)
                .toInstant(ZoneOffset.UTC);
        var create = new Create(purchaseNo, userId, "SECKILL",
                new Snapshot("123", 1, 45, 20, "987"), reservationId, createBy);
        tx.executeWithoutResult(s -> orderEvents.create(create, "trace-" + purchaseNo));
        var row = db.queryForMap("SELECT order_no, expire_at FROM orders WHERE purchase_no=?", id(purchaseNo));
        return new CreatedOrder(
                row.get("order_no").toString(), purchaseNo, userId, reservationId,
                ((LocalDateTime) row.get("expire_at")).toInstant(ZoneOffset.UTC));
    }

    @Test
    void f09_cancelVersusPaymentRaceWinnerStaysPaidAndDuplicateConfirmOrGrantIsIdempotent() {
        var order = createSeckillOrder();
        // User initiates early cancel -> order enters CLOSING and requests payment closure.
        expiry.cancel(order.orderNo(), id(order.userId()));
        assertEquals("CLOSING", db.queryForObject("SELECT status FROM orders WHERE order_no=?", String.class, id(order.orderNo())));

        // Payment had already succeeded concurrently -> duplicate Confirmed notifications arrive.
        String paymentNo = newId();
        String tradeNo = "MOCK-" + paymentNo;
        var confirmed = new Confirmed(order.orderNo(), paymentNo, tradeNo, 45);
        tx.executeWithoutResult(s -> orderEvents.confirm(confirmed, "trace-pay-1"));
        tx.executeWithoutResult(s -> orderEvents.confirm(confirmed, "trace-pay-2"));

        assertEquals("PAID", db.queryForObject("SELECT status FROM orders WHERE order_no=?", String.class, id(order.orderNo())));
        verify(events, times(1)).append(eq(PAID), eq(order.orderNo()), anyString(),
                eq(new Paid(order.orderNo(), order.userId(), order.reservationId(), 20, order.purchaseNo())), isNull());

        // Late PaymentClosed arrives after order is PAID -> recorded as CLOSURE_MISMATCH, never closes or releases!
        tx.executeWithoutResult(s -> expiry.closed(
                new PaymentClosed(order.orderNo(), 45, order.expireAt(), null, order.expireAt().minusSeconds(1), true), "trace-close"));
        assertEquals("PAID", db.queryForObject("SELECT status FROM orders WHERE order_no=?", String.class, id(order.orderNo())));
        verify(events, never()).append(eq(ORDER_CLOSED), eq(order.orderNo()), any(), any(), any());
        assertEquals(1, db.queryForObject(
                "SELECT COUNT(*) FROM order_exception WHERE order_no=? AND reason='CLOSURE_MISMATCH'",
                Integer.class, id(order.orderNo())));

        // Duplicate Granted receipts -> fulfilled cleanly once.
        String ledgerId = newId();
        tx.executeWithoutResult(s -> orderEvents.fulfill(new Granted(order.orderNo(), ledgerId, 20), "trace-grant-1"));
        tx.executeWithoutResult(s -> orderEvents.fulfill(new Granted(order.orderNo(), ledgerId, 20), "trace-grant-2"));
        assertEquals("GRANTED", db.queryForObject("SELECT fulfillment_status FROM orders WHERE order_no=?", String.class, id(order.orderNo())));
    }

    @Test
    void f09_latePaymentAfterCloseRecordsStructuredEvidenceAndDispositionWithoutReopeningOrder() throws Exception {
        var order = createSeckillOrder();
        // Cancel -> PaymentClosed -> order transitions to CLOSED and emits ORDER_CLOSED.
        expiry.cancel(order.orderNo(), id(order.userId()));
        tx.executeWithoutResult(s -> expiry.closed(
                new PaymentClosed(order.orderNo(), 45, order.expireAt(), null, order.expireAt().minusSeconds(1), true), "trace-close"));
        assertEquals("CLOSED", db.queryForObject("SELECT status FROM orders WHERE order_no=?", String.class, id(order.orderNo())));
        verify(events, times(1)).append(eq(ORDER_CLOSED), eq(order.orderNo()), anyString(),
                eq(new OrderClosed(order.orderNo(), order.purchaseNo(), order.reservationId())), isNull());

        // Late payment arrives AFTER order is CLOSED (delivered twice to test idempotent exception recording).
        String latePayNo = newId();
        String lateTradeNo = "MOCK-LATE-" + latePayNo;
        var lateConfirmed = new Confirmed(order.orderNo(), latePayNo, lateTradeNo, 45);
        tx.executeWithoutResult(s -> orderEvents.confirm(lateConfirmed, "trace-late-1"));
        tx.executeWithoutResult(s -> orderEvents.confirm(lateConfirmed, "trace-late-2"));

        // Must NEVER reopen CLOSED order and NEVER emit PAID!
        assertEquals("CLOSED", db.queryForObject("SELECT status FROM orders WHERE order_no=?", String.class, id(order.orderNo())));
        assertEquals("NONE", db.queryForObject("SELECT fulfillment_status FROM orders WHERE order_no=?", String.class, id(order.orderNo())));
        verify(events, never()).append(eq(PAID), eq(order.orderNo()), any(), any(), any());

        // Exactly 1 deduplicated order_exception with full structured evidence & disposition status.
        var rows = db.queryForList(
                "SELECT status, evidence FROM order_exception WHERE order_no=? AND reason='PAYMENT_AFTER_CLOSE'",
                id(order.orderNo()));
        assertEquals(1, rows.size());
        assertEquals("OPEN", rows.get(0).get("status"));
        var ev = json.readTree(rows.get(0).get("evidence").toString());
        assertEquals(order.orderNo(), ev.path("orderNo").asText());
        assertEquals(order.purchaseNo(), ev.path("purchaseNo").asText());
        assertEquals(order.reservationId(), ev.path("reservationId").asText());
        assertEquals(latePayNo, ev.path("paymentNo").asText());
        assertEquals(lateTradeNo, ev.path("channelTradeNo").asText());
        assertEquals(45L, ev.path("amountFen").asLong());
        assertEquals(45L, ev.path("orderAmountFen").asLong());
        assertEquals("CLOSED", ev.path("orderStatus").asText());
        assertEquals("PENDING_RECEIPT_VERIFICATION", ev.path("disposition").asText());
        assertFalse(ev.path("allowReopen").asBoolean(true));
        assertFalse(ev.path("allowAutoRefund").asBoolean(true));

        // Read-only ReconciliationOrders projection surfaces latePayment evidence and reservation/purchase identity.
        var facts = new ReconciliationOrders(db, true).lookup(new ReconciliationOrders.Lookup(List.of(order.orderNo())));
        assertEquals(1, facts.size());
        var fact = facts.get(0);
        assertEquals(order.reservationId(), fact.reservationId());
        assertEquals(order.purchaseNo(), fact.purchaseNo());
        assertNotNull(fact.latePayment());
        assertEquals(latePayNo, fact.latePayment().paymentNo());
        assertEquals(lateTradeNo, fact.latePayment().channelTradeNo());
        assertEquals(45L, fact.latePayment().amountFen());
        assertEquals("OPEN", fact.latePayment().exceptionStatus());
        assertEquals("PENDING_RECEIPT_VERIFICATION", fact.latePayment().disposition());
    }
}
