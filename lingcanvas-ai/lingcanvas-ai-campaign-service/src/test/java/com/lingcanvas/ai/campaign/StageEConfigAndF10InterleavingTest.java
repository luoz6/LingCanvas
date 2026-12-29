package com.lingcanvas.ai.campaign;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lingcanvas.ai.outbox.CampaignOutboxFixture;
import com.lingcanvas.ai.trade.ReconciliationReservations;
import com.lingcanvas.ai.trade.TradeMessages;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import static com.lingcanvas.ai.trade.Trade.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@EnabledIfEnvironmentVariable(named = "AI_CREATION_TEST_PORT", matches = "[0-9]+")
@EnabledIfEnvironmentVariable(named = "AI_CAMPAIGN_TEST_REDIS_PORT", matches = "[0-9]+")
class StageEConfigAndF10InterleavingTest {
    private final long product = id(newId());
    private final long campaignA = id(newId()); // REDIS_MQ
    private final long campaignB = id(newId()); // MYSQL
    private final CampaignAdmission admission = mock(CampaignAdmission.class);
    private final CampaignOrders orders = mock(CampaignOrders.class);

    private HikariDataSource dataSource;
    private LettuceConnectionFactory redisFactory;
    private StringRedisTemplate redisTemplate;
    private JdbcTemplate db;
    private TransactionTemplate tx;
    private SimpleMeterRegistry meters;
    private CampaignDbBudget budget;
    private CampaignRuntime runtime;
    private CampaignPressure pressure;
    private CampaignQueueRedis queueRedis;
    private CampaignQueueTasks queueTasks;
    private CampaignQueue queue;
    private CampaignQueueWarmup warmup;
    private CampaignConfirmation confirmation;
    private ReservationEvents reservationEvents;
    private PurchaseController purchases;
    private CampaignReconciliationController reconciliation;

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

        int redisPort = Integer.parseInt(System.getenv("AI_CAMPAIGN_TEST_REDIS_PORT"));
        redisFactory = new LettuceConnectionFactory(new RedisStandaloneConfiguration("127.0.0.1", redisPort));
        redisFactory.afterPropertiesSet();
        redisTemplate = new StringRedisTemplate(redisFactory);
        redisTemplate.afterPropertiesSet();

        meters = new SimpleMeterRegistry();
        budget = new CampaignDbBudget(meters, 16, 2, 2, 5_000);
        pressure = new CampaignPressure(db, budget, meters, tx, 256, 4);
        runtime = new CampaignRuntime(db, meters, 0, 30, pressure);
        queueRedis = new CampaignQueueRedis(redisTemplate, meters, "local", 500, 1000, 10_000);
        queueTasks = new CampaignQueueTasks(db, tx, budget, queueRedis, runtime, meters,
                mock(org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler.class), 1, 32, 4);

        var json = new ObjectMapper().findAndRegisterModules();
        var outbox = CampaignOutboxFixture.create(db, json, tx);
        var messages = new TradeMessages(null, outbox, json, meters);
        var reservations = new CampaignReservations(db);
        var replay = new PurchaseReplay(db, meters, budget, 500, 300, 1);
        queue = new CampaignQueue(db, queueRedis, queueTasks, "local", true);
        warmup = new CampaignQueueWarmup(db, tx, budget, runtime, queue, queueRedis, "test-ops");
        confirmation = new CampaignConfirmation(db, tx, messages, runtime, reservations, queueTasks, budget, meters, 2, 200);
        reservationEvents = new ReservationEvents(db, messages, budget, runtime, reservations, queueTasks);
        purchases = new PurchaseController(db, tx, outbox, json, orders, reservations, admission, replay, meters, budget, runtime, queue);
        reconciliation = new CampaignReconciliationController(db, budget, new CampaignStockAudit(db, budget, tx), 10_000);

        db.update("INSERT INTO credit_package(package_id,price_fen,credits,status) VALUES (?,100,20,'ACTIVE')", product);
        db.update("""
                INSERT INTO campaign(initial_mode,campaign_id,package_id,package_version,start_at,end_at,status,price_fen,total,available)
                VALUES ('REDIS_MQ',?,?,1,UTC_TIMESTAMP(3)-INTERVAL 1 MINUTE,UTC_TIMESTAMP(3)+INTERVAL 20 MINUTE,'ACTIVE',45,3,3)
                """, campaignA, product);
        db.update("""
                INSERT INTO campaign(initial_mode,campaign_id,package_id,package_version,start_at,end_at,status,price_fen,total,available)
                VALUES ('MYSQL',?,?,1,UTC_TIMESTAMP(3)-INTERVAL 1 MINUTE,UTC_TIMESTAMP(3)+INTERVAL 20 MINUTE,'ACTIVE',60,2,2)
                """, campaignB, product);

        // Open Campaign A in REDIS_MQ mode via CampaignQueueWarmup.
        warmup.warmDefaults();
        assertTrue(runtime.read(campaignA).open());
    }

    @AfterEach
    void tearDown() {
        try {
            if (redisTemplate != null) {
                var keys = redisTemplate.keys("ai:campaign:*:" + campaignA + ":*");
                if (keys != null && !keys.isEmpty()) redisTemplate.delete(keys);
            }
            for (long cid : List.of(campaignA, campaignB)) {
                db.update("DELETE FROM campaign_projection_task WHERE campaign_id=?", cid);
                db.update("DELETE FROM campaign_hold_guard WHERE campaign_id=?", cid);
                db.update("DELETE FROM campaign_intent WHERE campaign_id=?", cid);
                db.update("DELETE FROM campaign_queue_bucket WHERE campaign_id=?", cid);
                db.update("DELETE FROM campaign_admission_control WHERE campaign_id=?", cid);
                db.update("DELETE FROM campaign_stock_flow WHERE campaign_id=?", cid);
                db.update("DELETE FROM campaign_reservation WHERE campaign_id=?", cid);
                db.update("DELETE FROM campaign_user_quota WHERE campaign_id=?", cid);
                db.update("DELETE FROM campaign_runtime WHERE campaign_id=?", cid);
            }
            db.update("DELETE e FROM outbox_event e JOIN purchase_request p ON e.biz_id=CAST(p.purchase_no AS CHAR) WHERE p.package_id=?", product);
            db.update("DELETE FROM purchase_request WHERE package_id=?", product);
            db.update("DELETE FROM campaign WHERE package_id=?", product);
            db.update("DELETE FROM credit_package WHERE package_id=?", product);
        } finally {
            if (meters != null) meters.close();
            if (redisFactory != null) redisFactory.destroy();
            if (dataSource != null) dataSource.close();
        }
    }

    @Test
    void e03_campaignConfirmThreadsResolutionAndSpringBootRelaxedEnvBinding() {
        // AI_MQ_THREADS_CAMPAIGN_CONFIRM actually controls SimpleConsumer worker pool size!
        assertEquals(3, CampaignConfirmation.resolveWorkerCount(3, 1));
        assertEquals(3, CampaignConfirmation.resolveWorkerCount(3, 2));
        assertEquals(1, CampaignConfirmation.resolveWorkerCount(1, 2));
        assertEquals(2, CampaignConfirmation.resolveWorkerCount(0, 1));
        assertEquals(4, CampaignConfirmation.resolveWorkerCount(0, 4));
        assertThrows(IllegalArgumentException.class, () -> CampaignConfirmation.resolveWorkerCount(-1, 1));
        assertThrows(IllegalArgumentException.class, () -> CampaignConfirmation.resolveWorkerCount(17, 1));

        // Verify Spring Boot relaxed binding maps all dashed compose env vars accurately.
        var env = new StandardEnvironment();
        env.getPropertySources().addFirst(new SystemEnvironmentPropertySource("systemEnvironment", Map.of(
                "AI_CAMPAIGN_ADMISSION_MAX_QUEUED", "1024",
                "AI_CAMPAIGN_ADMISSION_BUCKETS", "16",
                "AI_CAMPAIGN_PROJECTION_BATCH_SIZE", "64",
                "AI_CAMPAIGN_PROJECTION_WORKERS", "2",
                "AI_CAMPAIGN_RUNTIME_CACHE_MS", "500",
                "AI_CAMPAIGN_REBUILD_LEASE_SECONDS", "30"
        )));
        ConfigurationPropertySources.attach(env);
        assertEquals("1024", env.resolvePlaceholders("${ai.campaign.admission.max-queued:256}"));
        assertEquals("16", env.resolvePlaceholders("${ai.campaign.admission.buckets:1}"));
        assertEquals("64", env.resolvePlaceholders("${ai.campaign.projection.batch-size:32}"));
        assertEquals("2", env.resolvePlaceholders("${ai.campaign.projection.workers:1}"));
        assertEquals("500", env.resolvePlaceholders("${ai.campaign.runtime-cache-ms:100}"));
        assertEquals("30", env.resolvePlaceholders("${ai.campaign.rebuild.lease-seconds:10}"));
    }

    @Test
    void f10_e01_twoCampaignsAndNormalBusinessInterleaveCleanlyWithStrictIsolationAndStockAudit() {
        var quoteA = new PurchaseController.Purchase("SECKILL", Long.toString(product), Long.toString(campaignA), 1L, 45L);
        var quoteB = new PurchaseController.Purchase("SECKILL", Long.toString(product), Long.toString(campaignB), 1L, 60L);
        var normal = new PurchaseController.Purchase("NORMAL", Long.toString(product), null, 1L, null);

        long u1 = 80001L, u2 = 80002L, u3 = 80003L, u4 = 80004L, u5 = 80005L, u6 = 80006L, u7 = 80007L;

        // Deterministic interleaved submissions across Campaign A (REDIS_MQ), NORMAL, and Campaign B (MYSQL):
        var a1 = purchases.submit(u1, "f10-a1", quoteA);
        var n2 = purchases.submit(u2, "f10-n2", normal);
        var b3 = purchases.submit(u3, "f10-b3", quoteB);
        var a4 = purchases.submit(u4, "f10-a4", quoteA);
        var n1 = purchases.submit(u1, "f10-n1", normal); // same user u1 buys normal + campaign A!
        var b5 = purchases.submit(u5, "f10-b5", quoteB); // Campaign B now has available=0

        // Campaign B sold out MUST NOT block normal purchases or Campaign A!
        assertEquals("CAMPAIGN_SOLD_OUT", assertThrows(ResponseStatusException.class,
                () -> purchases.submit(u6, "f10-b6-soldout", quoteB)).getReason());
        var n6 = purchases.submit(u6, "f10-n6", normal);
        var a6 = purchases.submit(u6, "f10-a6", quoteA);

        // Confirm all 3 Campaign A REDIS_MQ intents in a batch.
        long epochA = runtime.read(campaignA).epoch();
        var intentsA = db.queryForList("SELECT purchase_no, reservation_id FROM campaign_intent WHERE campaign_id=? ORDER BY reservation_id", campaignA);
        assertEquals(3, intentsA.size());
        var confirmEvents = new java.util.ArrayList<CampaignConfirm>();
        for (var row : intentsA) {
            confirmEvents.add(new CampaignConfirm(
                    row.get("purchase_no").toString(), row.get("reservation_id").toString(),
                    Long.toString(campaignA), Long.toString(epochA)));
        }
        for (int i = 0; i < confirmEvents.size(); i++) {
            var ev = confirmEvents.get(i);
            tx.executeWithoutResult(s -> confirmation.confirm(ev, "f10-trace-" + ev.purchaseNo()));
        }

        // Verify zero cross-order contamination across active status lookups!
        Map<String, OrderView> orderViews = new HashMap<>();
        String oA1 = newId(), oA4 = newId(), oA6 = newId(), oB3 = newId(), oB5 = newId(), oN1 = newId(), oN2 = newId(), oN6 = newId();
        String rA1 = resId(a1.purchaseNo()), rA4 = resId(a4.purchaseNo()), rA6 = resId(a6.purchaseNo());
        String rB3 = resId(b3.purchaseNo()), rB5 = resId(b5.purchaseNo());

        orderViews.put(a1.purchaseNo(), new OrderView(oA1, "PENDING_PAYMENT", "NONE", null, 45, 20, rA1));
        orderViews.put(a4.purchaseNo(), new OrderView(oA4, "PENDING_PAYMENT", "NONE", null, 45, 20, rA4));
        orderViews.put(a6.purchaseNo(), new OrderView(oA6, "PENDING_PAYMENT", "NONE", null, 45, 20, rA6));
        orderViews.put(b3.purchaseNo(), new OrderView(oB3, "PENDING_PAYMENT", "NONE", null, 60, 20, rB3));
        orderViews.put(b5.purchaseNo(), new OrderView(oB5, "PENDING_PAYMENT", "NONE", null, 60, 20, rB5));
        orderViews.put(n1.purchaseNo(), new OrderView(oN1, "PENDING_PAYMENT", "NONE", null, 100, 20, null));
        orderViews.put(n2.purchaseNo(), new OrderView(oN2, "CLOSED", "NONE", null, 100, 20, null));
        orderViews.put(n6.purchaseNo(), new OrderView(oN6, "PAID", "GRANTED", null, 100, 20, null));

        when(orders.lookup(anyString(), anyLong())).thenAnswer(inv -> orderViews.get((String) inv.getArgument(0)));

        var dA1 = purchases.lookup(u1, "f10-a1");
        var dN1 = purchases.lookup(u1, "f10-n1");
        var dB3 = purchases.lookup(u3, "f10-b3");
        var dN2 = purchases.lookup(u2, "f10-n2");
        var dN6 = purchases.lookup(u6, "f10-n6");
        var dA6 = purchases.lookup(u6, "f10-a6");

        assertEquals(oA1, dA1.orderNo()); assertEquals(45L, dA1.amountFen());
        assertEquals(oN1, dN1.orderNo()); assertEquals(100L, dN1.amountFen());
        assertEquals(oB3, dB3.orderNo()); assertEquals(60L, dB3.amountFen());
        assertEquals(oN2, dN2.orderNo()); assertEquals("CLOSED", dN2.orderStatus()); assertEquals(100L, dN2.amountFen());
        assertEquals(oN6, dN6.orderNo()); assertEquals("PAID", dN6.orderStatus()); assertEquals(100L, dN6.amountFen());
        assertEquals(oA6, dA6.orderNo()); assertEquals(45L, dA6.amountFen());

        // Interleaved terminal outcomes: A1 SOLD, A4 RELEASED, B3 RELEASED, B5 SOLD.
        tx.executeWithoutResult(s -> reservationEvents.observe(new ReservationEvents.Evidence(id(rA1), id(oA1), id(a1.purchaseNo()), u1, 20L, 45L, true)));
        tx.executeWithoutResult(s -> reservationEvents.observe(new ReservationEvents.Evidence(id(rA4), id(oA4), id(a4.purchaseNo()), u4, 20L, 45L, false)));
        tx.executeWithoutResult(s -> reservationEvents.observe(new ReservationEvents.Evidence(id(rB3), id(oB3), id(b3.purchaseNo()), u3, 20L, 60L, false)));
        tx.executeWithoutResult(s -> reservationEvents.observe(new ReservationEvents.Evidence(id(rB5), id(oB5), id(b5.purchaseNo()), u5, 20L, 60L, true)));

        // Project Campaign A Redis release so u7 can buy the released slot in Campaign A!
        queueTasks.drain();
        var a7 = purchases.submit(u7, "f10-a7-reclaim", quoteA);
        String rA7 = resId(a7.purchaseNo());
        tx.executeWithoutResult(s -> confirmation.confirm(
                new CampaignConfirm(a7.purchaseNo(), rA7, Long.toString(campaignA), Long.toString(epochA)), "f10-trace-a7"));

        // Verify per-campaign read-only stock audit & reconciliation reservation endpoint!
        var auditA = reconciliation.audit(Long.toString(campaignA));
        assertTrue(auditA.conserved(), "Campaign A stock audit fault: " + auditA.fault());
        assertEquals(3, auditA.total());
        assertEquals(0, auditA.available());
        assertEquals(2, auditA.reserved()); // a6 + a7
        assertEquals(1, auditA.sold());     // a1

        // Campaign B is MYSQL mode (no campaign_intent rows), verify direct stock & reservation conservation:
        assertEquals(1, db.queryForObject("SELECT available FROM campaign WHERE campaign_id=?", Integer.class, campaignB));
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM campaign_reservation WHERE campaign_id=? AND status='SOLD'", Integer.class, campaignB));
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM campaign_reservation WHERE campaign_id=? AND status='RELEASED'", Integer.class, campaignB));

        // Verify /internal/reconciliation/reservations returns exact stock-flow counts across both campaigns with zero cross-contamination.
        var resFacts = reconciliation.reservations(new ReconciliationReservations.Lookup(List.of(rA1, rA4, rA6, rA7, rB3, rB5)));
        assertEquals(6, resFacts.size());
        Map<String, ReconciliationReservations.Fact> byRes = new HashMap<>();
        resFacts.forEach(f -> byRes.put(f.reservationId(), f));

        assertEquals(Long.toString(campaignA), byRes.get(rA1).campaignId());
        assertEquals("SOLD", byRes.get(rA1).status());
        assertEquals(1, byRes.get(rA1).reserveFlows());
        assertEquals(1, byRes.get(rA1).sellFlows());
        assertEquals(0, byRes.get(rA1).releaseFlows());

        assertEquals(Long.toString(campaignA), byRes.get(rA4).campaignId());
        assertEquals("RELEASED", byRes.get(rA4).status());
        assertEquals(1, byRes.get(rA4).reserveFlows());
        assertEquals(0, byRes.get(rA4).sellFlows());
        assertEquals(1, byRes.get(rA4).releaseFlows());

        assertEquals(Long.toString(campaignB), byRes.get(rB3).campaignId());
        assertEquals("RELEASED", byRes.get(rB3).status());
        assertEquals(1, byRes.get(rB3).releaseFlows());

        assertEquals(Long.toString(campaignB), byRes.get(rB5).campaignId());
        assertEquals("SOLD", byRes.get(rB5).status());
        assertEquals(1, byRes.get(rB5).sellFlows());

        // Normal purchases have zero reservation_id and zero campaignId in purchase_request!
        assertEquals(3, db.queryForObject("""
                SELECT COUNT(*) FROM purchase_request
                 WHERE package_id=? AND order_type='NORMAL' AND reservation_id IS NULL
                   AND (JSON_EXTRACT(snapshot,'$.campaignId') IS NULL OR JSON_TYPE(JSON_EXTRACT(snapshot,'$.campaignId'))='NULL')
                """, Integer.class, product));
    }

    private String resId(String purchaseNo) {
        return db.queryForObject("SELECT reservation_id FROM purchase_request WHERE purchase_no=?", String.class, id(purchaseNo));
    }
}
