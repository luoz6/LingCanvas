package com.lingcanvas.ai.outbox;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

public final class LocalEvents {
    public record Envelope(String eventId, int schemaVersion, String bizId, String occurredAt,
                           String traceId, Object payload) {}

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

    /** Handler must use this service's database. Acknowledge MQ only after this method returns. */
    public void consumeOnce(String group, String eventId, Runnable handler) {
        tx.executeWithoutResult(status -> {
            try {
                jdbc.update("INSERT INTO consumed_event(consumer_group,event_id) VALUES (?,?)", group, eventId);
            } catch (DuplicateKeyException replay) {
                return;
            }
            handler.run();
        });
    }
}
