package com.lingcanvas.ai.outbox;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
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
 * Samples due Outbox backlog counts and oldest ages per bounded service, topic, and state.
 * Future-scheduled rows (next_send_at > UTC_TIMESTAMP(3)) are excluded from PENDING due backlog
 * and exposed separately via ai.outbox.scheduled.future.count.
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
    private final String service;
    private final Map<Key, AtomicLong> counts = new ConcurrentHashMap<>();
    private final Map<Key, AtomicLong> oldestSeconds = new ConcurrentHashMap<>();
    private final Map<String, AtomicLong> futureScheduledCounts = new ConcurrentHashMap<>();
    private final Map<String, AtomicLong> brokerDelayPendingCounts = new ConcurrentHashMap<>();

    public OutboxBacklogMetrics(JdbcTemplate jdbc, MeterRegistry meters) {
        this(jdbc, meters, "other");
    }

    public OutboxBacklogMetrics(JdbcTemplate jdbc, MeterRegistry meters, String serviceName) {
        this.jdbc = jdbc;
        this.meters = meters;
        this.service = boundedService(serviceName);
    }

    static String boundedTopic(String topic) {
        return topic != null && KNOWN_TOPICS.contains(topic) ? topic : "other";
    }

    static String boundedService(String applicationName) {
        if (applicationName == null || applicationName.isBlank()) return "other";
        String lower = applicationName.toLowerCase(Locale.ROOT);
        if (lower.contains("campaign")) return "campaign";
        if (lower.contains("order")) return "order";
        if (lower.contains("pay")) return "pay";
        if (lower.contains("creation")) return "creation";
        return "other";
    }

    @Scheduled(fixedDelayString = "${ai.outbox.metrics-ms:5000}")
    public void sample() {
        try {
            var nextCounts = new HashMap<Key, Long>();
            var nextAges = new HashMap<Key, Long>();
            var nextFuture = new HashMap<String, Long>();
            var nextBrokerDelay = new HashMap<String, Long>();

            jdbc.query("""
                    SELECT topic, state, COUNT(*),
                           COALESCE(TIMESTAMPDIFF(SECOND, MIN(CASE WHEN state='FAILED' THEN created_at ELSE next_send_at END), UTC_TIMESTAMP(3)), 0),
                           COALESCE(SUM(CASE WHEN state='PENDING' AND deliver_at IS NOT NULL AND deliver_at>UTC_TIMESTAMP(3) THEN 1 ELSE 0 END), 0)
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
                long delayed = rs.getLong(5);
                if (delayed > 0) {
                    nextBrokerDelay.merge(topic, delayed, Long::sum);
                }
            });

            jdbc.query("""
                    SELECT topic, COUNT(*)
                      FROM outbox_event
                     WHERE state='PENDING' AND next_send_at>UTC_TIMESTAMP(3)
                     GROUP BY topic
                    """, rs -> {
                String topic = boundedTopic(rs.getString(1));
                nextFuture.merge(topic, rs.getLong(2), Long::sum);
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

            for (var entry : futureScheduledCounts.entrySet()) {
                entry.getValue().set(nextFuture.getOrDefault(entry.getKey(), 0L));
            }
            for (var entry : nextFuture.entrySet()) {
                registerFuture(entry.getKey());
                futureScheduledCounts.get(entry.getKey()).set(entry.getValue());
            }

            for (var entry : brokerDelayPendingCounts.entrySet()) {
                entry.getValue().set(nextBrokerDelay.getOrDefault(entry.getKey(), 0L));
            }
            for (var entry : nextBrokerDelay.entrySet()) {
                registerBrokerDelay(entry.getKey());
                brokerDelayPendingCounts.get(entry.getKey()).set(entry.getValue());
            }
        } catch (DataAccessException deferred) {
            LOG.debug("Outbox backlog metric sample deferred ({})", deferred.getClass().getSimpleName());
        }
    }

    private void register(Key key) {
        counts.computeIfAbsent(key, k -> {
            var value = new AtomicLong();
            meters.gauge("ai.outbox.backlog.count",
                    Tags.of("service", service, "topic", k.topic(), "state", k.state()), value);
            return value;
        });
        oldestSeconds.computeIfAbsent(key, k -> {
            var value = new AtomicLong();
            meters.gauge("ai.outbox.backlog.oldest.seconds",
                    Tags.of("service", service, "topic", k.topic(), "state", k.state()), value);
            return value;
        });
    }

    private void registerFuture(String topic) {
        futureScheduledCounts.computeIfAbsent(topic, t -> {
            var value = new AtomicLong();
            meters.gauge("ai.outbox.scheduled.future.count",
                    Tags.of("service", service, "topic", t), value);
            return value;
        });
    }

    private void registerBrokerDelay(String topic) {
        brokerDelayPendingCounts.computeIfAbsent(topic, t -> {
            var value = new AtomicLong();
            meters.gauge("ai.outbox.broker_delay.pending.count",
                    Tags.of("service", service, "topic", t), value);
            return value;
        });
    }
}
