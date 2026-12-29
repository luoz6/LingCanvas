package com.lingcanvas.ai.campaign;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lingcanvas.ai.outbox.CampaignOutboxFixture;
import com.lingcanvas.ai.trade.TradeMessages;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import static com.lingcanvas.ai.trade.Trade.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@EnabledIfEnvironmentVariable(named = "AI_CREATION_TEST_PORT", matches = "[0-9]+")
class ReservationRecoveryStageDTest {
    private final long campaign = id(newId());
    private final long product = id(newId());
    private final CampaignAdmission admission = mock(CampaignAdmission.class);
    private final CampaignOrders orders = mock(CampaignOrders.class);

    private HikariDataSource dataSource;
    private JdbcTemplate db;
    private TransactionTemplate tx;
    private SimpleMeterRegistry meters;
    private CampaignDbBudget budget;
    private TradeMessages messages;
    private PurchaseController purchases;
    private ReservationEvents outcomes;
    private ExecutorService lookups;
    private ReservationRecovery recovery;
    private PurchaseController.Purchase quote;

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> now;

        MutableClock(Instant initial) {
            this.now = new AtomicReference<>(initial);
        }

        void set(Instant instant) {
            now.set(instant);
        }

        void advance(Duration delta) {
            now.updateAndGet(cur -> cur.plus(delta));
        }

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now.get(); }
    }

    @BeforeEach
    void setUp() {
        var pool = new HikariConfig();
        pool.setJdbcUrl("jdbc:mysql://127.0.0.1:" + System.getenv("AI_CREATION_TEST_PORT")
                + "/ai_campaign_db?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&allowPublicKeyRetrieval=true&useSSL=false");
        pool.setUsername("task_test");
        pool.setPassword(System.getenv("AI_CREATION_TEST_PASSWORD"));
        pool.setMaximumPoolSize(32);
        pool.setMinimumIdle(2);
        dataSource = new HikariDataSource(pool);
        db = new JdbcTemplate(dataSource);
        tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        meters = new SimpleMeterRegistry();
        budget = new CampaignDbBudget(meters, 16, 2, 2, 5_000);
        var json = new ObjectMapper().findAndRegisterModules();
        var outbox = CampaignOutboxFixture.create(db, json, tx);
        messages = new TradeMessages(null, outbox, json);
        purchases = new PurchaseController(db, tx, outbox, json, orders, new CampaignReservations(db), admission,
                new PurchaseReplay(db, meters, 32, 100, 300, 1), meters, budget, new CampaignRuntime(db), mock(CampaignQueue.class));
        outcomes = new ReservationEvents(db, messages, budget, new CampaignRuntime(db), new CampaignReservations(db), null);
        lookups = new RecoveryScheduling().reservationLookups();
        recovery = new ReservationRecovery(db, tx, messages, orders, outcomes, lookups, meters, budget, new CampaignRuntime(db));
        quote = new PurchaseController.Purchase("SECKILL", Long.toString(product), Long.toString(campaign), 1L, 45L);
        db.update("INSERT INTO credit_package(package_id,price_fen,credits,status) VALUES (?,100,20,'ACTIVE')", product);
        db.update("""
                INSERT INTO campaign(initial_mode,campaign_id,package_id,package_version,start_at,end_at,status,price_fen,total,available)
                VALUES ('MYSQL',?,?,1,UTC_TIMESTAMP(3)-INTERVAL 1 MINUTE,UTC_TIMESTAMP(3)+INTERVAL 20 MINUTE,'ACTIVE',45,200,200)
                """, campaign, product);
    }

    @AfterEach
    void tearDown() {
        if (lookups != null) lookups.shutdownNow();
        if (dataSource == null) return;
        try {
            db.update("DELETE e FROM outbox_event e JOIN purchase_request p ON e.biz_id=CAST(p.purchase_no AS CHAR) WHERE p.package_id=?", product);
            db.update("DELETE e FROM reservation_exception e JOIN campaign_reservation r USING(reservation_id) WHERE r.campaign_id=?", campaign);
            db.update("DELETE FROM campaign_stock_flow WHERE campaign_id=?", campaign);
            db.update("DELETE FROM campaign_reservation WHERE campaign_id=?", campaign);
            db.update("DELETE FROM campaign_user_quota WHERE campaign_id=?", campaign);
            db.update("DELETE FROM purchase_request WHERE package_id=?", product);
            db.update("DELETE FROM campaign WHERE package_id=?", product);
            db.update("DELETE FROM credit_package WHERE package_id=?", product);
        } finally {
            meters.close();
            dataSource.close();
        }
    }

    private record CreatedRes(long userId, String purchaseNo, long resId) {}

    private CreatedRes createReservation(long userId, String key) {
        var accepted = purchases.submit(userId, key, quote);
        long resId = db.queryForObject("SELECT reservation_id FROM purchase_request WHERE purchase_no=?",
                Long.class, id(accepted.purchaseNo()));
        return new CreatedRes(userId, accepted.purchaseNo(), resId);
    }

    @Test
    void d01_distinguishesNotFoundOwnerMismatchQuotaParityTimeoutAndOldServerFallback() {
        var rNotFound = createReservation(1001L, "d01-nf");
        var rOwnerBad = createReservation(1002L, "d01-owner");
        var rQuotaBadBatch = createReservation(1003L, "d01-qbatch");
        var rQuotaBadSingle = createReservation(1004L, "d01-qsingle");
        var rGood = createReservation(1005L, "d01-good");

        // Expire rNotFound create_by so explicit NOT_FOUND enqueues TERMINATE (not release).
        db.update("""
                UPDATE campaign_reservation
                   SET create_by=UTC_TIMESTAMP(3)-INTERVAL 5 SECOND, next_check_at='2000-01-01'
                 WHERE reservation_id=?
                """, rNotFound.resId());
        db.update("UPDATE campaign_reservation SET next_check_at='2000-01-01' WHERE reservation_id IN (?,?,?,?)",
                rOwnerBad.resId(), rQuotaBadBatch.resId(), rQuotaBadSingle.resId(), rGood.resId());
        // Corrupt quota status on both batch & single quota-mismatch fixtures to verify identical adjudication.
        db.update("UPDATE campaign_user_quota SET status='RELEASED' WHERE campaign_id=? AND user_id IN (?,?)",
                campaign, rQuotaBadBatch.userId(), rQuotaBadSingle.userId());

        // 1. Timeout / 503 on batch-lookup-v2: must defer EVERYTHING, never treat as NOT_FOUND, never release or terminate!
        when(orders.lookupBatchV2(anyList())).thenThrow(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "TIMEOUT"));
        recovery.scan();
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM outbox_event WHERE topic=? AND biz_id=?",
                Integer.class, TERMINATE, rNotFound.purchaseNo()));
        assertEquals(195, db.queryForObject("SELECT available FROM campaign WHERE campaign_id=?", Integer.class, campaign));
        assertEquals(1.0, meters.get("lingcanvas.campaign.recovery.rpc").tag("path", "batch_v2").tag("outcome", "error").counter().count());

        // Make rows due again and run real batch-lookup-v2 mixed response (first 4 rows; leave rQuotaBadSingle future for single check).
        db.update("UPDATE campaign_reservation SET next_check_at='2000-01-01' WHERE reservation_id IN (?,?,?,?)",
                rNotFound.resId(), rOwnerBad.resId(), rQuotaBadBatch.resId(), rGood.resId());
        db.update("UPDATE campaign_reservation SET next_check_at=UTC_TIMESTAMP(3)+INTERVAL 1 HOUR WHERE reservation_id=?",
                rQuotaBadSingle.resId());

        reset(orders);
        String badOwnerOrder = newId(), quotaBatchOrder = newId(), goodOrder = newId();
        when(orders.lookupBatchV2(anyList())).thenAnswer(inv -> {
            @SuppressWarnings("unchecked")
            List<String> req = (List<String>) inv.getArgument(0);
            Map<String, BatchOrderItem> map = new LinkedHashMap<>();
            for (String p : req) {
                if (p.equals(rNotFound.purchaseNo())) {
                    map.put(p, new BatchOrderItem(p, null, BatchOrderItem.NOT_FOUND, null));
                } else if (p.equals(rOwnerBad.purchaseNo())) {
                    // Wrong userId (999999 instead of 1002)!
                    map.put(p, new BatchOrderItem(p, "999999", BatchOrderItem.FOUND,
                            new OrderView(badOwnerOrder, "PENDING_PAYMENT", "NONE", Instant.now().plusSeconds(900), 45, 20, Long.toString(rOwnerBad.resId()))));
                } else if (p.equals(rQuotaBadBatch.purchaseNo())) {
                    map.put(p, new BatchOrderItem(p, Long.toString(rQuotaBadBatch.userId()), BatchOrderItem.FOUND,
                            new OrderView(quotaBatchOrder, "PENDING_PAYMENT", "NONE", Instant.now().plusSeconds(900), 45, 20, Long.toString(rQuotaBadBatch.resId()))));
                } else if (p.equals(rGood.purchaseNo())) {
                    map.put(p, new BatchOrderItem(p, Long.toString(rGood.userId()), BatchOrderItem.FOUND,
                            new OrderView(goodOrder, "PENDING_PAYMENT", "NONE", Instant.now().plusSeconds(900), 45, 20, Long.toString(rGood.resId()))));
                }
            }
            return new CampaignOrders.BatchOrdersV2(map);
        });

        recovery.scan();

        // Explicit NOT_FOUND enqueued TERMINATE (and did NOT release stock!).
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM outbox_event WHERE topic=? AND biz_id=?",
                Integer.class, TERMINATE, rNotFound.purchaseNo()));
        assertEquals("RESERVED", db.queryForObject("SELECT status FROM campaign_reservation WHERE reservation_id=?",
                String.class, rNotFound.resId()));

        // Wrong owner recorded ORDER_OWNER_MISMATCH and did NOT bind order_no!
        assertNull(db.queryForObject("SELECT order_no FROM campaign_reservation WHERE reservation_id=?",
                Long.class, rOwnerBad.resId()));
        assertEquals("ORDER_OWNER_MISMATCH", db.queryForObject(
                "SELECT reason FROM reservation_exception WHERE reservation_id=?", String.class, rOwnerBad.resId()));

        // Batch quota mismatch recorded QUOTA_MISMATCH and did NOT bind order_no!
        assertNull(db.queryForObject("SELECT order_no FROM campaign_reservation WHERE reservation_id=?",
                Long.class, rQuotaBadBatch.resId()));
        assertEquals("QUOTA_MISMATCH", db.queryForObject(
                "SELECT reason FROM reservation_exception WHERE reservation_id=?", String.class, rQuotaBadBatch.resId()));

        // Good row bound cleanly!
        assertEquals(id(goodOrder), db.queryForObject("SELECT order_no FROM campaign_reservation WHERE reservation_id=?",
                Long.class, rGood.resId()));

        // Single path quota mismatch parity check:
        String quotaSingleOrder = newId();
        db.update("UPDATE campaign_reservation SET next_check_at='2000-01-01' WHERE reservation_id=?", rQuotaBadSingle.resId());
        when(orders.lookup(rQuotaBadSingle.purchaseNo(), rQuotaBadSingle.userId()))
                .thenReturn(new OrderView(quotaSingleOrder, "PENDING_PAYMENT", "NONE", Instant.now().plusSeconds(900), 45, 20, Long.toString(rQuotaBadSingle.resId())));
        recovery.scan();
        assertNull(db.queryForObject("SELECT order_no FROM campaign_reservation WHERE reservation_id=?",
                Long.class, rQuotaBadSingle.resId()));
        assertEquals("QUOTA_MISMATCH", db.queryForObject(
                "SELECT reason FROM reservation_exception WHERE reservation_id=?", String.class, rQuotaBadSingle.resId()));

        // 2. Old Order server (404/405/501 -> BatchLookupV2UnsupportedException) falls back to bounded single user-filtered lookup!
        var rOld1 = createReservation(1006L, "d01-old1");
        var rOld2 = createReservation(1007L, "d01-old2");
        String oldOrder1 = newId(), oldOrder2 = newId();
        db.update("UPDATE campaign_reservation SET next_check_at='2000-01-01' WHERE reservation_id IN (?,?)",
                rOld1.resId(), rOld2.resId());
        reset(orders);
        when(orders.lookupBatchV2(anyList()))
                .thenThrow(new CampaignOrders.BatchLookupV2UnsupportedException("404", null));
        when(orders.lookup(rOld1.purchaseNo(), rOld1.userId()))
                .thenReturn(new OrderView(oldOrder1, "PENDING_PAYMENT", "NONE", Instant.now().plusSeconds(900), 45, 20, Long.toString(rOld1.resId())));
        when(orders.lookup(rOld2.purchaseNo(), rOld2.userId()))
                .thenReturn(new OrderView(oldOrder2, "PAID", "GRANTED", Instant.now().plusSeconds(900), 45, 20, Long.toString(rOld2.resId())));

        recovery.scan();

        assertEquals(id(oldOrder1), db.queryForObject("SELECT order_no FROM campaign_reservation WHERE reservation_id=?", Long.class, rOld1.resId()));
        assertEquals("SOLD", db.queryForObject("SELECT status FROM campaign_reservation WHERE reservation_id=?", String.class, rOld2.resId()));
        assertTrue(meters.get("lingcanvas.campaign.recovery.rpc").tag("path", "batch_v2").tag("outcome", "unsupported").counter().count() >= 1.0);
        verify(orders, times(1)).lookup(rOld1.purchaseNo(), rOld1.userId());
        verify(orders, times(1)).lookup(rOld2.purchaseNo(), rOld2.userId());
    }

    @Test
    void d02_threeCategoryQuotaBorrowingAndCoveringIndexPlan() {
        var hints = new HashSet<Long>();
        var unbounds = new HashSet<Long>();
        var bounds = new HashSet<Long>();

        // Seed 30 terminal_hint + 50 unbound + 30 bound = 110 due rows.
        for (int i = 0; i < 30; i++) {
            var r = createReservation(2000L + i, "hint-" + i);
            hints.add(r.resId());
            db.update("""
                    UPDATE campaign_reservation
                       SET unverified_order_no=?, next_check_at=TIMESTAMPADD(SECOND,?,'2000-01-01 00:00:00')
                     WHERE reservation_id=?
                    """, 80000L + i, i, r.resId());
        }
        for (int i = 0; i < 50; i++) {
            var r = createReservation(3000L + i, "unb-" + i);
            unbounds.add(r.resId());
            db.update("""
                    UPDATE campaign_reservation
                       SET next_check_at=TIMESTAMPADD(SECOND,?,'2000-01-01 00:00:00')
                     WHERE reservation_id=?
                    """, i, r.resId());
        }
        for (int i = 0; i < 30; i++) {
            var r = createReservation(4000L + i, "bnd-" + i);
            bounds.add(r.resId());
            db.update("""
                    UPDATE campaign_reservation
                       SET order_no=?, next_check_at=TIMESTAMPADD(SECOND,?,'2000-01-01 00:00:00')
                     WHERE reservation_id=?
                    """, 90000L + i, i, r.resId());
        }

        // Case 1: All three categories saturated -> exact 25% (16) / 50% (32) / 25% (16) = 64!
        var full = recovery.candidates();
        assertEquals(64, full.size());
        assertEquals(16, full.stream().filter(c -> hints.contains(c.reservation())).count());
        assertEquals(32, full.stream().filter(c -> unbounds.contains(c.reservation())).count());
        assertEquals(16, full.stream().filter(c -> bounds.contains(c.reservation())).count());

        // Case 2: Only 4 terminal_hint due -> unbound borrows 12 unused slots (4 + 44 + 16 = 64)!
        db.update("""
                UPDATE campaign_reservation SET next_check_at='2099-01-01'
                 WHERE campaign_id=? AND recovery_kind=0 AND next_check_at>='2000-01-01 00:00:04'
                """, campaign);
        var borrowUnbound = recovery.candidates();
        assertEquals(64, borrowUnbound.size());
        assertEquals(4, borrowUnbound.stream().filter(c -> hints.contains(c.reservation())).count());
        assertEquals(44, borrowUnbound.stream().filter(c -> unbounds.contains(c.reservation())).count());
        assertEquals(16, borrowUnbound.stream().filter(c -> bounds.contains(c.reservation())).count());

        // Case 3: Restore all 30 terminal_hint, drop unbound to 10 -> terminal_hint borrows 22 (30 -> 30, then bound borrows remaining 24 -> 30 + 10 + 24 = 64)!
        db.update("UPDATE campaign_reservation SET next_check_at='2000-01-01 00:00:01' WHERE campaign_id=? AND recovery_kind=0", campaign);
        db.update("""
                UPDATE campaign_reservation SET next_check_at='2099-01-01'
                 WHERE campaign_id=? AND recovery_kind=1 AND next_check_at>='2000-01-01 00:00:10'
                """, campaign);
        var borrowHintThenBound = recovery.candidates();
        assertEquals(64, borrowHintThenBound.size());
        assertEquals(30, borrowHintThenBound.stream().filter(c -> hints.contains(c.reservation())).count());
        assertEquals(10, borrowHintThenBound.stream().filter(c -> unbounds.contains(c.reservation())).count());
        assertEquals(24, borrowHintThenBound.stream().filter(c -> bounds.contains(c.reservation())).count());

        // Case 4: Verify covering index execution plan (ix_reservation_recovery_kind, Using index, no filesort) on real MySQL 8.0!
        db.execute("ANALYZE TABLE campaign_reservation");
        for (int kind : List.of(0, 1, 2)) {
            var plans = db.queryForList("""
                    EXPLAIN SELECT r.reservation_id,r.campaign_id
                      FROM campaign_reservation r FORCE INDEX (ix_reservation_recovery_kind)
                      STRAIGHT_JOIN campaign_runtime c ON c.campaign_id=r.campaign_id
                     WHERE r.status='RESERVED' AND r.recovery_kind=?
                       AND r.next_check_at<=UTC_TIMESTAMP(3) AND c.freeze_t3=FALSE
                     ORDER BY r.next_check_at,r.reservation_id LIMIT 64
                    """, kind);
            var rPlan = plans.stream().filter(row -> "r".equals(row.get("table"))).findFirst().orElseThrow();
            assertEquals("ix_reservation_recovery_kind", rPlan.get("key"));
            String extra = String.valueOf(rPlan.get("Extra"));
            assertTrue(extra.contains("Using index"), "Expected covering index for kind=" + kind + " but got: " + extra);
            assertFalse(extra.contains("Using filesort"), "Unexpected filesort for kind=" + kind + ": " + extra);
        }

        // Patch #7: decoupled oldest-overdue LIMIT 1 query uses ix_reservation_recovery_kind without filesort!
        for (int kind : List.of(0, 1, 2)) {
            var oldestPlan = db.queryForList("""
                    EXPLAIN SELECT created_at, next_check_at
                      FROM campaign_reservation FORCE INDEX (ix_reservation_recovery_kind)
                     WHERE status='RESERVED' AND recovery_kind=? AND next_check_at<=UTC_TIMESTAMP(3)
                     ORDER BY next_check_at, reservation_id
                     LIMIT 1
                    """, kind);
            var row = oldestPlan.get(0);
            assertEquals("ix_reservation_recovery_kind", row.get("key"));
            assertFalse(String.valueOf(row.get("Extra")).contains("Using filesort"),
                    "Oldest overdue LIMIT 1 query must not filesort for kind=" + kind + ": " + row);
        }
        recovery.sampleOldestOverdue();
        assertTrue(meters.get("lingcanvas.campaign.recovery.overdue.seconds.by_kind").tag("kind", "terminal_hint").gauge().value() > 0.0);
        assertTrue(meters.get("lingcanvas.campaign.recovery.overdue.seconds.by_kind").tag("kind", "unbound").gauge().value() > 0.0);
        assertTrue(meters.get("lingcanvas.campaign.recovery.overdue.seconds.by_kind").tag("kind", "bound").gauge().value() > 0.0);

        // Patch #7: verify scan() does NOT run full-table stock aggregation; decoupled sampleStockCounts() populates it instead.
        when(orders.lookupBatchV2(anyList())).thenThrow(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "DEFER"));
        recovery.scan();
        assertEquals(0.0, meters.get("lingcanvas.campaign.recovery.stock.by_kind").tag("kind", "terminal_hint").gauge().value(),
                "1s recovery scan must NOT execute full-table RESERVED stock aggregation");
        assertEquals(0.0, meters.get("lingcanvas.campaign.recovery.stock.by_kind").tag("kind", "unbound").gauge().value());
        assertEquals(0.0, meters.get("lingcanvas.campaign.recovery.stock.by_kind").tag("kind", "bound").gauge().value());

        // Decoupled stock sampler updates stock.by_kind accurately.
        recovery.sampleStockCounts();
        assertEquals(30.0, meters.get("lingcanvas.campaign.recovery.stock.by_kind").tag("kind", "terminal_hint").gauge().value());
        assertEquals(50.0, meters.get("lingcanvas.campaign.recovery.stock.by_kind").tag("kind", "unbound").gauge().value());
        assertEquals(30.0, meters.get("lingcanvas.campaign.recovery.stock.by_kind").tag("kind", "bound").gauge().value());
    }

    @Test
    void d02_multiInstanceSkipLockedAdvancesPastLockedRowsAndRecordsOverlapMetrics() throws Exception {
        // Create 96 due unbound rows.
        var created = new ArrayList<CreatedRes>();
        var expected = new HashMap<String, BatchOrderItem>();
        for (int i = 0; i < 96; i++) {
            var r = createReservation(5000L + i, "skip-" + i);
            created.add(r);
            String orderNo = newId();
            expected.put(r.purchaseNo(), new BatchOrderItem(r.purchaseNo(), Long.toString(r.userId()), BatchOrderItem.FOUND,
                    new OrderView(orderNo, "PENDING_PAYMENT", "NONE", Instant.now().plusSeconds(900), 45, 20, Long.toString(r.resId()))));
            db.update("UPDATE campaign_reservation SET next_check_at=TIMESTAMPADD(SECOND,?,'2000-01-01 00:00:00') WHERE reservation_id=?",
                    i, r.resId());
        }
        when(orders.lookupBatchV2(anyList())).thenAnswer(inv -> {
            @SuppressWarnings("unchecked")
            List<String> req = (List<String>) inv.getArgument(0);
            Map<String, BatchOrderItem> map = new LinkedHashMap<>();
            for (String p : req) map.put(p, expected.get(p));
            return new CampaignOrders.BatchOrdersV2(map);
        });

        // Simulate peer instance (READ COMMITTED, single-row PK locks like ReservationRecovery.claim) holding FOR UPDATE locks on ALL 64 oldest rows!
        try (Connection peerConn = dataSource.getConnection()) {
            peerConn.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            peerConn.setAutoCommit(false);
            var lockedIds = created.subList(0, 64).stream().map(CreatedRes::resId).toList();
            try (var ps = peerConn.prepareStatement("SELECT reservation_id FROM campaign_reservation WHERE reservation_id=? FOR UPDATE")) {
                for (long lockedId : lockedIds) {
                    ps.setLong(1, lockedId);
                    try (var rs = ps.executeQuery()) {
                        assertTrue(rs.next());
                    }
                }
            }

            // Our instance must NOT stop on 0 claimed from the first locked page — it must skip past the 64 locked rows
            // and bind all 32 unlocked rows in the same scan!
            recovery.scan();

            int boundCount = db.queryForObject(
                    "SELECT COUNT(*) FROM campaign_reservation WHERE campaign_id=? AND order_no IS NOT NULL",
                    Integer.class, campaign);
            assertEquals(32, boundCount, "Must skip 64 peer-locked rows and bind all 32 unlocked rows in same scan");
            assertTrue(meters.get("lingcanvas.campaign.recovery.claim.skipped").counter().count() >= 64.0);
            assertEquals(32.0, meters.get("lingcanvas.campaign.recovery.claim.acquired").counter().count());
            assertTrue(meters.get("lingcanvas.campaign.recovery.waves").counter().count() >= 1.0);

            peerConn.rollback();
        }

        // Also test partial-page lock (20 oldest rows locked out of remaining 64 due): must NOT prematurely break on claimed.size() < 64!
        try (Connection peerConn = dataSource.getConnection()) {
            peerConn.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            peerConn.setAutoCommit(false);
            var lockedIds = created.subList(0, 20).stream().map(CreatedRes::resId).toList();
            try (var ps = peerConn.prepareStatement("SELECT reservation_id FROM campaign_reservation WHERE reservation_id=? FOR UPDATE")) {
                for (long lockedId : lockedIds) {
                    ps.setLong(1, lockedId);
                    try (var rs = ps.executeQuery()) {
                        assertTrue(rs.next());
                    }
                }
            }

            recovery.scan();

            int boundCount = db.queryForObject(
                    "SELECT COUNT(*) FROM campaign_reservation WHERE campaign_id=? AND order_no IS NOT NULL",
                    Integer.class, campaign);
            assertEquals(32 + 44, boundCount, "Must bind all 44 remaining unlocked rows while 20 are peer-locked");
            peerConn.rollback();
        }
    }

    @Test
    void d02_f08_concurrentEventFirstBindFirstTerminalCommittedAndNullNextCheckRepair() {
        // Race A (事件先到 during batch RPC): terminal event pulls next_check_at earlier while Order RPC is in flight.
        var rEventFirst1 = createReservation(6001L, "race-ef1");
        var rEventFirst2 = createReservation(6002L, "race-ef2");
        String orderEf1 = newId(), orderEf2 = newId();
        Instant futureExpire = Instant.now().plusSeconds(900);
        db.update("UPDATE campaign_reservation SET next_check_at='2000-01-01' WHERE reservation_id IN (?,?)",
                rEventFirst1.resId(), rEventFirst2.resId());

        var eventFired = new AtomicBoolean(false);
        when(orders.lookupBatchV2(anyList())).thenAnswer(inv -> {
            if (eventFired.compareAndSet(false, true)) {
                // Concurrent PAID event arrives before bindBatch commits!
                tx.executeWithoutResult(s -> outcomes.paid(
                        new Paid(orderEf1, Long.toString(rEventFirst1.userId()), Long.toString(rEventFirst1.resId()), 20, rEventFirst1.purchaseNo())));
            }
            @SuppressWarnings("unchecked")
            List<String> req = (List<String>) inv.getArgument(0);
            Map<String, BatchOrderItem> map = new LinkedHashMap<>();
            for (String p : req) {
                if (p.equals(rEventFirst1.purchaseNo())) {
                    map.put(p, new BatchOrderItem(p, Long.toString(rEventFirst1.userId()), BatchOrderItem.FOUND,
                            new OrderView(orderEf1, "PENDING_PAYMENT", "NONE", futureExpire, 45, 20, Long.toString(rEventFirst1.resId()))));
                } else {
                    map.put(p, new BatchOrderItem(p, Long.toString(rEventFirst2.userId()), BatchOrderItem.FOUND,
                            new OrderView(orderEf2, "PENDING_PAYMENT", "NONE", futureExpire, 45, 20, Long.toString(rEventFirst2.resId()))));
                }
            }
            return new CampaignOrders.BatchOrdersV2(map);
        });

        recovery.scan();

        // rEventFirst1 MUST be bound to orderEf1, unverified_order_no cleared, AND its earlier next_check_at preserved (<= now + 5s, NOT +5min)!
        var rowEf1 = db.queryForMap("""
                SELECT order_no, unverified_order_no, next_check_at <= UTC_TIMESTAMP(3) + INTERVAL 5 SECOND AS kept_early
                  FROM campaign_reservation WHERE reservation_id=?
                """, rEventFirst1.resId());
        assertEquals(id(orderEf1), ((Number) rowEf1.get("order_no")).longValue());
        assertNull(rowEf1.get("unverified_order_no"));
        assertEquals(1, ((Number) rowEf1.get("kept_early")).intValue(), "Earlier next_check_at set by concurrent event must NOT be overwritten");

        // rEventFirst2 had no concurrent event -> bound AND rescheduled ~5 minutes ahead!
        var rowEf2 = db.queryForMap("""
                SELECT order_no, next_check_at >= UTC_TIMESTAMP(3) + INTERVAL 4 MINUTE AS scheduled_5m
                  FROM campaign_reservation WHERE reservation_id=?
                """, rEventFirst2.resId());
        assertEquals(id(orderEf2), ((Number) rowEf2.get("order_no")).longValue());
        assertEquals(1, ((Number) rowEf2.get("scheduled_5m")).intValue());

        // Race B (绑定先到): rEventFirst2 is already bound -> terminal event arrives and transitions directly to SOLD with next_check_at=NULL!
        tx.executeWithoutResult(s -> outcomes.paid(
                new Paid(orderEf2, Long.toString(rEventFirst2.userId()), Long.toString(rEventFirst2.resId()), 20, rEventFirst2.purchaseNo())));
        assertEquals("SOLD", db.queryForObject("SELECT status FROM campaign_reservation WHERE reservation_id=?", String.class, rEventFirst2.resId()));
        assertNull(db.queryForObject("SELECT next_check_at FROM campaign_reservation WHERE reservation_id=?", LocalDateTime.class, rEventFirst2.resId()));

        // Race C (终态先落库 during batch RPC): another worker commits SOLD while Order RPC is in flight.
        var rTerm1 = createReservation(6003L, "race-term1");
        var rTerm2 = createReservation(6004L, "race-term2");
        String orderTerm1 = newId(), orderTerm2 = newId();
        db.update("UPDATE campaign_reservation SET next_check_at='2000-01-01' WHERE reservation_id IN (?,?)",
                rTerm1.resId(), rTerm2.resId());
        // Make rEventFirst1 future so only rTerm1 & rTerm2 are due.
        db.update("UPDATE campaign_reservation SET next_check_at='2099-01-01' WHERE reservation_id=?", rEventFirst1.resId());

        reset(orders);
        var terminalCommitted = new AtomicBoolean(false);
        when(orders.lookupBatchV2(anyList())).thenAnswer(inv -> {
            if (terminalCommitted.compareAndSet(false, true)) {
                // Concurrent worker observes SOLD directly before bindBatch runs!
                tx.executeWithoutResult(s -> outcomes.observe(new ReservationEvents.Evidence(
                        rTerm1.resId(), id(orderTerm1), id(rTerm1.purchaseNo()), rTerm1.userId(), 20L, 45L, true)));
            }
            @SuppressWarnings("unchecked")
            List<String> req = (List<String>) inv.getArgument(0);
            Map<String, BatchOrderItem> map = new LinkedHashMap<>();
            for (String p : req) {
                if (p.equals(rTerm1.purchaseNo())) {
                    map.put(p, new BatchOrderItem(p, Long.toString(rTerm1.userId()), BatchOrderItem.FOUND,
                            new OrderView(orderTerm1, "PENDING_PAYMENT", "NONE", futureExpire, 45, 20, Long.toString(rTerm1.resId()))));
                } else {
                    map.put(p, new BatchOrderItem(p, Long.toString(rTerm2.userId()), BatchOrderItem.FOUND,
                            new OrderView(orderTerm2, "PENDING_PAYMENT", "NONE", futureExpire, 45, 20, Long.toString(rTerm2.resId()))));
                }
            }
            return new CampaignOrders.BatchOrdersV2(map);
        });
        recovery.scan();
        assertEquals("SOLD", db.queryForObject("SELECT status FROM campaign_reservation WHERE reservation_id=?", String.class, rTerm1.resId()));
        assertNull(db.queryForObject("SELECT next_check_at FROM campaign_reservation WHERE reservation_id=?", LocalDateTime.class, rTerm1.resId()));
        assertEquals(id(orderTerm2), db.queryForObject("SELECT order_no FROM campaign_reservation WHERE reservation_id=?", Long.class, rTerm2.resId()));

        // Verify zero/unknown batchUpdate counts (0, -2, -3) adjudication:
        var now = LocalDateTime.now(ZoneOffset.UTC);
        // (a) Already terminal (rTerm1) with count=0 -> benign no-op
        recovery.verifyBindBatchCounts(List.of(new ReservationRecovery.BindOp(rTerm1.resId(), id(orderTerm1), now, now.plusMinutes(5))), new int[]{0});
        // (b) Already bound with same order (rTerm2) with SUCCESS_NO_INFO (-2) -> verified ok
        recovery.verifyBindBatchCounts(List.of(new ReservationRecovery.BindOp(rTerm2.resId(), id(orderTerm2), now, now.plusMinutes(5))), new int[]{Statement.SUCCESS_NO_INFO});
        // (c) Conflicting order_no on rTerm2 with count=0 -> records ORDER_NUMBER_MISMATCH
        recovery.verifyBindBatchCounts(List.of(new ReservationRecovery.BindOp(rTerm2.resId(), id(newId()), now, now.plusMinutes(5))), new int[]{0});
        assertEquals("ORDER_NUMBER_MISMATCH", db.queryForObject(
                "SELECT reason FROM reservation_exception WHERE reservation_id=?", String.class, rTerm2.resId()));
        // (d) Truly unbound RESERVED row with EXECUTE_FAILED (-3) -> throws IllegalStateException
        var rUnbound = createReservation(6005L, "race-unb");
        assertThrows(IllegalStateException.class, () -> recovery.verifyBindBatchCounts(
                List.of(new ReservationRecovery.BindOp(rUnbound.resId(), id(newId()), now, now.plusMinutes(5))),
                new int[]{Statement.EXECUTE_FAILED}));

        // Verify anomalous RESERVED with NULL next_check_at is repaired by decoupled repairNullNextCheck() and then bound by scan():
        db.update("UPDATE campaign_reservation SET next_check_at=NULL WHERE reservation_id=?", rUnbound.resId());
        db.update("UPDATE campaign_reservation SET next_check_at='2099-01-01' WHERE reservation_id IN (?,?)", rEventFirst1.resId(), rTerm2.resId());
        String repairedOrder = newId();
        reset(orders);
        when(orders.lookup(rUnbound.purchaseNo(), rUnbound.userId()))
                .thenReturn(new OrderView(repairedOrder, "PENDING_PAYMENT", "NONE", futureExpire, 45, 20, Long.toString(rUnbound.resId())));
        recovery.repairNullNextCheck();
        recovery.scan();
        assertTrue(meters.get("lingcanvas.campaign.recovery.null_check.repaired").counter().count() >= 1.0);
        assertEquals(id(repairedOrder), db.queryForObject("SELECT order_no FROM campaign_reservation WHERE reservation_id=?", Long.class, rUnbound.resId()));
        assertNotNull(db.queryForObject("SELECT next_check_at FROM campaign_reservation WHERE reservation_id=?", LocalDateTime.class, rUnbound.resId()));
    }

    @Test
    void d03_f08_controllableClockPendingClosingOverdueBackoffAndMissedTerminalRecovery() {
        Instant t0 = Instant.parse("2026-01-01T00:00:00Z");
        Instant expireAt = t0.plus(Duration.ofMinutes(15));
        var clock = new MutableClock(t0.plusSeconds(3));
        var clockMeters = new SimpleMeterRegistry();
        var clockRecovery = new ReservationRecovery(db, tx, messages, orders, outcomes, lookups, clockMeters, budget, new CampaignRuntime(db), clock);

        try {
            var rMissedPaid = createReservation(7001L, "clk-paid");
            var rMissedClose = createReservation(7002L, "clk-close");
            var rOverduePending = createReservation(7003L, "clk-overdue");
            var rClosing = createReservation(7004L, "clk-closing");

            String oPaid = newId(), oClose = newId(), oOverdue = newId(), oClosing = newId();
            var states = new HashMap<String, String>();
            states.put(rMissedPaid.purchaseNo(), "PENDING_PAYMENT");
            states.put(rMissedClose.purchaseNo(), "PENDING_PAYMENT");
            states.put(rOverduePending.purchaseNo(), "PENDING_PAYMENT");
            states.put(rClosing.purchaseNo(), "PENDING_PAYMENT");

            var orderByPurchase = Map.of(
                    rMissedPaid.purchaseNo(), oPaid,
                    rMissedClose.purchaseNo(), oClose,
                    rOverduePending.purchaseNo(), oOverdue,
                    rClosing.purchaseNo(), oClosing);
            var resByPurchase = Map.of(
                    rMissedPaid.purchaseNo(), rMissedPaid,
                    rMissedClose.purchaseNo(), rMissedClose,
                    rOverduePending.purchaseNo(), rOverduePending,
                    rClosing.purchaseNo(), rClosing);

            // Place all 4 due at T0 + 3s, with create_by = T0 + 2m.
            db.update("UPDATE campaign_reservation SET create_by=?, next_check_at=? WHERE campaign_id=?",
                    LocalDateTime.ofInstant(t0.plusSeconds(120), ZoneOffset.UTC),
                    LocalDateTime.ofInstant(t0.plusSeconds(3), ZoneOffset.UTC), campaign);

            when(orders.lookupBatchV2(anyList())).thenAnswer(inv -> {
                @SuppressWarnings("unchecked")
                List<String> req = (List<String>) inv.getArgument(0);
                Map<String, BatchOrderItem> map = new LinkedHashMap<>();
                for (String p : req) {
                    var r = resByPurchase.get(p);
                    String st = states.get(p);
                    String fulfill = "PAID".equals(st) ? "GRANTED" : "NONE";
                    map.put(p, new BatchOrderItem(p, Long.toString(r.userId()), BatchOrderItem.FOUND,
                            new OrderView(orderByPurchase.get(p), st, fulfill, expireAt, 45, 20, Long.toString(r.resId()))));
                }
                return new CampaignOrders.BatchOrdersV2(map);
            });
            when(orders.lookup(anyString(), anyLong())).thenAnswer(inv -> {
                String p = inv.getArgument(0);
                var r = resByPurchase.get(p);
                String st = states.get(p);
                String fulfill = "PAID".equals(st) ? "GRANTED" : "NONE";
                return new OrderView(orderByPurchase.get(p), st, fulfill, expireAt, 45, 20, Long.toString(r.resId()));
            });

            // 1. First scan at T0 + 3s: binds all 4 and schedules ~5m ahead ([T0+5m03s, T0+5m18s)).
            clockRecovery.scan();
            for (var r : List.of(rMissedPaid, rMissedClose, rOverduePending, rClosing)) {
                LocalDateTime next = db.queryForObject("SELECT next_check_at FROM campaign_reservation WHERE reservation_id=?",
                        LocalDateTime.class, r.resId());
                Instant nextInst = next.toInstant(ZoneOffset.UTC);
                assertFalse(nextInst.isBefore(t0.plusSeconds(303)), "Expected >= T0+5m03s, got " + nextInst);
                assertTrue(nextInst.isBefore(t0.plusSeconds(318)), "Expected < T0+5m18s, got " + nextInst);
            }

            // 2. Simulate missed PAID on rMissedPaid and CLOSING on rClosing at T0 + 1m (no MQ events delivered!).
            states.put(rMissedPaid.purchaseNo(), "PAID");
            states.put(rClosing.purchaseNo(), "CLOSING");

            // At T0 + 4m59s, nothing is due yet -> zero additional RPCs!
            clock.set(t0.plusSeconds(299));
            double rpcsBefore = clockMeters.get("lingcanvas.campaign.recovery.rpc").tag("path", "batch_v2").tag("outcome", "ok").counter().count();
            clockRecovery.scan();
            assertEquals(rpcsBefore, clockMeters.get("lingcanvas.campaign.recovery.rpc").tag("path", "batch_v2").tag("outcome", "ok").counter().count());

            // 3. Advance to T0 + 5m20s:
            //    - rMissedPaid recovers SOLD with next_check_at=NULL (F08 missed PAID recovered!)
            //    - rClosing gets shorter review interval [now+30s, now+40s)!
            //    - rMissedClose & rOverduePending schedule another 5m ([T0+10m20s, T0+10m35s))
            clock.set(t0.plusSeconds(320));
            clockRecovery.scan();
            assertEquals("SOLD", db.queryForObject("SELECT status FROM campaign_reservation WHERE reservation_id=?", String.class, rMissedPaid.resId()));
            assertNull(db.queryForObject("SELECT next_check_at FROM campaign_reservation WHERE reservation_id=?", LocalDateTime.class, rMissedPaid.resId()));

            Instant closingNext = db.queryForObject("SELECT next_check_at FROM campaign_reservation WHERE reservation_id=?",
                    LocalDateTime.class, rClosing.resId()).toInstant(ZoneOffset.UTC);
            assertFalse(closingNext.isBefore(t0.plusSeconds(350)));
            assertTrue(closingNext.isBefore(t0.plusSeconds(360)));

            // 4. Advance to T0 + 10m40s (4m20s before expireAt):
            //    now + 5m = T0 + 15m40s > expireAt + 30s = T0 + 15m30s -> MUST choose earlier expireAt + 30s + jitter!
            clock.set(t0.plusSeconds(640));
            clockRecovery.scan();
            Instant closeNext = db.queryForObject("SELECT next_check_at FROM campaign_reservation WHERE reservation_id=?",
                    LocalDateTime.class, rMissedClose.resId()).toInstant(ZoneOffset.UTC);
            assertFalse(closeNext.isBefore(expireAt.plusSeconds(30)), "Expected >= expireAt+30s, got " + closeNext);
            assertTrue(closeNext.isBefore(expireAt.plusSeconds(45)), "Expected < expireAt+45s, got " + closeNext);

            // 5. Order closes naturally at expireAt (T0+15m), OrderClosed event dropped!
            //    Advance to expireAt + 46s (T0 + 15m46s):
            //    - rMissedClose sees CLOSED -> RELEASED, stock restored, next_check_at=NULL (F08 missed CLOSED recovered!)
            //    - rOverduePending is STILL PENDING_PAYMENT past expireAt + 30s -> overdue bounded backoff (30s) + overdue warn!
            states.put(rMissedClose.purchaseNo(), "CLOSED");
            int availBeforeRelease = db.queryForObject("SELECT available FROM campaign WHERE campaign_id=?", Integer.class, campaign);
            clock.set(expireAt.plusSeconds(46));
            clockRecovery.scan();
            assertEquals("RELEASED", db.queryForObject("SELECT status FROM campaign_reservation WHERE reservation_id=?", String.class, rMissedClose.resId()));
            assertNull(db.queryForObject("SELECT next_check_at FROM campaign_reservation WHERE reservation_id=?", LocalDateTime.class, rMissedClose.resId()));
            assertEquals(availBeforeRelease + 1, db.queryForObject("SELECT available FROM campaign WHERE campaign_id=?", Integer.class, campaign));

            assertTrue(clockMeters.get("lingcanvas.campaign.recovery.overdue.warn").tag("status", "PENDING_PAYMENT").counter().count() >= 1.0);
            Instant overdueNext1 = db.queryForObject("SELECT next_check_at FROM campaign_reservation WHERE reservation_id=?",
                    LocalDateTime.class, rOverduePending.resId()).toInstant(ZoneOffset.UTC);
            // 16s overdue (< 60s) -> 30s + jitter(0..15s)
            assertFalse(overdueNext1.isBefore(expireAt.plusSeconds(76)));
            assertTrue(overdueNext1.isBefore(expireAt.plusSeconds(91)));

            // 6. Verify bounded backoff cap at far overdue (expireAt + 15m): PENDING_PAYMENT capped at 300s + jitter, CLOSING capped at 120s + jitter!
            Instant farOverdue = expireAt.plus(Duration.ofMinutes(15));
            clock.set(farOverdue);
            clockRecovery.scan();
            Instant overduePendingFar = db.queryForObject("SELECT next_check_at FROM campaign_reservation WHERE reservation_id=?",
                    LocalDateTime.class, rOverduePending.resId()).toInstant(ZoneOffset.UTC);
            assertFalse(overduePendingFar.isBefore(farOverdue.plusSeconds(300)));
            assertTrue(overduePendingFar.isBefore(farOverdue.plusSeconds(315)));

            Instant overdueClosingFar = db.queryForObject("SELECT next_check_at FROM campaign_reservation WHERE reservation_id=?",
                    LocalDateTime.class, rClosing.resId()).toInstant(ZoneOffset.UTC);
            assertFalse(overdueClosingFar.isBefore(farOverdue.plusSeconds(120)));
            assertTrue(overdueClosingFar.isBefore(farOverdue.plusSeconds(130)));
            assertTrue(clockMeters.get("lingcanvas.campaign.recovery.overdue.warn").tag("status", "CLOSING").counter().count() >= 1.0);

            // Finally rClosing becomes CLOSED -> next scan releases and stops reviewing.
            states.put(rClosing.purchaseNo(), "CLOSED");
            clock.set(farOverdue.plusSeconds(135));
            clockRecovery.scan();
            assertEquals("RELEASED", db.queryForObject("SELECT status FROM campaign_reservation WHERE reservation_id=?", String.class, rClosing.resId()));
            assertNull(db.queryForObject("SELECT next_check_at FROM campaign_reservation WHERE reservation_id=?", LocalDateTime.class, rClosing.resId()));
        } finally {
            clockMeters.close();
        }
    }

    @Test
    void patch07_decoupledRecoveryStatsSkipImmediatelyWhenTerminalBudgetIsBusy() throws Exception {
        // Use a single-permit TERMINAL budget (pool=5) so holding 1 TERMINAL permit saturates background stats immediately.
        var tightMeters = new SimpleMeterRegistry();
        var tightBudget = new CampaignDbBudget(tightMeters, 5, 1, 1, 50);
        var tightRecovery = new ReservationRecovery(db, tx, messages, orders, outcomes, lookups, tightMeters, tightBudget, new CampaignRuntime(db));
        var acquired = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var holder = new Thread(() -> tightBudget.terminal(() -> {
            acquired.countDown();
            try { release.await(5, java.util.concurrent.TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
        }));
        holder.start();
        try {
            assertTrue(acquired.await(2, java.util.concurrent.TimeUnit.SECONDS));
            long start = System.nanoTime();
            tightRecovery.sampleOldestOverdue();
            tightRecovery.sampleStockCounts();
            tightRecovery.repairNullNextCheck();
            long elapsedMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertTrue(elapsedMs < 500, "Busy-skip stats tasks must return immediately without waiting, elapsedMs=" + elapsedMs);
            assertEquals(1.0, tightMeters.get("lingcanvas.campaign.recovery.stats.skipped").tag("task", "oldest_overdue").counter().count());
            assertEquals(1.0, tightMeters.get("lingcanvas.campaign.recovery.stats.skipped").tag("task", "stock_counts").counter().count());
            assertEquals(1.0, tightMeters.get("lingcanvas.campaign.recovery.stats.skipped").tag("task", "null_repair").counter().count());
        } finally {
            release.countDown();
            holder.join(2_000);
            tightMeters.close();
        }
    }
}
