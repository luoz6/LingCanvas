package com.lingcanvas.ai.outbox;

import com.lingcanvas.ai.mq.RocketTransport;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@EnabledIfEnvironmentVariable(named = "AI_CREATION_TEST_PORT", matches = "[0-9]+")
class OutboxMetricsStageETest {
    private JdbcTemplate db;
    private TransactionTemplate tx;
    private SimpleMeterRegistry meters;
    private final java.util.List<String> eventIds = new java.util.ArrayList<>();

    @BeforeEach
    void setUp() {
        var ds = new DriverManagerDataSource(
                "jdbc:mysql://127.0.0.1:" + System.getenv("AI_CREATION_TEST_PORT")
                        + "/ai_order_db?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&allowPublicKeyRetrieval=true&useSSL=false",
                "task_test", System.getenv("AI_CREATION_TEST_PASSWORD"));
        db = new JdbcTemplate(ds);
        tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        meters = new SimpleMeterRegistry();
    }

    @AfterEach
    void tearDown() {
        for (String id : eventIds) {
            db.update("DELETE FROM outbox_event WHERE event_id=?", id);
        }
        meters.close();
    }

    private String insert(String topic, String state, LocalDateTime nextSendAt, LocalDateTime deliverAt, LocalDateTime createdAt) {
        String id = UUID.randomUUID().toString();
        eventIds.add(id);
        db.update("""
                INSERT INTO outbox_event(event_id,topic,biz_id,payload,deliver_at,state,next_send_at,created_at)
                VALUES (?,?,'9999001',JSON_OBJECT('eventId',?,'schemaVersion',1,'bizId','9999001','traceId','e02','payload',JSON_OBJECT('orderNo','9999001')),?,?,?,?)
                """, id, topic, id, deliverAt, state, nextSendAt, createdAt);
        return id;
    }

    @Test
    void e02_excludesFutureScheduledFromDueBacklogAndTagsMetricsByServiceAndTopic() throws Exception {
        LocalDateTime now = db.queryForObject("SELECT UTC_TIMESTAMP(3)", LocalDateTime.class);

        // 1. Future-scheduled PENDING (next_send_at = +10m): MUST NOT be counted in due backlog!
        insert("ai-order-paid", "PENDING", now.plusMinutes(10), null, now.minusSeconds(2));
        // 2. Due immediate PENDING (ai-order-paid, 20s old)
        String duePaidId = insert("ai-order-paid", "PENDING", now.minusSeconds(20), null, now.minusSeconds(20));
        // 3. Due broker-delay PENDING (ai-order-expire with deliver_at = +15m, next_send_at = -10s -> due for broker handoff)
        insert("ai-order-expire", "PENDING", now.minusSeconds(10), now.plusMinutes(15), now.minusSeconds(10));
        // 4. FAILED event (ai-order-closed, 35s old)
        insert("ai-order-closed", "FAILED", now.plusMinutes(5), null, now.minusSeconds(35));

        var backlog = new OutboxBacklogMetrics(db, meters, "lingcanvas-ai-order-service");
        backlog.sample();

        // Due PENDING for ai-order-paid is 1 (future-scheduled row excluded!).
        assertEquals(1.0, meters.get("ai.outbox.backlog.count")
                .tag("service", "order").tag("topic", "ai-order-paid").tag("state", "PENDING").gauge().value());
        assertTrue(meters.get("ai.outbox.backlog.oldest.seconds")
                .tag("service", "order").tag("topic", "ai-order-paid").tag("state", "PENDING").gauge().value() >= 18.0);
        // Future-scheduled row is explicitly tracked in separate gauge!
        assertEquals(1.0, meters.get("ai.outbox.scheduled.future.count")
                .tag("service", "order").tag("topic", "ai-order-paid").gauge().value());

        // Broker-delayed EXPIRE row is due for handoff to RocketMQ AND tracked separately in broker_delay.pending.count!
        assertEquals(1.0, meters.get("ai.outbox.backlog.count")
                .tag("service", "order").tag("topic", "ai-order-expire").tag("state", "PENDING").gauge().value());
        assertEquals(1.0, meters.get("ai.outbox.broker_delay.pending.count")
                .tag("service", "order").tag("topic", "ai-order-expire").gauge().value());

        // FAILED ai-order-closed tracked with service=order.
        assertEquals(1.0, meters.get("ai.outbox.backlog.count")
                .tag("service", "order").tag("topic", "ai-order-closed").tag("state", "FAILED").gauge().value());
        assertTrue(meters.get("ai.outbox.backlog.oldest.seconds")
                .tag("service", "order").tag("topic", "ai-order-closed").tag("state", "FAILED").gauge().value() >= 33.0);

        // Verify OutboxRelay records per-service & per-topic claim.age.topic, publish.topic, and send.wait.
        var transport = mock(RocketTransport.class);
        try (var relay = new OutboxRelay(db, tx, transport, keys -> Map.of(), meters, 1, 1, 1, "lingcanvas-ai-order-service")) {
            var batch = relay.claim(1, false, false);
            assertEquals(1, batch.events().size());
            assertEquals(duePaidId, batch.events().get(0).id());
            relay.send(batch.events().get(0));

            assertEquals(1L, meters.get("ai.outbox.claim.age.topic")
                    .tag("service", "order").tag("topic", "ai-order-paid").timer().count());
            assertEquals(1L, meters.get("ai.outbox.send.wait")
                    .tag("service", "order").tag("topic", "ai-order-paid").timer().count());
            assertEquals(1.0, meters.get("ai.outbox.publish.topic")
                    .tag("service", "order").tag("topic", "ai-order-paid").tag("outcome", "sent").counter().count());
        }

        // Confirm zero business IDs in any meter tag.
        meters.forEachMeter(m -> m.getId().getTags().forEach(t ->
                assertFalse(t.getValue().contains("9999001"), "Business ID leaked into meter: " + m.getId())));
    }
}
