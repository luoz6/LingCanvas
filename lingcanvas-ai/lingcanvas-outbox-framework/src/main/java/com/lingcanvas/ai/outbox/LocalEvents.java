package com.lingcanvas.ai.outbox;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

public final class LocalEvents {
    public record Envelope(String eventId, int schemaVersion, String bizId, String occurredAt,
                           String traceId, Object payload) {}
    public record BatchItem(String bizId, String traceId, Object payload, Instant deliverAt) {}
    public record BatchClaimResult(Set<String> claimed, Set<String> alreadyConsumed) {}

    /** Raised when a JDBC batch update returns unexpected length, unknown count (e.g. -2), or unproven zero rows. */
    public static final class BatchUpdateCountException extends RuntimeException {
        public BatchUpdateCountException(String message) { super(message); }
    }

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final OutboxRelay relay;
    private final TransactionTemplate tx;

    LocalEvents(JdbcTemplate jdbc, ObjectMapper mapper, OutboxRelay relay, TransactionTemplate tx) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.relay = relay;
        this.tx = tx;
    }

    /** Must join the caller's local business transaction. */
    public String append(String topic, String bizId, String traceId, Object payload, Instant deliverAt) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || !TransactionSynchronizationManager.isSynchronizationActive()
                || !TransactionSynchronizationManager.hasResource(jdbc.getDataSource())) {
            throw new IllegalStateException("Outbox requires a local JDBC transaction");
        }
        String id = UUID.randomUUID().toString();
        var event = new Envelope(id, 1, bizId, Instant.now().toString(), traceId, payload);
        try {
            jdbc.update("INSERT INTO outbox_event(event_id,topic,biz_id,payload,deliver_at) VALUES (?,?,?,?,?)",
                    id, topic, bizId, mapper.writeValueAsString(event),
                    deliverAt == null ? null : LocalDateTime.ofInstant(deliverAt, ZoneOffset.UTC));
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Invalid event payload", e);
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                relay.wake();
            }
        });
        return id;
    }

    /** Batch-append multiple events inside the caller's active local JDBC transaction. */
    public List<String> appendBatch(String topic, List<BatchItem> items) {
        if (items == null || items.isEmpty()) return List.of();
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || !TransactionSynchronizationManager.isSynchronizationActive()
                || !TransactionSynchronizationManager.hasResource(jdbc.getDataSource())) {
            throw new IllegalStateException("Outbox requires a local JDBC transaction");
        }
        var ids = new ArrayList<String>(items.size());
        var rows = new ArrayList<Object[]>(items.size());
        String occurred = Instant.now().toString();
        for (var item : items) {
            String id = UUID.randomUUID().toString();
            var event = new Envelope(id, 1, item.bizId(), occurred, item.traceId(), item.payload());
            try {
                rows.add(new Object[]{
                        id, topic, item.bizId(), mapper.writeValueAsString(event),
                        item.deliverAt() == null ? null : LocalDateTime.ofInstant(item.deliverAt(), ZoneOffset.UTC)
                });
            } catch (JsonProcessingException e) {
                throw new IllegalArgumentException("Invalid event payload", e);
            }
            ids.add(id);
        }
        int[] inserted = jdbc.batchUpdate("INSERT INTO outbox_event(event_id,topic,biz_id,payload,deliver_at) VALUES (?,?,?,?,?)", rows);
        verifyExactOnes("outbox_event.appendBatch", inserted, rows.size());
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                relay.wake();
            }
        });
        return ids;
    }

    /**
     * Claims consumption records in deterministic ascending event_id order inside the caller's active transaction.
     * Any unexpected array length, unknown JDBC count (e.g., Statement.SUCCESS_NO_INFO == -2), or zero-row result
     * that cannot be proven present in consumed_event raises BatchUpdateCountException to roll back and re-verify.
     */
    public BatchClaimResult claimBatch(String group, List<String> eventIds) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || !TransactionSynchronizationManager.hasResource(jdbc.getDataSource())) {
            throw new IllegalStateException("Batch consumption claim requires an active local JDBC transaction");
        }
        if (eventIds == null || eventIds.isEmpty()) {
            return new BatchClaimResult(Set.of(), Set.of());
        }
        var sorted = eventIds.stream().distinct().sorted().toList();
        var rows = new ArrayList<Object[]>(sorted.size());
        for (String eventId : sorted) {
            rows.add(new Object[]{group, eventId});
        }
        int[] counts = jdbc.batchUpdate("INSERT IGNORE INTO consumed_event(consumer_group,event_id) VALUES (?,?)", rows);
        return interpretClaimBatch(jdbc, group, sorted, counts);
    }

    public static BatchClaimResult interpretClaimBatch(JdbcTemplate jdbc, String group, List<String> sortedEventIds, int[] counts) {
        if (counts == null || counts.length != sortedEventIds.size()) {
            throw new BatchUpdateCountException("consumed_event batchUpdate length mismatch: expected="
                    + sortedEventIds.size() + " actual=" + (counts == null ? -1 : counts.length));
        }
        var claimed = new LinkedHashSet<String>(sortedEventIds.size());
        var zeros = new ArrayList<String>();
        for (int i = 0; i < sortedEventIds.size(); i++) {
            int c = counts[i];
            if (c == 1) {
                claimed.add(sortedEventIds.get(i));
            } else if (c == 0) {
                zeros.add(sortedEventIds.get(i));
            } else {
                throw new BatchUpdateCountException("consumed_event batchUpdate returned unknown count=" + c
                        + " at index=" + i);
            }
        }
        var alreadyConsumed = new LinkedHashSet<String>(zeros.size());
        if (!zeros.isEmpty()) {
            String placeholders = String.join(",", Collections.nCopies(zeros.size(), "?"));
            var args = new ArrayList<Object>(zeros.size() + 1);
            args.add(group);
            args.addAll(zeros);
            var proven = new HashSet<>(jdbc.queryForList(
                    "SELECT event_id FROM consumed_event WHERE consumer_group=? AND event_id IN (" + placeholders + ")",
                    String.class, args.toArray()));
            for (String zeroId : zeros) {
                if (!proven.contains(zeroId)) {
                    throw new BatchUpdateCountException("consumed_event zero update count could not be proven as duplicate");
                }
                alreadyConsumed.add(zeroId);
            }
        }
        return new BatchClaimResult(Collections.unmodifiableSet(claimed), Collections.unmodifiableSet(alreadyConsumed));
    }

    public static void verifyExactOnes(String operation, int[] counts, int expectedSize) {
        if (counts == null || counts.length != expectedSize) {
            throw new BatchUpdateCountException(operation + " batchUpdate length mismatch: expected="
                    + expectedSize + " actual=" + (counts == null ? -1 : counts.length));
        }
        for (int i = 0; i < expectedSize; i++) {
            if (counts[i] != 1) {
                throw new BatchUpdateCountException(operation + " batchUpdate unexpected count=" + counts[i] + " at index=" + i);
            }
        }
    }

    /** Handler must use this service's database. Acknowledge MQ only after this method returns. */
    public void consumeOnce(String group, String eventId, Runnable handler) {
        tx.executeWithoutResult(status -> {
            try {
                int changed = jdbc.update("INSERT INTO consumed_event(consumer_group,event_id) VALUES (?,?)", group, eventId);
                if (changed != 1) {
                    throw new BatchUpdateCountException("Single consumed_event insert returned unexpected count=" + changed);
                }
            } catch (DuplicateKeyException replay) {
                return;
            }
            handler.run();
        });
    }
}
