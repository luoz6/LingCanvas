package com.lingcanvas.ai.campaign;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lingcanvas.ai.outbox.CampaignOutboxFixture;
import com.lingcanvas.ai.outbox.LocalEvents;
import com.lingcanvas.ai.outbox.OutboxBacklogMetrics;
import com.lingcanvas.ai.trade.TradeMessages;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import static com.lingcanvas.ai.trade.Trade.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/**
 * Stage A03 end-to-end observability & single-purchase timeline reconstruction test.
 * Verifies:
 * 1. Staged metrics across Campaign admission, batch confirmation, outbox backlog, and terminal transitions.
 * 2. Separation between batch transaction duration (1 sample per batch) and per-order wait (N samples).
 * 3. Future-scheduled outbox PENDING rows are excluded from due backlog gauges.
 * 4. Zero business IDs (purchaseNo, reservationId, orderNo, userId, campaignId, eventId) appear in Micrometer tags.
 * 5. Full ordered UTC timeline across all four AI schemas (accept -> confirm -> order create -> pay -> paid -> sold -> grant -> receipt).
 */
@EnabledIfEnvironmentVariable(named = "AI_CREATION_TEST_PORT", matches = "[0-9]+")
@EnabledIfEnvironmentVariable(named = "AI_CAMPAIGN_TEST_REDIS_PORT", matches = "[0-9]+")
class PurchaseTimelineObservabilityTest {
    private final long campaign = id(newId());
    private final long product = id(newId());
    private final long user1 = id(newId());
    private final long user2 = id(newId());
    private final String environment = "obs-" + UUID.randomUUID().toString().replace("-", "");
    private final String namespace = "lc:" + environment + ":flash:v1:{" + campaign + "}:";
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private HikariDataSource source;
    private LettuceConnectionFactory redisConnection;
    private StringRedisTemplate redisTemplate;
    private JdbcTemplate db;
    private TransactionTemplate tx;
    private ObjectMapper json;
    private PurchaseController purchases;
    private CampaignConfirmation confirmation;
    private ReservationEvents reservationEvents;
    private CampaignRuntime runtime;
    private CampaignQueueWarmup warmup;
    private Path queueDir;
    private String createdOrderNo;
    private final List<String> extraOutboxIds = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        var pool = new HikariConfig();
        pool.setJdbcUrl("jdbc:mysql://127.0.0.1:" + System.getenv("AI_CREATION_TEST_PORT")
                + "/ai_campaign_db?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&allowPublicKeyRetrieval=true&useSSL=false");
        pool.setUsername("task_test");
        pool.setPassword(System.getenv("AI_CREATION_TEST_PASSWORD"));
        pool.setMaximumPoolSize(12);
        source = new HikariDataSource(pool);
        db = new JdbcTemplate(source);
        tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        redisConnection = new LettuceConnectionFactory("127.0.0.1",
                Integer.parseInt(System.getenv("AI_CAMPAIGN_TEST_REDIS_PORT")));
        redisConnection.afterPropertiesSet();
        redisTemplate = new StringRedisTemplate(redisConnection);
        json = new ObjectMapper().findAndRegisterModules();

        var budget = new CampaignDbBudget(meters, 16, 2, 2, 500);
        var pressure = new CampaignPressure(db, budget, meters, tx, 2_000, 1);
        runtime = new CampaignRuntime(db, meters, 500, 30, pressure);
        var redis = new CampaignQueueRedis(redisTemplate, meters, environment, 100_000, 2_000, 2_000);
        var tasks = new CampaignQueueTasks(db, tx, budget, redis, runtime, meters,
                mock(org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler.class), 2, 32, 8);
        var queue = new CampaignQueue(db, redis, tasks, "local", true);
        warmup = new CampaignQueueWarmup(db, tx, budget, runtime, queue, redis, "test-ops");
        var events = CampaignOutboxFixture.create(db, json, tx);
        var messages = new TradeMessages(null, events, json, meters);
        var reservations = new CampaignReservations(db);
        confirmation = new CampaignConfirmation(db, tx, messages, runtime, reservations, tasks, budget, meters, 1, 200);
        reservationEvents = new ReservationEvents(db, messages, budget, runtime, reservations, tasks,
                new SimpleObjectProvider<>(meters));
        purchases = new PurchaseController(db, tx, events, json, mock(CampaignOrders.class), reservations,
                mock(CampaignAdmission.class), new PurchaseReplay(db, meters, budget, 500, 300, 1),
                meters, budget, runtime, queue);

        db.update("INSERT INTO credit_package(package_id,price_fen,credits,status) VALUES (?,100,20,'ACTIVE')", product);
        db.update("""
                INSERT INTO campaign(campaign_id,package_id,package_version,start_at,end_at,status,price_fen,total,available)
                VALUES (?,?,1,UTC_TIMESTAMP(3)-INTERVAL 1 MINUTE,UTC_TIMESTAMP(3)+INTERVAL 10 MINUTE,'ACTIVE',45,4,4)
                """, campaign, product);
        warmup.warmDefaults();
        assertTrue(runtime.read(campaign).open());
        queueDir = Files.createTempDirectory("obs-timeline-q-");
    }

    @AfterEach
    void tearDown() {
        try {
            if (db != null) {
                for (String ev : extraOutboxIds) {
                    db.update("DELETE FROM outbox_event WHERE event_id=?", ev);
                }
                if (createdOrderNo != null) {
                    long ono = id(createdOrderNo);
                    db.update("DELETE FROM ai_order_db.consumed_event WHERE event_id IN (SELECT event_id FROM ai_creation_db.outbox_event WHERE biz_id=?)", createdOrderNo);
                    db.update("DELETE FROM ai_creation_db.outbox_event WHERE biz_id=?", createdOrderNo);
                    db.update("DELETE FROM ai_creation_db.credit_ledger WHERE biz_type='ORDER' AND biz_id=?", ono);
                    db.update("DELETE FROM ai_creation_db.credit_account WHERE user_id=?", user1);
                    db.update("DELETE FROM ai_pay_db.outbox_event WHERE biz_id=?", createdOrderNo);
                    db.update("DELETE FROM ai_pay_db.payment WHERE order_no=?", ono);
                    db.update("DELETE FROM ai_order_db.outbox_event WHERE biz_id=?", createdOrderNo);
                    db.update("DELETE FROM ai_order_db.consumed_event WHERE consumer_group='order-create' AND event_id IN (SELECT event_id FROM ai_campaign_db.outbox_event WHERE topic=? AND biz_id IN (SELECT CAST(purchase_no AS CHAR) FROM ai_campaign_db.purchase_request WHERE package_id=?))", CREATE, product);
                    db.update("DELETE FROM ai_order_db.orders WHERE order_no=?", ono);
                }
                db.update("DELETE FROM consumed_event WHERE consumer_group=? AND event_id IN (SELECT event_id FROM outbox_event WHERE topic=? AND biz_id IN (SELECT CAST(purchase_no AS CHAR) FROM purchase_request WHERE package_id=?))",
                        CampaignConfirmation.GROUP, CAMPAIGN_CONFIRM, product);
                db.update("DELETE e FROM outbox_event e JOIN purchase_request p ON e.biz_id=CAST(p.purchase_no AS CHAR) WHERE p.package_id=?", product);
                db.update("DELETE FROM campaign_projection_task WHERE campaign_id=?", campaign);
                db.update("DELETE FROM campaign_queue_bucket WHERE campaign_id=?", campaign);
                db.update("DELETE FROM campaign_admission_control WHERE campaign_id=?", campaign);
                db.update("DELETE FROM campaign_hold_guard WHERE campaign_id=?", campaign);
                db.update("DELETE FROM campaign_intent WHERE campaign_id=?", campaign);
                db.update("DELETE FROM campaign_stock_flow WHERE campaign_id=?", campaign);
                db.update("DELETE FROM campaign_reservation WHERE campaign_id=?", campaign);
                db.update("DELETE FROM campaign_user_quota WHERE campaign_id=?", campaign);
                db.update("DELETE FROM purchase_request WHERE package_id=?", product);
                db.update("DELETE FROM campaign WHERE campaign_id=?", campaign);
                db.update("DELETE FROM campaign_runtime WHERE campaign_id=?", campaign);
                db.update("DELETE FROM credit_package WHERE package_id=?", product);
            }
        } finally {
            if (source != null) source.close();
            if (redisTemplate != null) {
                var keys = redisTemplate.keys(namespace + "*");
                if (keys != null && !keys.isEmpty()) redisTemplate.delete(keys);
            }
            if (redisConnection != null) redisConnection.destroy();
            if (queueDir != null) FileBackedMessageChannel.deleteTree(queueDir);
            meters.close();
        }
    }

    @Test
    void reconstructsSinglePurchaseTimelineSeparatesBatchFromOrderWaitAndKeepsBusinessIdsOutOfMetricTags() throws Exception {
        var quote = new PurchaseController.Purchase("SECKILL", Long.toString(product), Long.toString(campaign), 1L, 45L);
        var p1 = purchases.submit(user1, "obs-1", quote);
        var p2 = purchases.submit(user2, "obs-2", quote);
        String purchaseNo1 = p1.purchaseNo();
        String res1 = db.queryForObject("SELECT reservation_id FROM campaign_intent WHERE purchase_no=?", String.class, id(purchaseNo1));

        // Seed the 2 confirm events into one batch so CampaignConfirmation runs confirmBatch (1 batch tx for 2 orders).
        var confirmRows = db.query("""
                SELECT event_id, topic, biz_id, payload
                  FROM outbox_event
                 WHERE topic=? AND biz_id IN (?,?)
                 ORDER BY created_at, event_id
                """, (r, i) -> new FileBackedMessageChannel.SeedMessage(
                r.getString(1), r.getString(2), r.getString(3), r.getString(4), System.currentTimeMillis() - 15),
                CAMPAIGN_CONFIRM, p1.purchaseNo(), p2.purchaseNo());
        assertEquals(2, confirmRows.size());
        FileBackedMessageChannel.seed(queueDir, confirmRows);

        try (var channel = new FileBackedMessageChannel(queueDir, 5_000);
             var runner = confirmation.startRunner(channel, 1)) {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (channel.snapshot().ackedCount() < 2) {
                assertTrue(System.nanoTime() < deadline, "Batch confirmation did not finish in time");
                Thread.sleep(25);
            }
        }

        // Verify separation of batch transaction count (1) vs per-order wait sample count (2).
        assertEquals(1, meters.get("ai.campaign.confirm.transaction").timer().count());
        assertEquals(2, meters.get("ai.campaign.confirm.order.wait").tag("path", "batch").timer().count());
        assertEquals(1.0, meters.get("ai.campaign.confirm.tx.attempts").tag("path", "batch").tag("retry", "false").counter().count());
        assertEquals(1.0, meters.get("ai.campaign.confirm.tx.outcome").tag("path", "batch").tag("outcome", "committed").counter().count());
        assertEquals(2.0, meters.get("ai.campaign.confirm.ack").tag("outcome", "ok").counter().count());
        assertEquals(2, meters.get("ai.campaign.confirm.receive.to.ack").tag("path", "batch").timer().count());

        // Verify OutboxBacklogMetrics excludes future-scheduled PENDING rows.
        String dueEv = UUID.randomUUID().toString();
        String futureEv = UUID.randomUUID().toString();
        extraOutboxIds.add(dueEv);
        extraOutboxIds.add(futureEv);
        db.update("""
                INSERT INTO outbox_event(event_id,topic,biz_id,payload,state,next_send_at)
                VALUES (?,?,?,?, 'PENDING', UTC_TIMESTAMP(3) - INTERVAL 5 SECOND)
                """, dueEv, EXPIRE, "1001", "{}");
        db.update("""
                INSERT INTO outbox_event(event_id,topic,biz_id,payload,state,next_send_at)
                VALUES (?,?,?,?, 'PENDING', UTC_TIMESTAMP(3) + INTERVAL 10 MINUTE)
                """, futureEv, EXPIRE, "1002", "{}");
        var backlog = new OutboxBacklogMetrics(db, meters);
        backlog.sample();
        assertEquals(1.0, meters.get("ai.outbox.backlog.count").tag("topic", EXPIRE).tag("state", "PENDING").gauge().value());
        assertTrue(meters.get("ai.outbox.backlog.oldest.seconds").tag("topic", EXPIRE).tag("state", "PENDING").gauge().value() >= 4.0);

        // Progress p1 across Order -> Pay -> Paid -> Campaign SOLD -> Creation GRANT -> Order fulfillment receipt.
        String createEventId = db.queryForObject(
                "SELECT event_id FROM outbox_event WHERE topic=? AND biz_id=?", String.class, CREATE, purchaseNo1);
        db.update("UPDATE outbox_event SET state='SENT' WHERE event_id=?", createEventId);
        createdOrderNo = newId();
        long ono = id(createdOrderNo);
        String snapshotJson = db.queryForObject("SELECT snapshot FROM purchase_request WHERE purchase_no=?",
                String.class, id(purchaseNo1));

        Thread.sleep(15);
        db.update("INSERT INTO ai_order_db.consumed_event(consumer_group,event_id) VALUES ('order-create',?)", createEventId);
        db.update("""
                INSERT INTO ai_order_db.orders(order_no,purchase_no,user_id,order_type,reservation_id,snapshot,amount_fen,credits,status,fulfillment_status,expire_at)
                VALUES (?,?,?,'SECKILL',?,?,45,20,'PENDING_PAYMENT','NONE',UTC_TIMESTAMP(3)+INTERVAL 15 MINUTE)
                """, ono, id(purchaseNo1), user1, id(res1), snapshotJson);

        Thread.sleep(15);
        db.update("""
                INSERT INTO ai_pay_db.payment(order_no,payment_no,channel,channel_trade_no,amount_fen,expire_at,status)
                VALUES (?,?,'MOCK',?,45,UTC_TIMESTAMP(3)+INTERVAL 15 MINUTE,'PAID')
                """, ono, id(newId()), "mock-" + createdOrderNo);
        db.update("""
                INSERT INTO ai_pay_db.outbox_event(event_id,topic,biz_id,payload,state)
                VALUES (?,?,?,?, 'SENT')
                """, UUID.randomUUID().toString(), CONFIRMED, createdOrderNo, "{}");

        Thread.sleep(15);
        db.update("""
                UPDATE ai_order_db.orders SET status='PAID',fulfillment_status='PENDING',paid_at=UTC_TIMESTAMP(3)
                 WHERE order_no=?
                """, ono);
        db.update("""
                INSERT INTO ai_order_db.outbox_event(event_id,topic,biz_id,payload,state)
                VALUES (?,?,?,?, 'SENT')
                """, UUID.randomUUID().toString(), PAID, createdOrderNo, "{}");

        Thread.sleep(15);
        // Apply Campaign SOLD via real ReservationEvents.observe() to record ai.campaign.reservation.terminal timer.
        tx.executeWithoutResult(s -> reservationEvents.observe(new ReservationEvents.Evidence(
                id(res1), ono, id(purchaseNo1), user1, 20L, 45L, true)));
        assertEquals(1, meters.get("ai.campaign.reservation.terminal")
                .tag("action", "sold").tag("source", "recovery").tag("outcome", "applied").timer().count());

        // Apply Credit GRANT + receipt outbox + Order fulfillment receipt.
        db.update("INSERT INTO ai_creation_db.credit_account(user_id,available,frozen,granted,consumed) VALUES (?,20,0,20,0)", user1);
        db.update("""
                INSERT INTO ai_creation_db.credit_ledger(ledger_id,user_id,biz_type,biz_id,action,delta_available,delta_frozen,delta_consumed)
                VALUES (?,?,'ORDER',?,'GRANT',20,0,0)
                """, id(newId()), user1, ono);
        String grantOutboxId = UUID.randomUUID().toString();
        db.update("""
                INSERT INTO ai_creation_db.outbox_event(event_id,topic,biz_id,payload,state)
                VALUES (?,?,?,?, 'SENT')
                """, grantOutboxId, GRANTED, createdOrderNo, "{}");
        Thread.sleep(15);
        db.update("UPDATE ai_order_db.orders SET fulfillment_status='GRANTED' WHERE order_no=?", ono);
        db.update("INSERT INTO ai_order_db.consumed_event(consumer_group,event_id) VALUES ('order-fulfillment',?)", grantOutboxId);

        // Reconstruct ordered UTC timeline using the same cross-schema join as Inspect-PurchaseTimeline.py.
        var row = db.queryForMap("""
                SELECT
                    i.accepted_at,
                    cc.processed_at AS confirm_consumed_at,
                    r.created_at AS reservation_created_at,
                    o.created_at AS order_created_at,
                    pay.created_at AS payment_created_at,
                    o.paid_at AS order_paid_at,
                    fsell.created_at AS stock_sold_at,
                    gl.created_at AS credit_granted_at,
                    of_con.processed_at AS fulfillment_consumed_at
                FROM ai_campaign_db.purchase_request p
                JOIN ai_campaign_db.campaign_intent i ON i.purchase_no = p.purchase_no
                JOIN ai_campaign_db.outbox_event ce_out ON ce_out.topic='ai-campaign-confirm' AND ce_out.biz_id=CAST(p.purchase_no AS CHAR)
                JOIN ai_campaign_db.consumed_event cc ON cc.consumer_group='campaign-confirm' AND cc.event_id=ce_out.event_id
                JOIN ai_campaign_db.campaign_reservation r ON r.purchase_no = p.purchase_no
                JOIN ai_order_db.orders o ON o.purchase_no = p.purchase_no
                JOIN ai_pay_db.payment pay ON pay.order_no = o.order_no
                JOIN ai_campaign_db.campaign_stock_flow fsell ON fsell.reservation_id = r.reservation_id AND fsell.operation='SELL'
                JOIN ai_creation_db.credit_ledger gl ON gl.biz_type='ORDER' AND gl.biz_id=o.order_no AND gl.action='GRANT'
                JOIN ai_creation_db.outbox_event gr_out ON gr_out.topic='ai-credit-granted' AND gr_out.biz_id=CAST(o.order_no AS CHAR)
                JOIN ai_order_db.consumed_event of_con ON of_con.consumer_group='order-fulfillment' AND of_con.event_id=gr_out.event_id
                WHERE p.purchase_no=?
                """, id(purchaseNo1));

        LocalDateTime accepted = (LocalDateTime) row.get("accepted_at");
        LocalDateTime confirmConsumed = (LocalDateTime) row.get("confirm_consumed_at");
        LocalDateTime reserved = (LocalDateTime) row.get("reservation_created_at");
        LocalDateTime orderCreated = (LocalDateTime) row.get("order_created_at");
        LocalDateTime paymentCreated = (LocalDateTime) row.get("payment_created_at");
        LocalDateTime orderPaid = (LocalDateTime) row.get("order_paid_at");
        LocalDateTime stockSold = (LocalDateTime) row.get("stock_sold_at");
        LocalDateTime creditGranted = (LocalDateTime) row.get("credit_granted_at");
        LocalDateTime fulfilled = (LocalDateTime) row.get("fulfillment_consumed_at");

        assertAll(
                () -> assertNotNull(accepted),
                () -> assertFalse(confirmConsumed.isBefore(accepted)),
                () -> assertFalse(reserved.isBefore(accepted)),
                () -> assertFalse(orderCreated.isBefore(reserved)),
                () -> assertFalse(paymentCreated.isBefore(orderCreated)),
                () -> assertFalse(orderPaid.isBefore(paymentCreated)),
                () -> assertFalse(stockSold.isBefore(orderPaid)),
                () -> assertFalse(creditGranted.isBefore(orderPaid)),
                () -> assertFalse(fulfilled.isBefore(creditGranted))
        );

        long totalMs = Duration.between(accepted, fulfilled).toMillis();
        System.out.printf("TIMELINE sampleCount=1 acceptToFulfillMs=%d batchTxCount=%d orderWaitCount=%d%n",
                totalMs,
                meters.get("ai.campaign.confirm.transaction").timer().count(),
                meters.get("ai.campaign.confirm.order.wait").tag("path", "batch").timer().count());

        // Strict metric cardinality guard: NO business IDs may ever appear in any Micrometer tag key or value.
        Set<String> forbiddenValues = Set.of(
                purchaseNo1, p2.purchaseNo(), res1, createdOrderNo,
                Long.toString(campaign), Long.toString(user1), Long.toString(user2),
                createEventId, confirmRows.get(0).eventId(), confirmRows.get(1).eventId());
        Set<String> forbiddenKeys = Set.of(
                "purchaseNo", "purchase_no", "reservationId", "reservation_id",
                "orderNo", "order_no", "userId", "user_id", "campaignId", "campaign_id", "eventId", "event_id");
        for (Meter meter : meters.getMeters()) {
            for (Tag tag : meter.getId().getTags()) {
                assertFalse(forbiddenKeys.contains(tag.getKey()),
                        "Forbidden high-cardinality tag key " + tag.getKey() + " on " + meter.getId().getName());
                assertFalse(forbiddenValues.contains(tag.getValue()),
                        "Business ID leaked into tag " + tag.getKey() + "=" + tag.getValue() + " on " + meter.getId().getName());
            }
        }
    }

    private static final class SimpleObjectProvider<T> implements org.springframework.beans.factory.ObjectProvider<T> {
        private final T instance;

        SimpleObjectProvider(T instance) { this.instance = instance; }

        @Override public T getObject(Object... args) { return instance; }
        @Override public T getIfAvailable() { return instance; }
        @Override public T getIfUnique() { return instance; }
        @Override public T getObject() { return instance; }
    }
}
