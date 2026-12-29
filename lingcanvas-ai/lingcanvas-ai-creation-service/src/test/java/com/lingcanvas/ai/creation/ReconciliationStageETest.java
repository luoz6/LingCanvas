package com.lingcanvas.ai.creation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lingcanvas.ai.creation.ops.OpsRoles;
import com.lingcanvas.ai.outbox.LocalEvents;
import com.lingcanvas.ai.trade.OutboxInspection;
import com.lingcanvas.ai.trade.ReconciliationOrders;
import com.lingcanvas.ai.trade.ReconciliationReservations;
import com.lingcanvas.ai.trade.TradeMessages;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import static com.lingcanvas.ai.creation.ReconciliationCases.Kind.*;
import static com.lingcanvas.ai.creation.ReconciliationCases.Status.*;
import static com.lingcanvas.ai.creation.ReconciliationSources.Service.*;
import static com.lingcanvas.ai.trade.Trade.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@EnabledIfEnvironmentVariable(named = "AI_CREATION_TEST_PORT", matches = "[0-9]+")
class ReconciliationStageETest {
    private static final long ACTOR = 930088L;
    private final JdbcTemplate creationDb = new JdbcTemplate(source("ai_creation_db"));
    private final JdbcTemplate orderDb = new JdbcTemplate(source("ai_order_db"));
    private final JdbcTemplate payDb = new JdbcTemplate(source("ai_pay_db"));
    private final JdbcTemplate campaignDb = new JdbcTemplate(source("ai_campaign_db"));
    private final TransactionTemplate creationTx = new TransactionTemplate(new DataSourceTransactionManager(creationDb.getDataSource()));
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final OpsRoles roles = new OpsRoles(creationDb);
    private final OpsWrites writes = new OpsWrites(creationDb, creationTx, json, roles, true);
    private final ReconciliationCases cases = new ReconciliationCases(creationDb, json, creationTx, new CreationHistory(creationDb, "isolated"), writes, true);
    private final ReconciliationFacts facts = new ReconciliationFacts(creationDb, 300, 86400);
    private final ReconciliationSources sources = mock(ReconciliationSources.class);

    private final List<Long> orderIds = new ArrayList<>();
    private final List<Long> userIds = new ArrayList<>();
    private final List<Long> campaignIds = new ArrayList<>();
    private final List<Long> packageIds = new ArrayList<>();

    private static DriverManagerDataSource source(String schema) {
        return new DriverManagerDataSource("jdbc:mysql://127.0.0.1:" + System.getenv("AI_CREATION_TEST_PORT") + "/" + schema
                + "?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&allowPublicKeyRetrieval=true&useSSL=false",
                "task_test", System.getenv("AI_CREATION_TEST_PASSWORD"));
    }

    @BeforeEach
    void setUp() {
        var orderReader = new ReconciliationOrders(orderDb, true);
        var payReader = new ReconciliationOrders(payDb, false);
        when(sources.changes(eq(ORDER), any(), anyString(), any())).thenAnswer(c ->
                orderReader.changes(c.getArgument(1), Long.parseLong(c.getArgument(2)), c.getArgument(3)));
        when(sources.changes(eq(PAY), any(), anyString(), any())).thenAnswer(c ->
                payReader.changes(c.getArgument(1), Long.parseLong(c.getArgument(2)), c.getArgument(3)));
        when(sources.orders(eq(ORDER), anyList())).thenAnswer(c ->
                orderReader.lookup(new ReconciliationOrders.Lookup(c.getArgument(1))));
        when(sources.orders(eq(PAY), anyList())).thenAnswer(c ->
                payReader.lookup(new ReconciliationOrders.Lookup(c.getArgument(1))));
        when(sources.reservations(anyList())).thenAnswer(c ->
                ReconciliationReservations.lookup(campaignDb, new ReconciliationReservations.Lookup(c.getArgument(0))));
        when(sources.outbox(any(), any(), any())).thenAnswer(c ->
                new OutboxInspection.Page(List.of(), null, c.getArgument(1)));
    }

    @AfterEach
    void cleanup() {
        for (Long o : orderIds) {
            orderDb.update("DELETE FROM order_exception WHERE order_no=?", o);
            orderDb.update("DELETE FROM orders WHERE order_no=?", o);
            payDb.update("DELETE FROM payment WHERE order_no=?", o);
            creationDb.update("DELETE FROM credit_ledger WHERE biz_type='ORDER' AND biz_id=?", o);
        }
        for (Long u : userIds) {
            creationDb.update("DELETE FROM user_message WHERE user_id=?", u);
            creationDb.update("DELETE FROM credit_account WHERE user_id=?", u);
        }
        for (Long cid : campaignIds) {
            campaignDb.update("DELETE FROM campaign_stock_flow WHERE campaign_id=?", cid);
            campaignDb.update("DELETE FROM campaign_reservation WHERE campaign_id=?", cid);
            campaignDb.update("DELETE FROM campaign_user_quota WHERE campaign_id=?", cid);
            campaignDb.update("DELETE FROM campaign WHERE campaign_id=?", cid);
        }
        for (Long pid : packageIds) {
            campaignDb.update("DELETE FROM purchase_request WHERE package_id=?", pid);
            campaignDb.update("DELETE FROM credit_package WHERE package_id=?", pid);
        }
        creationDb.update("DELETE FROM reconcile_history");
        creationDb.update("DELETE FROM reconcile_case");
        creationDb.update("DELETE FROM reconcile_checkpoint");
        creationDb.update("DELETE FROM ops_audit WHERE actor_id=?", ACTOR);
        creationDb.update("DELETE FROM ops_command WHERE actor_id=?", ACTOR);
        creationDb.update("DELETE FROM ops_role WHERE user_id=?", ACTOR);
        meters.close();
    }

    private LocalDateTime now() {
        return creationDb.queryForObject("SELECT UTC_TIMESTAMP(3)", LocalDateTime.class);
    }

    private long seedCampaign() {
        long pkg = id(newId());
        long camp = id(newId());
        packageIds.add(pkg);
        campaignIds.add(camp);
        campaignDb.update("INSERT INTO credit_package(package_id,price_fen,credits,status) VALUES (?,100,20,'ACTIVE')", pkg);
        campaignDb.update("""
                INSERT INTO campaign(initial_mode,campaign_id,package_id,package_version,start_at,end_at,status,price_fen,total,available)
                VALUES ('MYSQL',?,?,1,UTC_TIMESTAMP(3)-INTERVAL 1 HOUR,UTC_TIMESTAMP(3)+INTERVAL 1 HOUR,'ACTIVE',45,10,10)
                """, camp, pkg);
        return camp;
    }

    private void seedReservation(long campaignId, long resId, long purchaseNo, long userId, String status,
                                 Long orderNo, boolean sellFlow, boolean releaseFlow) {
        campaignDb.update("""
                INSERT INTO campaign_reservation(reservation_id,purchase_no,campaign_id,user_id,status,order_no,released_at,create_by,next_check_at)
                VALUES (?,?,?,?,?,?,IF(?='RELEASED',UTC_TIMESTAMP(3),NULL),UTC_TIMESTAMP(3)+INTERVAL 1 HOUR,NULL)
                """, resId, purchaseNo, campaignId, userId, status, orderNo, status);
        campaignDb.update("""
                INSERT INTO campaign_stock_flow(flow_id,campaign_id,reservation_id,operation,delta)
                VALUES (?,?,?,'RESERVE',-1)
                """, id(newId()), campaignId, resId);
        if (sellFlow) {
            campaignDb.update("""
                    INSERT INTO campaign_stock_flow(flow_id,campaign_id,reservation_id,operation,delta)
                    VALUES (?,?,?,'SELL',0)
                    """, id(newId()), campaignId, resId);
        }
        if (releaseFlow) {
            campaignDb.update("""
                    INSERT INTO campaign_stock_flow(flow_id,campaign_id,reservation_id,operation,delta)
                    VALUES (?,?,?,'RELEASE',1)
                    """, id(newId()), campaignId, resId);
        }
    }

    @Test
    void e01_f09_duplicateGrantIsIdempotentAndReadOnlyReconciliationDistinguishesInFlightTimeoutAndPaymentAfterClose() {
        long camp = seedCampaign();
        var t = now();

        // 0. Verify default-off scanner does NOT run when disabled on wake().
        var disabledScanner = new ReconciliationScanner(creationDb, creationTx, sources, facts, cases, false, meters);
        assertFalse(disabledScanner.isEnabled());
        disabledScanner.wake();
        assertEquals(0, creationDb.queryForObject("SELECT COUNT(*) FROM reconcile_checkpoint", Integer.class));

        // 1. Healthy seckill order with duplicate Paid grant deliveries -> granted ONCE, 0 reconciliation findings!
        long oOk = id(newId()), pOk = id(newId()), rOk = id(newId()), uOk = id(newId()), payNoOk = id(newId());
        orderIds.add(oOk); userIds.add(uOk);
        LocalEvents outboxMock = mock(LocalEvents.class);
        var creditAccount = new CreditAccount(creationDb, new TradeMessages(null, outboxMock, json),
                new GrantReceipts(creationDb, outboxMock), creationTx, meters);
        var paidEvent = new Paid(Long.toString(oOk), Long.toString(uOk), Long.toString(rOk), 20L, Long.toString(pOk));
        creationTx.executeWithoutResult(s -> creditAccount.grant(paidEvent, "trace-g1"));
        creationTx.executeWithoutResult(s -> creditAccount.grant(paidEvent, "trace-g2")); // duplicate notification!
        var bal = creditAccount.balance(uOk);
        assertEquals(20L, bal.available());
        assertEquals(20L, bal.granted());
        assertEquals(1, creationDb.queryForObject(
                "SELECT COUNT(*) FROM credit_ledger WHERE biz_type='ORDER' AND biz_id=? AND action='GRANT'",
                Integer.class, oOk));

        orderDb.update("""
                INSERT INTO orders(order_no,purchase_no,user_id,order_type,reservation_id,snapshot,amount_fen,credits,
                                   status,fulfillment_status,expire_at,paid_at,payment_no,channel_trade_no,updated_at)
                VALUES (?,?,?,'SECKILL',?,JSON_OBJECT(),45,20,'PAID','GRANTED',?,?,?,?,?)
                """, oOk, pOk, uOk, rOk, t.plusMinutes(15), t.minusMinutes(10), payNoOk, "MOCK-" + payNoOk, t.minusMinutes(10));
        payDb.update("""
                INSERT INTO payment(order_no,payment_no,channel,channel_trade_no,amount_fen,expire_at,status,updated_at)
                VALUES (?,?,'MOCK',?,45,?,'PAID',?)
                """, oOk, payNoOk, "MOCK-" + payNoOk, t.plusMinutes(15), t.minusMinutes(10));
        seedReservation(camp, rOk, pOk, uOk, "SOLD", oOk, true, false);

        // 2. In-flight propagation (PAID 1 min ago, granted, reservation still RESERVED) -> hidden pending case!
        long oInFlight = id(newId()), pInFlight = id(newId()), rInFlight = id(newId()), uInFlight = id(newId()), payNoInFlight = id(newId());
        orderIds.add(oInFlight); userIds.add(uInFlight);
        creationTx.executeWithoutResult(s -> creditAccount.grant(
                new Paid(Long.toString(oInFlight), Long.toString(uInFlight), Long.toString(rInFlight), 20L, Long.toString(pInFlight)), "trace-if"));
        orderDb.update("""
                INSERT INTO orders(order_no,purchase_no,user_id,order_type,reservation_id,snapshot,amount_fen,credits,
                                   status,fulfillment_status,expire_at,paid_at,payment_no,channel_trade_no,updated_at)
                VALUES (?,?,?,'SECKILL',?,JSON_OBJECT(),45,20,'PAID','GRANTED',?,?,?,?,?)
                """, oInFlight, pInFlight, uInFlight, rInFlight, t.plusMinutes(15), t.minusMinutes(1), payNoInFlight, "MOCK-" + payNoInFlight, t.minusMinutes(1));
        payDb.update("""
                INSERT INTO payment(order_no,payment_no,channel,channel_trade_no,amount_fen,expire_at,status,updated_at)
                VALUES (?,?,'MOCK',?,45,?,'PAID',?)
                """, oInFlight, payNoInFlight, "MOCK-" + payNoInFlight, t.plusMinutes(15), t.minusMinutes(1));
        seedReservation(camp, rInFlight, pInFlight, uInFlight, "RESERVED", oInFlight, false, false);

        // 3. Timed-out discrepancy (PAID 8 min ago, granted, reservation still RESERVED) -> visible OPEN case!
        long oTimeout = id(newId()), pTimeout = id(newId()), rTimeout = id(newId()), uTimeout = id(newId()), payNoTimeout = id(newId());
        orderIds.add(oTimeout); userIds.add(uTimeout);
        creationTx.executeWithoutResult(s -> creditAccount.grant(
                new Paid(Long.toString(oTimeout), Long.toString(uTimeout), Long.toString(rTimeout), 20L, Long.toString(pTimeout)), "trace-to"));
        orderDb.update("""
                INSERT INTO orders(order_no,purchase_no,user_id,order_type,reservation_id,snapshot,amount_fen,credits,
                                   status,fulfillment_status,expire_at,paid_at,payment_no,channel_trade_no,updated_at)
                VALUES (?,?,?,'SECKILL',?,JSON_OBJECT(),45,20,'PAID','GRANTED',?,?,?,?,?)
                """, oTimeout, pTimeout, uTimeout, rTimeout, t.plusMinutes(15), t.minusMinutes(8), payNoTimeout, "MOCK-" + payNoTimeout, t.minusMinutes(8));
        payDb.update("""
                INSERT INTO payment(order_no,payment_no,channel,channel_trade_no,amount_fen,expire_at,status,updated_at)
                VALUES (?,?,'MOCK',?,45,?,'PAID',?)
                """, oTimeout, payNoTimeout, "MOCK-" + payNoTimeout, t.plusMinutes(15), t.minusMinutes(8));
        seedReservation(camp, rTimeout, pTimeout, uTimeout, "RESERVED", oTimeout, false, false);

        // 4. PAYMENT_AFTER_CLOSE (Order CLOSED, Reservation RELEASED, late payment PAID + order_exception recorded)
        //    -> immediate visible MANUAL case with channelTradeNo, amountFen, disposition, NO reopen, NO grant, NO auto-refund!
        long oLate = id(newId()), pLate = id(newId()), rLate = id(newId()), uLate = id(newId()), payNoLate = id(newId());
        orderIds.add(oLate); userIds.add(uLate);
        String lateTradeNo = "MOCK-LATE-" + payNoLate;
        orderDb.update("""
                INSERT INTO orders(order_no,purchase_no,user_id,order_type,reservation_id,snapshot,amount_fen,credits,
                                   status,fulfillment_status,expire_at,updated_at)
                VALUES (?,?,?,'SECKILL',?,JSON_OBJECT(),45,20,'CLOSED','NONE',?,?)
                """, oLate, pLate, uLate, rLate, t.minusMinutes(10), t.minusMinutes(6));
        String lateEvJson = """
                {"orderNo":"%d","purchaseNo":"%d","reservationId":"%d","paymentNo":"%d","channelTradeNo":"%s","amountFen":45,"orderAmountFen":45,"orderStatus":"CLOSED","disposition":"PENDING_RECEIPT_VERIFICATION","allowReopen":false,"allowAutoRefund":false}
                """.formatted(oLate, pLate, rLate, payNoLate, lateTradeNo).trim();
        orderDb.update("""
                INSERT INTO order_exception(order_no,reason,evidence,fingerprint,status)
                VALUES (?,'PAYMENT_AFTER_CLOSE',?,UNHEX(SHA2(?,256)),'OPEN')
                """, oLate, lateEvJson, lateEvJson);
        payDb.update("""
                INSERT INTO payment(order_no,payment_no,channel,channel_trade_no,amount_fen,expire_at,status,updated_at)
                VALUES (?,?,'MOCK',?,45,?,'PAID',?)
                """, oLate, payNoLate, lateTradeNo, t.minusMinutes(10), t.minusMinutes(6));
        seedReservation(camp, rLate, pLate, uLate, "RELEASED", oLate, false, true);

        // Run isolated read-only reconciliation scan once.
        disabledScanner.scan();

        // Healthy order must NOT produce any case.
        assertEquals(0, creationDb.queryForObject("SELECT COUNT(*) FROM reconcile_case WHERE biz_id=?",
                Integer.class, Long.toString(oOk)));

        // In-flight propagation case exists in DB as hidden (is_visible=FALSE), NOT in visible finance listing!
        var inFlightRow = creationDb.queryForMap("SELECT kind,status,is_visible,evidence FROM reconcile_case WHERE biz_id=?",
                Long.toString(oInFlight));
        assertEquals("PAID_NO_GRANT", inFlightRow.get("kind"));
        assertEquals("OPEN", inFlightRow.get("status"));
        assertEquals(false, inFlightRow.get("is_visible"));
        assertTrue(inFlightRow.get("evidence").toString().contains("RESERVATION_SOLD_PENDING"));

        // Visible listing shows ONLY timed-out discrepancy & PAYMENT_AFTER_CLOSE (not in-flight!).
        var visible = cases.list(ACTOR, null, null, null, null, null, 20).items();
        assertEquals(2, visible.size());

        var timeoutView = visible.stream().filter(v -> v.businessId().equals(Long.toString(oTimeout))).findFirst().orElseThrow();
        assertEquals(PAID_NO_GRANT, timeoutView.kind());
        assertEquals(OPEN, timeoutView.status());
        assertEquals("RESERVATION_SOLD_OVERDUE", timeoutView.evidence().get("propagationStage"));
        assertEquals("RESERVED", timeoutView.evidence().get("reservationStatus"));

        var lateView = visible.stream().filter(v -> v.businessId().equals(Long.toString(oLate))).findFirst().orElseThrow();
        assertEquals(PAYMENT_MISMATCH, lateView.kind());
        assertEquals(MANUAL, lateView.status());
        assertEquals("PAYMENT_AFTER_CLOSE", lateView.evidence().get("conflictType"));
        assertEquals(lateTradeNo, lateView.evidence().get("channelTradeNo"));
        assertEquals(Long.toString(payNoLate), lateView.evidence().get("paymentNo"));
        assertEquals("45", lateView.evidence().get("paymentAmountFen"));
        assertEquals("PENDING_RECEIPT_VERIFICATION", lateView.evidence().get("disposition"));
        assertEquals("NO_REOPEN_NO_AUTO_REFUND", lateView.evidence().get("actionPolicy"));
        assertEquals("OPEN", lateView.evidence().get("orderExceptionStatus"));
        assertEquals("RELEASED", lateView.evidence().get("reservationStatus"));

        // Verify read-only reconciliation did NOT reopen CLOSED order, did NOT alter reservation, and granted 0 credits to uLate!
        assertEquals("CLOSED", orderDb.queryForObject("SELECT status FROM orders WHERE order_no=?", String.class, oLate));
        assertEquals("RELEASED", campaignDb.queryForObject("SELECT status FROM campaign_reservation WHERE reservation_id=?", String.class, rLate));
        assertEquals(0L, creditAccount.balance(uLate).granted());
        assertEquals(0, creationDb.queryForObject("SELECT COUNT(*) FROM credit_ledger WHERE biz_type='ORDER' AND biz_id=?", Integer.class, oLate));

        // Verify Micrometer scan & finding metrics recorded with bounded tags (no business IDs).
        assertTrue(meters.get("ai.reconciliation.scan.duration").tag("source", "ORDER").tag("outcome", "ok").timer().count() >= 1);
        meters.forEachMeter(meter -> meter.getId().getTags().forEach(tag -> {
            assertFalse(tag.getValue().equals(Long.toString(oLate)), "Business ID leaked into meter tag: " + meter.getId());
            assertFalse(tag.getValue().equals(Long.toString(oTimeout)), "Business ID leaked into meter tag: " + meter.getId());
        }));
    }
}
