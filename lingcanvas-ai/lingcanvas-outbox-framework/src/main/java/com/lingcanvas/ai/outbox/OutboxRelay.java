package com.lingcanvas.ai.outbox;

import com.lingcanvas.ai.mq.RocketTransport;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

public final class OutboxRelay implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(OutboxRelay.class);
    private final String owner = UUID.randomUUID().toString();
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final RocketTransport transport;
    // Keep at most one pending wake-up. Dropped signals are covered by the periodic scan.
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(1), r -> new Thread(r, "ai-outbox"), new ThreadPoolExecutor.DiscardPolicy());

    private static final int BATCH_SIZE = 8;
    private static final int MAX_ATTEMPTS = 10;
    private volatile List<Event> currentBatch = List.of();
    record Event(String id, String topic, String key, String json, Instant deliverAt, long version, int attempt) {}

    OutboxRelay(JdbcTemplate jdbc, TransactionTemplate tx, RocketTransport transport) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(tx.getTransactionManager());
        this.tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.transport = transport;
    }

    @Scheduled(fixedDelayString = "${ai.outbox.scan-ms:2000}")
    public void wake() {
        worker.execute(() -> {
            try {
                for (int i = 0; i < 64 && !worker.isShutdown();) {
                    var batch = claim();
                    if (batch.isEmpty()) return;
                    currentBatch = batch;
                    int started = 0;
                    try {
                        while (started < batch.size() && !worker.isShutdown()) {
                            send(batch.get(started++));
                            i++;
                        }
                    } finally {
                        currentBatch = List.of();
                        // Covers shutdown during claim and exceptions partway through the batch.
                        if (started < batch.size()) releaseUnstarted(batch.subList(started,batch.size()));
                    }
                }
                if (!worker.isShutdown()) wake();
            } catch (RuntimeException e) {
                LOG.error("Outbox scan failed, will retry", e);
            }
        });
    }

    // Scan separate ordered indexes. An OR + filesort can lock the entire backlog before LIMIT.
    List<Event> claim() {
        return tx.execute(status -> {
            var batch = new ArrayList<Event>(BATCH_SIZE);
            for (Event event : select(true, BATCH_SIZE / 2)) {
                if (event.attempt() <= MAX_ATTEMPTS) {
                    batch.add(event);
                    continue;
                }
                // Already locked. A missing acknowledgement does not prove that delivery failed.
                jdbc.update("""
                        UPDATE outbox_event SET state='FAILED',owner=NULL,lease_until=NULL,
                               last_error='LEASE_EXPIRED_OUTCOME_UNKNOWN',
                               next_send_at=UTC_TIMESTAMP(3)+INTERVAL 300 SECOND
                         WHERE event_id=? AND state='SENDING' AND lease_until<=UTC_TIMESTAMP(3)
                        """,event.id());
                LOG.error("Outbox FAILED after lease expiry topic={} event={} attempts={}",
                        event.topic(),event.id(),event.attempt()-1);
            }
            // Explicit business compensation and audited manual retries enter via PENDING.
            batch.addAll(select(false, BATCH_SIZE - batch.size()));
            if (!batch.isEmpty()) {
                jdbc.batchUpdate("""
                        UPDATE outbox_event SET state='SENDING', owner=?, lease_version=?,
                               lease_until=UTC_TIMESTAMP(3)+INTERVAL 60 SECOND
                         WHERE event_id=?
                        """, batch, BATCH_SIZE, (stmt, e) -> {
                    stmt.setString(1, owner);
                    stmt.setLong(2, e.version());
                    stmt.setString(3, e.id());
                });
            }
            return batch;
        });
    }

    private List<Event> select(boolean expired, int limit) {
        String range = expired ? """
                FORCE INDEX (ix_lease) WHERE state='SENDING' AND lease_until<=UTC_TIMESTAMP(3)
                ORDER BY lease_until,event_id
                """ : """
                FORCE INDEX (ix_ready) WHERE state='PENDING' AND next_send_at<=UTC_TIMESTAMP(3)
                ORDER BY next_send_at,event_id
                """;
        return jdbc.query("""
                SELECT event_id,topic,biz_id,payload,deliver_at,lease_version,attempts FROM outbox_event
                """ + range + " LIMIT ? FOR UPDATE SKIP LOCKED", (rs, i) -> {
            LocalDateTime time = rs.getObject("deliver_at", LocalDateTime.class);
            return new Event(rs.getString("event_id"), rs.getString("topic"), rs.getString("biz_id"),
                    rs.getString("payload"), time == null ? null : time.toInstant(ZoneOffset.UTC),
                    rs.getLong("lease_version") + 1, rs.getInt("attempts") + 1);
        },limit);
    }

    private int updateOwned(Event event, String sql, Object... args) {
        return tx.execute(status -> {
            // MySQL fixes UTC_TIMESTAMP at statement start. Wait for the row lock first,
            // then evaluate the lease in a separate statement using a fresh database time.
            var locked = jdbc.queryForList("""
                    SELECT event_id FROM outbox_event WHERE event_id=? AND state='SENDING'
                       AND owner=? AND lease_version=? FOR UPDATE
                    """,String.class,event.id(),owner,event.version());
            if (locked.isEmpty()) return 0;
            return jdbc.update(sql,args);
        });
    }

    void send(Event event) {
        // A slow send ahead of this row may have exhausted its lease. Count only started attempts.
        if (updateOwned(event,"""
                UPDATE outbox_event SET attempts=attempts+1,lease_until=UTC_TIMESTAMP(3)+INTERVAL 60 SECOND
                 WHERE event_id=? AND state='SENDING' AND owner=? AND lease_version=?
                   AND lease_until>UTC_TIMESTAMP(3) AND attempts=?
                """,event.id(),owner,event.version(),event.attempt()-1)!=1) return;
        try {
            transport.publish(event.topic(), event.key(), event.json().getBytes(StandardCharsets.UTF_8),
                    event.deliverAt());
        } catch (Exception failure) {
            LOG.warn("RocketMQ publish failed for {}", event.id(), failure);
            int changed = updateOwned(event,"""
                    UPDATE outbox_event SET state=IF(attempts >= ?,'FAILED','PENDING'),
                           next_send_at=TIMESTAMPADD(SECOND, LEAST(300, POW(2, attempts)), UTC_TIMESTAMP(3)),
                           owner=NULL, lease_until=NULL, last_error=?
                     WHERE event_id=? AND state='SENDING' AND owner=? AND lease_version=? AND lease_until>UTC_TIMESTAMP(3)
                    """, MAX_ATTEMPTS, failure.getClass().getSimpleName(), event.id(), owner, event.version());
            if (changed == 1 && event.attempt() >= MAX_ATTEMPTS) {
                LOG.error("Outbox FAILED topic={} event={} attempts={}", event.topic(), event.id(), event.attempt());
            }
            return;
        }
        int changed = updateOwned(event,"""
                UPDATE outbox_event SET state='SENT', owner=NULL, lease_until=NULL, last_error=NULL
                 WHERE event_id=? AND state='SENDING' AND owner=? AND lease_version=? AND lease_until>UTC_TIMESTAMP(3)
                """, event.id(), owner, event.version());
        if (changed==0) LOG.warn("Ignoring late acknowledgement event={} version={}",event.id(),event.version());
    }

    private void releaseUnstarted(List<Event> batch) {
        // A committed send claim has already incremented attempts, including an in-flight publish.
        try {
            for (var event : batch) {
                updateOwned(event,"""
                        UPDATE outbox_event SET state='PENDING',owner=NULL,lease_until=NULL
                         WHERE event_id=? AND state='SENDING' AND owner=? AND lease_version=?
                           AND attempts=? AND lease_until>UTC_TIMESTAMP(3)
                        """,event.id(),owner,event.version(),event.attempt()-1);
            }
        } catch (RuntimeException failure) {
            LOG.warn("Unreleased events will be recovered at lease expiry",failure);
        }
    }

    @Override
    public void close() throws InterruptedException {
        worker.shutdown();
        releaseUnstarted(currentBatch);
        if (!worker.awaitTermination(10, TimeUnit.SECONDS)) worker.shutdownNow();
    }
}
