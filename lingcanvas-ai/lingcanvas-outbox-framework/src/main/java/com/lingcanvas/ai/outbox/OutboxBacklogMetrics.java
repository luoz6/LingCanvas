package com.lingcanvas.ai.outbox;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Samples due Outbox backlog counts and oldest ages per bounded topic and state.
 * Future-scheduled rows (next_send_at > UTC_TIMESTAMP(3)) are excluded from PENDING due backlog.
 */
public final class OutboxBacklogMetrics {
    private static final Logger LOG = LoggerFactory.getLogger(OutboxBacklogMetrics.class);
    static final Set<String> KNOWN_TOPICS = Set.of(
            "ai-campaign-confirm",
            "ai-order-create",
            "ai-order-create-probe",
            "ai-order-terminate",
            "ai-order-expire",
            "ai-payment-close-requested",
            "ai-payment-closed",
            "ai-order-closed",
            "ai-payment-confirmed",
            "ai-order-paid",
            "ai-credit-granted",
            "ai-task-ready"
    );
    private static final List<String> STATES = List.of("PENDING", "SENDING", "FAILED");

    private record Key(String topic, String state) {}

    private final JdbcTemplate jdbc;
    private final MeterRegistry meters;
    private final Map<Key, AtomicLong> counts = new ConcurrentHashMap<>();
    private final Map<Key, AtomicLong> oldestSeconds = new ConcurrentHashMap<>();

    public OutboxBacklogMetrics(JdbcTemplate jdbc, MeterRegistry meters) {
        this.jdbc = jdbc;
        this.meters = meters;
    }

    static String boundedTopic(String topic) {
        return topic != null && KNOWN_TOPICS.contains(topic) ? topic : "other";
    }

    @Scheduled(fixedDelayString = "${ai.outbox.metrics-ms:5000}")
    public void sample() {
        try {
            var nextCounts = new java.util.HashMap<Key, Long>();
            var nextAges = new java.util.HashMap<Key, Long>();
            jdbc.query("""
                    SELECT topic, state, COUNT(*),
                           COALESCE(TIMESTAMPDIFF(SECOND, MIN(CASE WHEN state='FAILED' THEN created_at ELSE next_send_at END), UTC_TIMESTAMP(3)), 0)
                      FROM outbox_event
                     WHERE (state='PENDING' AND next_send_at<=UTC_TIMESTAMP(3))
                        OR state='SENDING'
                        OR state='FAILED'
                     GROUP BY topic, state
                    """, rs -> {
                String topic = boundedTopic(rs.getString(1));
                String state = rs.getString(2);
                if (!STATES.contains(state)) return;
                Key key = new Key(topic, state);
                nextCounts.merge(key, rs.getLong(3), Long::sum);
                long age = Math.max(0L, rs.getLong(4));
                nextAges.merge(key, age, Math::max);
            });
            for (var entry : counts.entrySet()) {
                entry.getValue().set(nextCounts.getOrDefault(entry.getKey(), 0L));
            }
            for (var entry : oldestSeconds.entrySet()) {
                entry.getValue().set(nextAges.getOrDefault(entry.getKey(), 0L));
            }
            for (var entry : nextCounts.entrySet()) {
                register(entry.getKey());
                counts.get(entry.getKey()).set(entry.getValue());
                oldestSeconds.get(entry.getKey()).set(nextAges.getOrDefault(entry.getKey(), 0L));
            }
        } catch (DataAccessException deferred) {
            LOG.debug("Outbox backlog metric sample deferred ({})", deferred.getClass().getSimpleName());
        }
    }

    private void register(Key key) {
        counts.computeIfAbsent(key, k -> {
            var value = new AtomicLong();
            meters.gauge("ai.outbox.backlog.count", Tags.of("topic", k.topic(), "state", k.state()), value);
            return value;
        });
        oldestSeconds.computeIfAbsent(key, k -> {
            var value = new AtomicLong();
            meters.gauge("ai.outbox.backlog.oldest.seconds", Tags.of("topic", k.topic(), "state", k.state()), value);
            return value;
        });
    }
}
