package com.lingcanvas.ai.campaign;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lingcanvas.ai.outbox.CampaignOutboxFixture;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import static com.lingcanvas.ai.trade.Trade.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/**
 * Fixed 30-order REDIS_MQ campaign test fixture and full ledger snapshot inspector (Stage A04).
 * Reused across A04 crash-point tests and Stage B batch-fault isolation tests.
 */
final class ThirtyOrderFixture implements AutoCloseable {
    static final int ORDER_COUNT = 30;

    record AcceptedOrder(int index, long userId, String requestId, String purchaseNo, String reservationId) {}

    record LedgerSnapshot(
            long campaignId,
            int total,
            int available,
            int queuedIntents,
            int confirmedIntents,
            int rejectedIntents,
            int reservedCount,
            int soldCount,
            int releasedCount,
            int reserveFlows,
            int sellFlows,
            int releaseFlows,
            int quotaReserved,
            int quotaSold,
            int quotaReleased,
            int consumedConfirmEvents,
            int orderCreateOutboxCount,
            int projectionConfirmedCount,
            int queueControlQueued,
            String redisStock,
            long redisPendingSize
    ) {
        void assertConserved() {
            assertEquals(total, available + reservedCount + soldCount, "total == available + RESERVED + SOLD");
            assertEquals(available, total - reserveFlows + releaseFlows, "available == total - RESERVE + RELEASE");
            assertEquals(confirmedIntents, reservedCount + soldCount + releasedCount, "confirmed intents == reservations");
            assertEquals(confirmedIntents, reserveFlows, "one RESERVE stock flow per confirmed intent");
            assertEquals(confirmedIntents, orderCreateOutboxCount, "one CREATE outbox per confirmed intent");
            assertEquals(reservedCount, quotaReserved, "RESERVED quota matches RESERVED reservations");
            assertEquals(soldCount, quotaSold, "SOLD quota matches SOLD reservations");
        }
    }

    private final long campaign = id(newId());
    private final long product = id(newId());
    private final String redisEnv = "f30-" + UUID.randomUUID().toString().replace("-", "");
    private final String namespace = "lc:" + redisEnv + ":flash:v1:{" + campaign + "}:";
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final HikariDataSource source;
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final LettuceConnectionFactory redisConnection;
    private final StringRedisTemplate redisTemplate;
    private final CampaignRuntime runtime;
    private final CampaignRuntime.Route route;
    private final List<AcceptedOrder> orders = new ArrayList<>();
    private final PurchaseController purchases;
    private final PurchaseController.Purchase quote;
    private final CampaignQueueRedis redis;
    private final CampaignQueueTasks tasks;
    private final CampaignDbBudget budget;
    private final CampaignPressure pressure;
    private final ObjectMapper json;
    private final com.lingcanvas.ai.outbox.LocalEvents events;
    private final CampaignReservations reservations;

    private ThirtyOrderFixture(int mysqlPort, String mysqlPassword, int redisPort, int stock, int initialOrders) {
        var pool = new HikariConfig();
        pool.setJdbcUrl("jdbc:mysql://127.0.0.1:" + mysqlPort
                + "/ai_campaign_db?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&allowPublicKeyRetrieval=true&useSSL=false");
        pool.setUsername("task_test");
        pool.setPassword(mysqlPassword);
        pool.setMaximumPoolSize(16);
        this.source = new HikariDataSource(pool);
        this.db = new JdbcTemplate(source);
        this.tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        this.redisConnection = new LettuceConnectionFactory("127.0.0.1", redisPort);
        this.redisConnection.afterPropertiesSet();
        this.redisTemplate = new StringRedisTemplate(redisConnection);

        this.json = new ObjectMapper().findAndRegisterModules();
        this.budget = new CampaignDbBudget(meters, 16, 2, 2, 500);
        this.pressure = new CampaignPressure(db, budget, meters, tx, 2_000, 1);
        this.runtime = new CampaignRuntime(db, meters, 500, 30, pressure);
        this.redis = new CampaignQueueRedis(redisTemplate, meters, redisEnv, 100_000, 2_000, 2_000);
        this.tasks = new CampaignQueueTasks(db, tx, budget, redis, runtime, meters,
                mock(org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler.class), 2, 32, 8);
        var queue = new CampaignQueue(db, redis, tasks, "local", true);
        var warmup = new CampaignQueueWarmup(db, tx, budget, runtime, queue, redis, "test-ops");
        this.events = CampaignOutboxFixture.create(db, json, tx);
        this.reservations = new CampaignReservations(db);
        this.purchases = new PurchaseController(db, tx, events, json, mock(CampaignOrders.class),
                reservations, mock(CampaignAdmission.class),
                new PurchaseReplay(db, meters, budget, 500, 300, 1), meters, budget, runtime, queue);

        db.update("INSERT INTO credit_package(package_id,price_fen,credits,status) VALUES (?,100,20,'ACTIVE')", product);
        db.update("""
                INSERT INTO campaign(campaign_id,package_id,package_version,start_at,end_at,status,price_fen,total,available)
                VALUES (?,?,1,UTC_TIMESTAMP(3)-INTERVAL 1 MINUTE,UTC_TIMESTAMP(3)+INTERVAL 10 MINUTE,'ACTIVE',45,?,?)
                """, campaign, product, stock, stock);
        warmup.warmDefaults();
        this.route = runtime.read(campaign);
        assertTrue(route.open(), "ThirtyOrderFixture campaign did not open in REDIS_MQ mode");

        this.quote = new PurchaseController.Purchase("SECKILL", Long.toString(product), Long.toString(campaign), 1L, 45L);
        for (int i = 1; i <= initialOrders; i++) {
            submitAdditional("f30-ord-" + i);
        }
    }

    static ThirtyOrderFixture create(int mysqlPort, String mysqlPassword, int redisPort) {
        return new ThirtyOrderFixture(mysqlPort, mysqlPassword, redisPort, ORDER_COUNT, ORDER_COUNT);
    }

    static ThirtyOrderFixture create(int mysqlPort, String mysqlPassword, int redisPort, int stock, int initialOrders) {
        return new ThirtyOrderFixture(mysqlPort, mysqlPassword, redisPort, stock, initialOrders);
    }

    AcceptedOrder submitAdditional(String requestId) {
        long uid = id(newId());
        var accepted = purchases.submit(uid, requestId, quote);
        String resId = db.queryForObject("SELECT reservation_id FROM campaign_intent WHERE purchase_no=?",
                String.class, id(accepted.purchaseNo()));
        var order = new AcceptedOrder(orders.size() + 1, uid, requestId, accepted.purchaseNo(), resId);
        orders.add(order);
        return order;
    }

    long campaignId() { return campaign; }
    long productId() { return product; }
    long epoch() { return route.epoch(); }
    String redisEnv() { return redisEnv; }
    JdbcTemplate db() { return db; }
    TransactionTemplate tx() { return tx; }
    ObjectMapper json() { return json; }
    CampaignRuntime runtime() { return runtime; }
    CampaignQueueRedis redis() { return redis; }
    CampaignQueueTasks tasks() { return tasks; }
    CampaignDbBudget budget() { return budget; }
    CampaignReservations reservations() { return reservations; }
    com.lingcanvas.ai.outbox.LocalEvents events() { return events; }
    SimpleMeterRegistry meters() { return meters; }
    List<AcceptedOrder> orders() { return List.copyOf(orders); }

    FileBackedMessageChannel.SeedMessage loadConfirmEvent(AcceptedOrder order) {
        return loadConfirmEvent(order, 0, java.util.Map.of());
    }

    FileBackedMessageChannel.SeedMessage loadConfirmEvent(AcceptedOrder order, int initialAttempt, java.util.Map<String, String> props) {
        var row = db.queryForMap("""
                SELECT event_id, topic, biz_id, payload
                  FROM outbox_event WHERE topic=? AND biz_id=?
                """, CAMPAIGN_CONFIRM, order.purchaseNo());
        return new FileBackedMessageChannel.SeedMessage(
                (String) row.get("event_id"),
                (String) row.get("topic"),
                (String) row.get("biz_id"),
                (String) row.get("payload"),
                System.currentTimeMillis() - 10,
                initialAttempt,
                props);
    }

    List<FileBackedMessageChannel.SeedMessage> loadConfirmEvents() {
        long born = System.currentTimeMillis() - 10;
        var out = new ArrayList<FileBackedMessageChannel.SeedMessage>(orders.size());
        for (var order : orders) {
            var row = db.queryForMap("""
                    SELECT event_id, topic, biz_id, payload
                      FROM outbox_event WHERE topic=? AND biz_id=?
                    """, CAMPAIGN_CONFIRM, order.purchaseNo());
            out.add(new FileBackedMessageChannel.SeedMessage(
                    (String) row.get("event_id"),
                    (String) row.get("topic"),
                    (String) row.get("biz_id"),
                    (String) row.get("payload"),
                    born));
        }
        return out;
    }

    void waitForCampaignLockRelease(long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (true) {
            try {
                tx.executeWithoutResult(s -> db.queryForObject(
                        "SELECT available FROM campaign WHERE campaign_id=? FOR UPDATE NOWAIT",
                        Integer.class, campaign));
                return;
            } catch (RuntimeException locked) {
                if (System.currentTimeMillis() >= deadline) {
                    throw new AssertionError("Campaign row lock not released after process kill", locked);
                }
                Thread.sleep(50);
            }
        }
    }

    LedgerSnapshot captureLedgerSnapshot() {
        var camp = db.queryForMap("SELECT total, available FROM campaign WHERE campaign_id=?", campaign);
        int total = ((Number) camp.get("total")).intValue();
        int available = ((Number) camp.get("available")).intValue();
        int queuedIntents = count("SELECT COUNT(*) FROM campaign_intent WHERE campaign_id=? AND state='QUEUED'", campaign);
        int confirmedIntents = count("SELECT COUNT(*) FROM campaign_intent WHERE campaign_id=? AND state='CONFIRMED'", campaign);
        int rejectedIntents = count("SELECT COUNT(*) FROM campaign_intent WHERE campaign_id=? AND state='REJECTED'", campaign);
        int reservedCount = count("SELECT COUNT(*) FROM campaign_reservation WHERE campaign_id=? AND status='RESERVED'", campaign);
        int soldCount = count("SELECT COUNT(*) FROM campaign_reservation WHERE campaign_id=? AND status='SOLD'", campaign);
        int releasedCount = count("SELECT COUNT(*) FROM campaign_reservation WHERE campaign_id=? AND status='RELEASED'", campaign);
        int reserveFlows = count("SELECT COUNT(*) FROM campaign_stock_flow WHERE campaign_id=? AND operation='RESERVE'", campaign);
        int sellFlows = count("SELECT COUNT(*) FROM campaign_stock_flow WHERE campaign_id=? AND operation='SELL'", campaign);
        int releaseFlows = count("SELECT COUNT(*) FROM campaign_stock_flow WHERE campaign_id=? AND operation='RELEASE'", campaign);
        int quotaReserved = count("SELECT COUNT(*) FROM campaign_user_quota WHERE campaign_id=? AND status='RESERVED'", campaign);
        int quotaSold = count("SELECT COUNT(*) FROM campaign_user_quota WHERE campaign_id=? AND status='SOLD'", campaign);
        int quotaReleased = count("SELECT COUNT(*) FROM campaign_user_quota WHERE campaign_id=? AND status='RELEASED'", campaign);
        int consumedConfirm = count("""
                SELECT COUNT(*) FROM consumed_event c
                  JOIN outbox_event e ON e.event_id=c.event_id
                  JOIN purchase_request p ON e.biz_id=CAST(p.purchase_no AS CHAR)
                 WHERE c.consumer_group=? AND e.topic=? AND p.package_id=?
                """, CampaignConfirmation.GROUP, CAMPAIGN_CONFIRM, product);
        int orderCreates = count("""
                SELECT COUNT(*) FROM outbox_event e
                  JOIN purchase_request p ON e.biz_id=CAST(p.purchase_no AS CHAR)
                 WHERE e.topic=? AND p.package_id=?
                """, CREATE, product);
        int projConfirmed = count("""
                SELECT COUNT(*) FROM campaign_projection_task WHERE campaign_id=? AND target='CONFIRMED'
                """, campaign);
        Integer queuedCtl = db.queryForObject("""
                SELECT COALESCE(
                  IF(a.bucket_count > 1,
                     (SELECT COALESCE(SUM(b.queued),0) FROM campaign_queue_bucket b WHERE b.campaign_id=a.campaign_id AND b.epoch=a.epoch),
                     a.queued), 0)
                  FROM campaign_admission_control a WHERE a.campaign_id=? AND a.epoch=?
                """, Integer.class, campaign, route.epoch());
        String rStock = redisTemplate.opsForValue().get(namespace + "e:" + route.epoch() + ":stock");
        Long rPending = redisTemplate.opsForZSet().zCard(namespace + "e:" + route.epoch() + ":pending");
        return new LedgerSnapshot(
                campaign, total, available,
                queuedIntents, confirmedIntents, rejectedIntents,
                reservedCount, soldCount, releasedCount,
                reserveFlows, sellFlows, releaseFlows,
                quotaReserved, quotaSold, quotaReleased,
                consumedConfirm, orderCreates, projConfirmed,
                queuedCtl == null ? 0 : queuedCtl,
                rStock, rPending == null ? 0L : rPending);
    }

    private int count(String sql, Object... args) {
        Integer value = db.queryForObject(sql, Integer.class, args);
        return value == null ? 0 : value;
    }

    @Override
    public void close() {
        try {
            db.update("DELETE FROM campaign_confirmation_exception WHERE campaign_id=? OR consumer_group=?", campaign, CampaignConfirmation.GROUP);
            db.update("""
                    DELETE c FROM consumed_event c
                      JOIN outbox_event e ON e.event_id=c.event_id
                      JOIN purchase_request p ON e.biz_id=CAST(p.purchase_no AS CHAR)
                     WHERE c.consumer_group=? AND p.package_id=?
                    """, CampaignConfirmation.GROUP, product);
            db.update("DELETE e FROM outbox_event e JOIN purchase_request p ON e.biz_id=CAST(p.purchase_no AS CHAR) WHERE p.package_id=?", product);
            db.update("DELETE FROM campaign_projection_task WHERE campaign_id=?", campaign);
            db.update("DELETE FROM campaign_rebuild_attempt WHERE campaign_id=?", campaign);
            db.update("DELETE FROM campaign_rebuild WHERE campaign_id=?", campaign);
            db.update("DELETE FROM campaign_queue_bucket WHERE campaign_id=?", campaign);
            db.update("DELETE FROM campaign_admission_control WHERE campaign_id=?", campaign);
            db.update("DELETE FROM campaign_queue_count_audit WHERE campaign_id=?", campaign);
            db.update("DELETE FROM campaign_hold_guard WHERE campaign_id=?", campaign);
            db.update("DELETE FROM campaign_intent WHERE campaign_id=?", campaign);
            db.update("DELETE FROM campaign_stock_flow WHERE campaign_id=?", campaign);
            db.update("DELETE e FROM reservation_exception e JOIN campaign_reservation r USING(reservation_id) WHERE r.campaign_id=?", campaign);
            db.update("DELETE FROM campaign_reservation WHERE campaign_id=?", campaign);
            db.update("DELETE FROM campaign_user_quota WHERE campaign_id=?", campaign);
            db.update("DELETE FROM purchase_request WHERE package_id=?", product);
            db.update("DELETE FROM campaign WHERE campaign_id=?", campaign);
            db.update("DELETE FROM campaign_runtime WHERE campaign_id=?", campaign);
            db.update("DELETE FROM credit_package WHERE package_id=?", product);
        } finally {
            source.close();
            var keys = redisTemplate.keys(namespace + "*");
            if (keys != null && !keys.isEmpty()) redisTemplate.delete(keys);
            redisConnection.destroy();
            meters.close();
        }
    }
}
