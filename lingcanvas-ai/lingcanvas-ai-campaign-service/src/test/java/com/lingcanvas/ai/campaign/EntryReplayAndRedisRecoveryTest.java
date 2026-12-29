package com.lingcanvas.ai.campaign;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lingcanvas.ai.outbox.CampaignOutboxFixture;
import com.lingcanvas.ai.outbox.LocalEvents;
import com.lingcanvas.ai.trade.TradeMessages;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import static com.lingcanvas.ai.trade.Trade.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * Stage C (C01, C02) & Fault Scenarios F06, F07 verification on real MySQL 8.0 + real Redis.
 * Covers:
 * - C01: Open-state REDIS_MQ fresh-key SOLD_OUT / BUSY / queueFull produce ZERO extra replay SQL;
 *        same-key coalescing on verifyAfterRollback; uncommitted temp hold returns 503 (never final 409);
 *        cross-campaign same-key conflict reclaims extra hold; lookup still resolves original purchase.
 * - C02/F06: Persistent release retains requests[user:request] + persistent=true (replays even after cache expiry & sellout);
 *            orphan ABORTED release removes its request mapping (allows same-key retry) and cannot masquerade as persistent;
 *            late projection never deletes new binding; duplicate release increments stock once; legacy format compatible;
 *            Redis memory footprint gauges recorded.
 * - C02/F07: Activity Redis data loss pauses campaign with protective 503; rebuild restores RESERVED + SOLD only,
 *            blocks old-epoch writes, reconciles ledger, and keeps historical released purchases queryable/verifiable.
 */
@EnabledIfEnvironmentVariable(named = "AI_CREATION_TEST_PORT", matches = "[0-9]+")
@EnabledIfEnvironmentVariable(named = "AI_CAMPAIGN_TEST_REDIS_PORT", matches = "[0-9]+")
class EntryReplayAndRedisRecoveryTest {
    private final long campaignA = id(newId());
    private final long campaignB = id(newId());
    private final long product = id(newId());
    private final long user = id(newId());
    private final String env = "stagec-" + UUID.randomUUID().toString().replace("-", "");
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private HikariDataSource source;
    private LettuceConnectionFactory redisConn;
    private StringRedisTemplate redisTemplate;
    private JdbcTemplate db;
    private TransactionTemplate tx;
    private ObjectMapper json;
    private CampaignDbBudget budget;
    private CampaignPressure pressure;
    private CampaignRuntime runtime;
    private CampaignQueueRedis redis;
    private CampaignQueueTasks tasks;
    private CampaignQueue queue;
    private CampaignQueueWarmup warmup;
    private CampaignQueueMaintenance maintenance;
    private CampaignStockAudit stockAudit;
    private LocalEvents events;
    private CampaignReservations reservations;
    private CampaignConfirmation confirmation;
    private ReservationEvents reservationEvents;
    private PurchaseController purchases;
    private CampaignOrders orders;
    private PurchaseController.Purchase quoteA;
    private PurchaseController.Purchase quoteB;

    @BeforeEach
    void setUp() {
        var pool = new HikariConfig();
        pool.setJdbcUrl("jdbc:mysql://127.0.0.1:" + System.getenv("AI_CREATION_TEST_PORT")
                + "/ai_campaign_db?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&allowPublicKeyRetrieval=true&useSSL=false");
        pool.setUsername("task_test");
        pool.setPassword(System.getenv("AI_CREATION_TEST_PASSWORD"));
        pool.setMaximumPoolSize(16);
        source = new HikariDataSource(pool);
        db = new JdbcTemplate(source);
        tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        redisConn = new LettuceConnectionFactory("127.0.0.1",
                Integer.parseInt(System.getenv("AI_CAMPAIGN_TEST_REDIS_PORT")));
        redisConn.afterPropertiesSet();
        redisTemplate = new StringRedisTemplate(redisConn);
        json = new ObjectMapper().findAndRegisterModules();

        budget = new CampaignDbBudget(meters, 16, 2, 2, 500);
        pressure = new CampaignPressure(db, budget, meters, tx, 2_000, 1);
        runtime = new CampaignRuntime(db, meters, 500, 30, pressure);
        redis = new CampaignQueueRedis(redisTemplate, meters, env, 50, 100, 10_000);
        tasks = new CampaignQueueTasks(db, tx, budget, redis, runtime, meters,
                mock(org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler.class), 2, 32, 8);
        queue = new CampaignQueue(db, redis, tasks, "local", true);
        warmup = new CampaignQueueWarmup(db, tx, budget, runtime, queue, redis, "test-ops");
        maintenance = new CampaignQueueMaintenance(db, tx, json, runtime, redis, tasks, budget, 64, 8);
        stockAudit = new CampaignStockAudit(db, budget, tx);
        events = CampaignOutboxFixture.create(db, json, tx);
        var messages = new TradeMessages(null, events, json, meters);
        reservations = new CampaignReservations(db);
        confirmation = new CampaignConfirmation(db, tx, messages, runtime, reservations, tasks, budget, meters, 1, 200);
        reservationEvents = new ReservationEvents(db, messages, budget, runtime, reservations, tasks);
        orders = mock(CampaignOrders.class);
        purchases = newController(meters);

        db.update("INSERT INTO credit_package(package_id,price_fen,credits,status) VALUES (?,100,20,'ACTIVE')", product);
        insertOpenCampaign(campaignA, 2);
        insertOpenCampaign(campaignB, 2);
        quoteA = new PurchaseController.Purchase("SECKILL", Long.toString(product), Long.toString(campaignA), 1L, 45L);
        quoteB = new PurchaseController.Purchase("SECKILL", Long.toString(product), Long.toString(campaignB), 1L, 45L);
    }

    private void insertOpenCampaign(long cid, int stock) {
        db.update("""
                INSERT INTO campaign(campaign_id,package_id,package_version,start_at,end_at,status,price_fen,total,available)
                VALUES (?,?,1,UTC_TIMESTAMP(3)-INTERVAL 1 MINUTE,UTC_TIMESTAMP(3)+INTERVAL 10 MINUTE,'ACTIVE',45,?,?)
                """, cid, product, stock, stock);
        warmup.warmDefaults();
        assertTrue(runtime.read(cid).open());
    }

    private PurchaseController newController(SimpleMeterRegistry m) {
        return new PurchaseController(db, tx, events, json, orders, reservations, mock(CampaignAdmission.class),
                new PurchaseReplay(db, m, budget, 500, 300, 1), m, budget, runtime, queue);
    }

    private String redisKey(long cid, long epoch, String suffix) {
        return "lc:" + env + ":flash:v1:{" + cid + "}:e:" + epoch + ":" + suffix;
    }

    @AfterEach
    void tearDown() {
        try {
            if (db != null) {
                for (long cid : List.of(campaignA, campaignB)) {
                    db.update("DELETE FROM campaign_confirmation_exception WHERE campaign_id=?", cid);
                    db.update("DELETE FROM campaign_projection_task WHERE campaign_id=?", cid);
                    db.update("DELETE FROM campaign_rebuild_attempt WHERE campaign_id=?", cid);
                    db.update("DELETE FROM campaign_rebuild WHERE campaign_id=?", cid);
                    db.update("DELETE FROM campaign_queue_bucket WHERE campaign_id=?", cid);
                    db.update("DELETE FROM campaign_admission_control WHERE campaign_id=?", cid);
                    db.update("DELETE FROM campaign_queue_count_audit WHERE campaign_id=?", cid);
                    db.update("DELETE FROM campaign_hold_guard WHERE campaign_id=?", cid);
                    db.update("DELETE FROM campaign_intent WHERE campaign_id=?", cid);
                    db.update("DELETE FROM campaign_stock_flow WHERE campaign_id=?", cid);
                    db.update("DELETE e FROM reservation_exception e JOIN campaign_reservation r USING(reservation_id) WHERE r.campaign_id=?", cid);
                    db.update("DELETE FROM campaign_reservation WHERE campaign_id=?", cid);
                    db.update("DELETE FROM campaign_user_quota WHERE campaign_id=?", cid);
                }
                db.update("DELETE c FROM consumed_event c JOIN outbox_event e ON e.event_id=c.event_id JOIN purchase_request p ON e.biz_id=CAST(p.purchase_no AS CHAR) WHERE p.package_id=?", product);
                db.update("DELETE e FROM outbox_event e JOIN purchase_request p ON e.biz_id=CAST(p.purchase_no AS CHAR) WHERE p.package_id=?", product);
                db.update("DELETE FROM purchase_request WHERE package_id=?", product);
                db.update("DELETE FROM campaign WHERE package_id=?", product);
                db.update("DELETE FROM campaign_runtime WHERE campaign_id IN (?,?)", campaignA, campaignB);
                db.update("DELETE FROM credit_package WHERE package_id=?", product);
            }
        } finally {
            if (source != null) source.close();
            if (redisTemplate != null) {
                var keys = redisTemplate.keys("lc:" + env + ":*");
                if (keys != null && !keys.isEmpty()) redisTemplate.delete(keys);
            }
            if (redisConn != null) redisConn.destroy();
            meters.close();
        }
    }

    @Test
    void c01_openRedisFreshKeyBusySoldOutAndQueueFullAddZeroIdempotencySqlAndVerifyCoalescesSameKey() throws Exception {
        // Fill stock of campaignA (2 units) with 2 distinct users.
        purchases.submit(user, "fill-1", quoteA);
        purchases.submit(user + 1, "fill-2", quoteA);

        // Fresh controller with clean meters to assert ZERO replay SQL on ordinary open-state rejections!
        var m = new SimpleMeterRegistry();
        try {
            var ctrl = newController(m);
            // 1. Fresh-key SOLD_OUT -> ZERO cold or verify replay SQL!
            assertEquals("CAMPAIGN_SOLD_OUT", assertThrows(ResponseStatusException.class,
                    () -> ctrl.submit(user + 2, "fresh-sold-out", quoteA)).getReason());
            assertNull(m.find("ai.campaign.replay.query").tag("phase", "cold").timer());
            assertNull(m.find("ai.campaign.replay.query").tag("phase", "verify").timer());

            // 2. Fresh-key queueFull BEFORE Lua -> 429 CAMPAIGN_BUSY with ZERO replay SQL, while existing key still queryable!
            var routeA = runtime.read(campaignA);
            db.update("UPDATE campaign_admission_control SET queued=2000 WHERE campaign_id=? AND epoch=?", campaignA, routeA.epoch());
            runtime.invalidateAfterCommit(campaignA);
            assertEquals("CAMPAIGN_BUSY", assertThrows(ResponseStatusException.class,
                    () -> ctrl.submit(user + 3, "fresh-qfull", quoteA)).getReason());
            assertNull(m.find("ai.campaign.replay.query").tag("phase", "cold").timer());
            assertNull(m.find("ai.campaign.replay.query").tag("phase", "verify").timer());
            // Existing accepted purchase remains directly queryable via GET /api/purchases/{requestId}.
            assertEquals("QUEUED", ctrl.lookup(user, "fill-1").orderStatus());
            assertEquals(1.0, m.get("ai.campaign.lookup.requests").tag("source", "primary").counter().count());
            db.update("UPDATE campaign_admission_control SET queued=2 WHERE campaign_id=? AND epoch=?", campaignA, routeA.epoch());
            runtime.invalidateAfterCommit(campaignA);

            // 3. Fresh-key Lua token BUSY -> ZERO replay SQL!
            var tightRedis = new CampaignQueueRedis(redisTemplate, m, env, 1, 1, 10_000);
            String gateKey = "lc:" + env + ":flash:v1:{" + campaignB + "}:gate";
            redisTemplate.opsForHash().put(gateKey, "tokens", "0");
            redisTemplate.opsForHash().put(gateKey, "time", Long.toString(System.currentTimeMillis() + 60_000));
            var tightCtrl = new PurchaseController(db, tx, events, json, orders, reservations, mock(CampaignAdmission.class),
                    new PurchaseReplay(db, m, budget, 500, 300, 1), m, budget, runtime,
                    new CampaignQueue(db, tightRedis, tasks, "local", true));
            assertEquals("CAMPAIGN_BUSY", assertThrows(ResponseStatusException.class,
                    () -> tightCtrl.submit(user + 4, "fresh-lua-busy", quoteB)).getReason());
            assertNull(m.find("ai.campaign.replay.query").tag("phase", "cold").timer());
            assertNull(m.find("ai.campaign.replay.query").tag("phase", "verify").timer());
            redisTemplate.delete(gateKey);

            // 4. Same-key coalescing on verifyAfterRollback: 2 concurrent verifiers share 1 primary read!
            var queryCount = new AtomicInteger();
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var slowDb = new JdbcTemplate(source) {
                @Override
                public <T> List<T> query(String sql, org.springframework.jdbc.core.PreparedStatementSetter pss,
                                         org.springframework.jdbc.core.RowMapper<T> rowMapper) {
                    if (sql.contains("FROM purchase_request WHERE user_id=? AND request_id=?")) {
                        queryCount.incrementAndGet();
                        entered.countDown();
                        try { assertTrue(release.await(5, TimeUnit.SECONDS)); }
                        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                    }
                    return super.query(sql, pss, rowMapper);
                }
            };
            var coalescingReplay = new PurchaseReplay(slowDb, m, 2, 500, 5_000, 3);
            var pool = Executors.newFixedThreadPool(2);
            try {
                var key = new PurchaseReplay.Key(user, "fill-1");
                var f1 = pool.submit(() -> coalescingReplay.verifyAfterRollback(key));
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                var f2 = pool.submit(() -> coalescingReplay.verifyAfterRollback(key));
                Thread.sleep(60);
                release.countDown();
                var r1 = f1.get(5, TimeUnit.SECONDS);
                var r2 = f2.get(5, TimeUnit.SECONDS);
                assertTrue(r1.isPresent() && r2.isPresent());
                assertEquals(r1.get().number(), r2.get().number());
                assertEquals(1, queryCount.get(), "Concurrent same-key verifyAfterRollback calls must coalesce to 1 DB query");
                assertEquals(1.0, m.get("ai.campaign.replay.coalesced").tag("phase", "verify").counter().count());
            } finally {
                release.countDown();
                pool.shutdownNow();
            }
        } finally {
            m.close();
        }
    }

    @Test
    void c01_c02_f06_persistentReleaseRetainsReplayHintWhileOrphanAllowsSameKeyRetryAndCrossCampaignReclaimsExtraHold() throws Exception {
        var routeA = runtime.read(campaignA);
        var routeB = runtime.read(campaignB);

        // 1. Uncommitted temp hold (Lua CREATED, T1 not committed): retrying with DIFFERENT payload hits Lua CONFLICT,
        //    but primary has no committed record -> MUST return 503 PURCHASE_RESULT_UNKNOWN (NEVER final 409 CONFLICT!).
        var tempHold = new CampaignQueueRedis.Hold(newId(), newId());
        var tempKey = new PurchaseReplay.Key(user + 50, "temp-uncommitted");
        assertEquals(CampaignQueueRedis.Result.CREATED,
                redis.reserve(routeA, tempKey, new byte[32], tempHold, quoteA));
        var diffQuoteA = new PurchaseController.Purchase("SECKILL", Long.toString(product), Long.toString(campaignA), 1L, 46L);
        var tempErr = assertThrows(ResponseStatusException.class,
                () -> purchases.submit(user + 50, "temp-uncommitted", diffQuoteA));
        assertEquals(503, tempErr.getStatusCode().value());
        assertEquals("PURCHASE_RESULT_UNKNOWN", tempErr.getReason());
        // Orphan reclaim (ABORTED) frees stock AND clears requests[user:temp-uncommitted] so same key CAN retry!
        tasks.recover(routeA, id(tempHold.reservation()));
        assertEquals("2", redisTemplate.opsForValue().get(redisKey(campaignA, routeA.epoch(), "stock")));
        assertNull(redisTemplate.opsForHash().get(redisKey(campaignA, routeA.epoch(), "requests"),
                (user + 50) + ":temp-uncommitted"));
        var retriedOrphan = purchases.submit(user + 50, "temp-uncommitted", quoteA);
        assertNotNull(retriedOrphan.purchaseNo());
        assertEquals("1", redisTemplate.opsForValue().get(redisKey(campaignA, routeA.epoch(), "stock")));

        // 2. Durable purchase P1 -> T2 QUEUE_EXPIRED (persistent release!) -> retains requests[user:req-persist] & persistent=true!
        var p1 = purchases.submit(user, "req-persist", quoteA);
        long res1 = db.queryForObject("SELECT reservation_id FROM campaign_intent WHERE purchase_no=?", Long.class, id(p1.purchaseNo()));
        db.update("""
                UPDATE campaign_intent
                   SET accepted_at=UTC_TIMESTAMP(3)-INTERVAL 40 SECOND,
                       confirm_by=UTC_TIMESTAMP(3)-INTERVAL 5 SECOND,
                       next_check_at='2000-01-01'
                 WHERE reservation_id=?
                """, res1);
        maintenance.scan();
        tasks.drain();

        // Stock restored once, user binding cleared, requests[user:req-persist] RETAINED, health STILL OK!
        assertEquals("1", redisTemplate.opsForValue().get(redisKey(campaignA, routeA.epoch(), "stock")));
        assertNull(redisTemplate.opsForHash().get(redisKey(campaignA, routeA.epoch(), "users"), Long.toString(user)));
        assertEquals(Long.toString(res1),
                redisTemplate.opsForHash().get(redisKey(campaignA, routeA.epoch(), "requests"), user + ":req-persist"));
        var holdJson = json.readTree((String) redisTemplate.opsForHash().get(
                redisKey(campaignA, routeA.epoch(), "holds"), Long.toString(res1)));
        assertEquals("RELEASED", holdJson.get("state").textValue());
        assertTrue(holdJson.get("releaseApplied").booleanValue());
        assertTrue(holdJson.get("persistent").booleanValue());
        assertEquals(CampaignQueueRedis.Result.OK, redis.health(routeA));

        // Duplicate persistent release projection is idempotent (no second INCR); orphan projection against persistent is refused!
        assertEquals(CampaignQueueRedis.Result.OK,
                redis.apply(routeA, new CampaignQueueRedis.Projection(res1, "RELEASED", id(p1.purchaseNo()), user)));
        assertEquals("1", redisTemplate.opsForValue().get(redisKey(campaignA, routeA.epoch(), "stock")));
        assertEquals(CampaignQueueRedis.Result.OWNER_MISMATCH,
                redis.apply(routeA, new CampaignQueueRedis.Projection(res1, "RELEASED", null, null)));

        // Record Redis memory footprint gauges via decoupled sampleRedisFootprints() (findOrphans() is business-only).
        maintenance.findOrphans();
        maintenance.sampleRedisFootprints();
        assertTrue(meters.get("ai.campaign.redis.released.mappings.max").gauge().value() >= 1.0);
        assertTrue(meters.get("ai.campaign.redis.requests.max").gauge().value() >= 2.0);

        // 3. Sell out remaining unit of campaignA with another user, then clear local cache (brand-new controller!):
        //    Re-submitting old key "req-persist" hits retained Redis mapping BEFORE SOLD_OUT -> returns original P1 / 409 CONFLICT!
        purchases.submit(user + 60, "sellout-last", quoteA);
        assertEquals("0", redisTemplate.opsForValue().get(redisKey(campaignA, routeA.epoch(), "stock")));
        var coldInstance = newController(meters);
        assertEquals(p1.purchaseNo(), coldInstance.submit(user, "req-persist", quoteA).purchaseNo(),
                "Persistent release mapping must replay original purchaseNo even after cache expiry and campaign sellout");
        assertEquals("IDEMPOTENCY_CONFLICT", assertThrows(ResponseStatusException.class,
                () -> coldInstance.submit(user, "req-persist", diffQuoteA)).getReason());

        // 4. Cross-campaign same key: submitting user's "req-persist" against campaignB hits T1 unique key,
        //    reclaims campaignB's extra Redis hold, and returns 409 IDEMPOTENCY_CONFLICT (different campaignId in payload)!
        assertEquals("IDEMPOTENCY_CONFLICT", assertThrows(ResponseStatusException.class,
                () -> coldInstance.submit(user, "req-persist", quoteB)).getReason());
        assertEquals("2", redisTemplate.opsForValue().get(redisKey(campaignB, routeB.epoch(), "stock")),
                "Cross-campaign unique-key conflict must reclaim campaignB's temporary Redis hold");

        // 5. Repurchase with a NEW key on campaignB, plus verify late projection of old release never deletes new binding!
        var pB1 = purchases.submit(user, "rebuy-1", quoteB);
        long resB1 = db.queryForObject("SELECT reservation_id FROM campaign_intent WHERE purchase_no=?", Long.class, id(pB1.purchaseNo()));
        db.update("UPDATE campaign_intent SET accepted_at=UTC_TIMESTAMP(3)-INTERVAL 40 SECOND, confirm_by=UTC_TIMESTAMP(3)-INTERVAL 5 SECOND, next_check_at='2000-01-01' WHERE reservation_id=?", resB1);
        maintenance.scan();
        tasks.drain();
        var pB2 = purchases.submit(user, "rebuy-2", quoteB);
        long resB2 = db.queryForObject("SELECT reservation_id FROM campaign_intent WHERE purchase_no=?", Long.class, id(pB2.purchaseNo()));
        assertEquals(Long.toString(resB2), redisTemplate.opsForHash().get(redisKey(campaignB, routeB.epoch(), "users"), Long.toString(user)));
        // Late duplicate projection of resB1 must return OK and MUST NOT delete resB2's user or request binding!
        assertEquals(CampaignQueueRedis.Result.OK,
                redis.apply(routeB, new CampaignQueueRedis.Projection(resB1, "RELEASED", id(pB1.purchaseNo()), user)));
        assertEquals(Long.toString(resB2), redisTemplate.opsForHash().get(redisKey(campaignB, routeB.epoch(), "users"), Long.toString(user)));
        assertEquals(Long.toString(resB2), redisTemplate.opsForHash().get(redisKey(campaignB, routeB.epoch(), "requests"), user + ":rebuy-2"));

        // 6. Legacy compatibility: old-format RELEASED hold (no persistent field, request deleted) stays idempotent in result.lua;
        //    and an orphan hold illegally left in requests[] is rejected with NOT_READY by reserve.lua!
        String holdsKeyB = redisKey(campaignB, routeB.epoch(), "holds");
        String reqsKeyB = redisKey(campaignB, routeB.epoch(), "requests");
        var legacyRes = newId();
        var legacyPurchase = newId();
        String legacyHold = "{\"user\":\"" + (user + 88) + "\",\"request\":\"legacy-key\",\"hash\":\"00\",\"purchase\":\"" + legacyPurchase + "\",\"state\":\"RELEASED\",\"version\":1,\"releaseApplied\":true}";
        redisTemplate.opsForHash().put(holdsKeyB, legacyRes, legacyHold);
        assertEquals(CampaignQueueRedis.Result.OK,
                redis.apply(routeB, new CampaignQueueRedis.Projection(id(legacyRes), "RELEASED", id(legacyPurchase), user + 88)));
        // Simulate corrupt orphan still lingering in requests[] (persistent=false) -> reserve.lua MUST return NOT_READY!
        String orphanHold = "{\"user\":\"" + (user + 89) + "\",\"request\":\"bad-orphan\",\"hash\":\"00\",\"purchase\":\"" + newId() + "\",\"state\":\"RELEASED\",\"version\":1,\"releaseApplied\":true,\"persistent\":false}";
        String badOrphanRes = newId();
        redisTemplate.opsForHash().put(holdsKeyB, badOrphanRes, orphanHold);
        redisTemplate.opsForHash().put(reqsKeyB, (user + 89) + ":bad-orphan", badOrphanRes);
        assertEquals(CampaignQueueRedis.Result.NOT_READY,
                redis.reserve(routeB, new PurchaseReplay.Key(user + 89, "bad-orphan"), new byte[32],
                        new CampaignQueueRedis.Hold(newId(), newId()), quoteB));
    }

    @Test
    void c02_f07_redisDataLossPausesRebuildRestoresOnlyActiveHoldsAndPreservesHistoricalLookup() throws Exception {
        db.update("UPDATE campaign SET total=3, available=3 WHERE campaign_id=?", campaignA);
        // Re-seed Redis stock to match 3 for clean setup on campaignA? Better: create a dedicated campaignC with total=3!
        long campaignC = id(newId());
        var quoteC = new PurchaseController.Purchase("SECKILL", Long.toString(product), Long.toString(campaignC), 1L, 45L);
        try {
            insertOpenCampaign(campaignC, 3);
            var route0 = runtime.read(campaignC);

            // Create 3 purchases: u1=SOLD, u2=RESERVED(CONFIRMED), u3=RELEASED(QUEUE_EXPIRED).
            var p1 = purchases.submit(user + 101, "f07-sold", quoteC);
            var p2 = purchases.submit(user + 102, "f07-reserved", quoteC);
            var p3 = purchases.submit(user + 103, "f07-released", quoteC);
            long res1 = db.queryForObject("SELECT reservation_id FROM campaign_intent WHERE purchase_no=?", Long.class, id(p1.purchaseNo()));
            long res2 = db.queryForObject("SELECT reservation_id FROM campaign_intent WHERE purchase_no=?", Long.class, id(p2.purchaseNo()));
            long res3 = db.queryForObject("SELECT reservation_id FROM campaign_intent WHERE purchase_no=?", Long.class, id(p3.purchaseNo()));

            // Confirm p1 & p2; expire p3.
            tx.executeWithoutResult(s -> confirmation.confirm(new CampaignConfirm(p1.purchaseNo(), Long.toString(res1), Long.toString(campaignC), Long.toString(route0.epoch())), "t1"));
            tx.executeWithoutResult(s -> confirmation.confirm(new CampaignConfirm(p2.purchaseNo(), Long.toString(res2), Long.toString(campaignC), Long.toString(route0.epoch())), "t2"));
            tx.executeWithoutResult(s -> reservationEvents.observe(new ReservationEvents.Evidence(res1, id(newId()), id(p1.purchaseNo()), user + 101, 20L, 45L, true)));
            db.update("UPDATE campaign_intent SET accepted_at=UTC_TIMESTAMP(3)-INTERVAL 40 SECOND, confirm_by=UTC_TIMESTAMP(3)-INTERVAL 5 SECOND, next_check_at='2000-01-01' WHERE reservation_id=?", res3);
            maintenance.scan();
            tasks.drain();

            // Simulate complete activity Redis data loss (e.g., Redis restart without persistence / key wipe)!
            var lostKeys = redisTemplate.keys("lc:" + env + ":flash:v1:{" + campaignC + "}:*");
            assertNotNull(lostKeys);
            redisTemplate.delete(lostKeys);

            // 1. Health check detects loss -> maintenance pauses campaign -> new purchase gets protective 503!
            assertNotEquals(CampaignQueueRedis.Result.OK, redis.health(route0));
            maintenance.findOrphans();
            assertEquals("PAUSED", runtime.read(campaignC).state());
            runtime.invalidateAfterCommit(campaignC);
            assertEquals("CAMPAIGN_ADMISSION_UNAVAILABLE", assertThrows(ResponseStatusException.class,
                    () -> purchases.submit(user + 104, "f07-during-loss", quoteC)).getReason());

            // 2. Rebuild restores ONLY RESERVED + SOLD (2 holds, available=1), publishes new epoch OPEN!
            var rebuild = new CampaignRebuild(db, tx, budget, runtime, redis, stockAudit, orders, meters, 30, 8);
            var before = rebuild.status(campaignC);
            rebuild.request(campaignC, route0.epoch(), Long.parseLong(before.version()), "ops-f07", "Recover Redis wipe", true);
            rebuild.scan();

            var after = rebuild.status(campaignC);
            assertEquals("OPEN", after.state());
            long newEpoch = Long.parseLong(after.epoch());
            assertNotEquals(route0.epoch(), newEpoch);
            var newRoute = runtime.read(campaignC);
            assertEquals(CampaignQueueRedis.Result.OK, redis.health(newRoute));
            assertEquals("1", redisTemplate.opsForValue().get(redisKey(campaignC, newEpoch, "stock")));
            // Rebuild boundary: ONLY RESERVED + SOLD (2 active holds) are loaded into new epoch!
            assertEquals(3L, redisTemplate.opsForHash().size(redisKey(campaignC, newEpoch, "users")));    // _ + 2
            assertEquals(3L, redisTemplate.opsForHash().size(redisKey(campaignC, newEpoch, "requests"))); // _ + 2
            assertEquals(3L, redisTemplate.opsForHash().size(redisKey(campaignC, newEpoch, "holds")));    // _ + 2

            // 3. Old-epoch write is rejected by publish-fence / epoch mismatch!
            assertEquals(CampaignQueueRedis.Result.NOT_READY,
                    redis.reserve(route0, new PurchaseReplay.Key(user + 105, "old-epoch"), new byte[32],
                            new CampaignQueueRedis.Hold(newId(), newId()), quoteC));

            // 4. Historical released purchase p3 is STILL queryable via GET /api/purchases/{requestId},
            //    and retrying its key on a cold instance falls back to T1 unique key -> reclaims extra hold & returns original p3!
            var coldAfterRebuild = newController(meters);
            var p3Status = coldAfterRebuild.lookup(user + 103, "f07-released");
            assertEquals(p3.purchaseNo(), p3Status.purchaseNo());
            assertEquals("REJECTED", p3Status.orderStatus());
            assertEquals("QUEUE_EXPIRED", p3Status.rejectionCode());

            assertEquals(p3.purchaseNo(), coldAfterRebuild.submit(user + 103, "f07-released", quoteC).purchaseNo());
            assertEquals("1", redisTemplate.opsForValue().get(redisKey(campaignC, newEpoch, "stock")),
                    "T1 unique-key replay after rebuild must reclaim the extra temporary Redis hold");
        } finally {
            db.update("DELETE FROM campaign_projection_task WHERE campaign_id=?", campaignC);
            db.update("DELETE FROM campaign_rebuild_attempt WHERE campaign_id=?", campaignC);
            db.update("DELETE FROM campaign_rebuild WHERE campaign_id=?", campaignC);
            db.update("DELETE FROM campaign_queue_bucket WHERE campaign_id=?", campaignC);
            db.update("DELETE FROM campaign_admission_control WHERE campaign_id=?", campaignC);
            db.update("DELETE FROM campaign_queue_count_audit WHERE campaign_id=?", campaignC);
            db.update("DELETE FROM campaign_hold_guard WHERE campaign_id=?", campaignC);
            db.update("DELETE FROM campaign_intent WHERE campaign_id=?", campaignC);
            db.update("DELETE FROM campaign_stock_flow WHERE campaign_id=?", campaignC);
            db.update("DELETE FROM campaign_reservation WHERE campaign_id=?", campaignC);
            db.update("DELETE FROM campaign_user_quota WHERE campaign_id=?", campaignC);
            db.update("DELETE FROM campaign WHERE campaign_id=?", campaignC);
            db.update("DELETE FROM campaign_runtime WHERE campaign_id=?", campaignC);
        }
    }
}
