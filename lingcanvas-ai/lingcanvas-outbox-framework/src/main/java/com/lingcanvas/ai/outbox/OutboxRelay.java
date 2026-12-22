package com.lingcanvas.ai.outbox;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.lingcanvas.ai.mq.RocketTransport;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

public final class OutboxRelay implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(OutboxRelay.class);
    private static final String CONFIRM = "ai-campaign-confirm";
    private static final String CREATE = "ai-order-create";
    private static final String CREATE_PROBE = "ai-order-create-probe";
    private static final int MAX_SWEEP = 32;
    private static final int MAX_ATTEMPTS = 10;
    private static final String DEADLINE_EXPIRED = "DEADLINE_EXPIRED";
    private static final ObjectReader PURCHASE_ENVELOPE = new ObjectMapper().reader()
            .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY,DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private final String owner = UUID.randomUUID().toString();
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final RocketTransport transport;
    private final OutboxDeadlines deadlines;
    private final MeterRegistry meters;
    private final ExecutorService workers;
    private final List<Slot> slots;
    private final Semaphore database;
    private volatile boolean closed;
    private boolean started;

    record Event(String id, String topic, String key, String json, Instant deliverAt, long version, int attempt,
                 String previousOwner, String previousState, LocalDateTime createdAt, LocalDateTime deadline) {
        Event withDeadline(LocalDateTime cutoff) {
            return new Event(id,topic,key,json,deliverAt,version,attempt,previousOwner,previousState,createdAt,cutoff);
        }
    }

    private record Policy(int leaseSeconds, int timeoutSeconds, String tag) {}
    private record SendWindow(long sampledAtNanos, Long remainingMicros) {}
    record ClaimBatch(List<Event> events, boolean examinedRows) {}
    private static final Policy CONFIRM_POLICY = new Policy(8, 3, "confirm");
    private static final Policy CREATE_POLICY = new Policy(15, 5, "create");
    private static final Policy DEFAULT_POLICY = new Policy(60, 0, "other");

    OutboxRelay(JdbcTemplate jdbc, TransactionTemplate tx, RocketTransport transport,
                OutboxDeadlines deadlines, MeterRegistry meters, int senders, int dbOperations) {
        if (senders < 1 || senders > MAX_SWEEP || dbOperations < 1 || dbOperations > senders) {
            throw new IllegalArgumentException("Invalid Outbox worker or database budget");
        }
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(tx.getTransactionManager());
        this.tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.transport = transport;
        this.deadlines = deadlines;
        this.meters = meters;
        this.database = new Semaphore(dbOperations, true);
        this.workers = new ThreadPoolExecutor(senders,senders,0,TimeUnit.SECONDS,
                new SynchronousQueue<>(),r -> new Thread(r,"ai-outbox"));
        var slots = new ArrayList<Slot>(senders);
        for (int i = 0; i < senders; i++) slots.add(new Slot(senders > 1 && i == 0));
        this.slots = List.copyOf(slots);
    }

    @Scheduled(fixedDelayString = "${ai.outbox.scan-ms:2000}")
    public synchronized void wake() {
        if (closed) return;
        if (!started) {
            slots.forEach(workers::execute);
            started = true;
        }
        slots.forEach(Slot::signal);
    }

    private final class Slot implements Runnable {
        private final boolean reserved;
        private final Semaphore wake = new Semaphore(0);
        private final AtomicBoolean signalled = new AtomicBoolean();
        private boolean expiredFirst = true;

        Slot(boolean reserved) {
            this.reserved = reserved;
        }

        void signal() {
            if (signalled.compareAndSet(false, true)) wake.release();
        }

        @Override
        public void run() {
            try {
                while (!closed) {
                    wake.acquire();
                    signalled.set(false);
                    drain();
                }
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
            }
        }

        private void drain() {
            try {
                for (int i = 0; i < MAX_SWEEP && !closed; i++) {
                    var batch = claim(1, reserved, expiredFirst);
                    expiredFirst = !expiredFirst;
                    if (!batch.examinedRows()) return;
                    if (batch.events().isEmpty()) continue;
                    Event event = batch.events().get(0);
                    if (closed) {
                        releaseUnstarted(event);
                        return;
                    }
                    send(event);
                }
                if (!closed) signal();
            } catch (RuntimeException failure) {
                LOG.error("Outbox scan failed, will retry", failure);
            }
        }
    }

    // Each running slot claims one event. The only work queued by wake() is a scan signal.
    ClaimBatch claim(int limit, boolean reserved, boolean expiredFirst) {
        return inDatabase("claim", () -> tx.execute(status -> {
            int expiredLimit = limit == 1 ? (expiredFirst ? 1 : 0) : limit / 2;
            var candidates = new ArrayList<>(select(true, reserved, expiredLimit));
            candidates.addAll(select(false, reserved, limit - candidates.size()));
            if (candidates.isEmpty() && !expiredFirst) candidates.addAll(select(true, reserved, limit));
            if (candidates.isEmpty()) return new ClaimBatch(List.of(),false);

            var eligible = new ArrayList<Event>(limit);
            for (Event event : candidates) {
                String invalid = invalidPurchase(event);
                if (invalid == null) eligible.add(event);
                else failClaim(event,invalid);
            }
            var cutoffs = deadlines.find(eligible.stream().map(e -> new OutboxDeadlines.Key(e.topic(),e.key()))
                    .distinct().toList());
            var now = jdbc.queryForObject("SELECT UTC_TIMESTAMP(3)", LocalDateTime.class);
            var batch = new ArrayList<Event>(limit);
            for (Event row : eligible) {
                var resolution = cutoffs.get(new OutboxDeadlines.Key(row.topic(),row.key()));
                Event event = row.withDeadline(resolution == null ? null : resolution.deadline());
                if (resolution != null && resolution.missingBusiness()) {
                    failClaim(event,"MISSING_BUSINESS");
                } else if (CONFIRM.equals(event.topic()) && event.deadline() == null) {
                    failClaim(event, "DEADLINE_MISSING");
                } else if (event.deadline() != null && !event.deadline().isAfter(now)) {
                    failClaim(event, DEADLINE_EXPIRED);
                } else if (event.attempt() > MAX_ATTEMPTS
                        && ("SENDING".equals(event.previousState()) || CONFIRM.equals(event.topic()))) {
                    failClaim(event, "LEASE_EXPIRED_OUTCOME_UNKNOWN");
                } else {
                    var age = Duration.between(event.createdAt(),now);
                    if (!age.isNegative()) meters.timer("ai.outbox.claim.age","topic",policy(event).tag()).record(age);
                    batch.add(event);
                }
            }
            if (!batch.isEmpty()) {
                jdbc.batchUpdate("""
                        UPDATE outbox_event SET state='SENDING', owner=?, lease_version=?,
                               lease_until=TIMESTAMPADD(SECOND,?,UTC_TIMESTAMP(3))
                         WHERE event_id=? AND lease_version=? AND owner <=> ? AND state=?
                        """, batch, MAX_SWEEP, (stmt, e) -> {
                    stmt.setString(1, owner);
                    stmt.setLong(2, e.version());
                    stmt.setInt(3, policy(e).leaseSeconds());
                    stmt.setString(4, e.id());
                    stmt.setLong(5, e.version()-1);
                    stmt.setString(6, e.previousOwner());
                    stmt.setString(7, e.previousState());
                });
            }
            return new ClaimBatch(batch,true);
        }));
    }

    private String invalidPurchase(Event event) {
        if (policy(event) == DEFAULT_POLICY) return null;
        try {
            long number = Long.parseLong(event.key());
            if (number <= 0 || !Long.toString(number).equals(event.key())) return "INVALID_BUSINESS_ID";
        } catch (NumberFormatException invalid) {
            return "INVALID_BUSINESS_ID";
        }
        try {
            var envelope = PURCHASE_ENVELOPE.readTree(event.json());
            var version = envelope.path("schemaVersion");
            var trace = envelope.path("traceId").textValue();
            if (version.isIntegralNumber() && version.canConvertToInt() && version.intValue() == 1
                    && event.id().equals(envelope.path("eventId").textValue())
                    && event.key().equals(envelope.path("bizId").textValue())
                    && event.key().equals(envelope.path("payload").path("purchaseNo").textValue())
                    && trace != null && !trace.isBlank() && trace.length() <= 128 && trace.equals(trace.strip())) {
                return null;
            }
        } catch (JsonProcessingException invalid) {
            return "INVALID_PAYLOAD";
        }
        return "INVALID_PAYLOAD";
    }

    private void failClaim(Event event, String reason) {
        jdbc.update("""
                UPDATE outbox_event SET state='FAILED',owner=NULL,lease_until=NULL,last_error=?,
                       next_send_at=UTC_TIMESTAMP(3)+INTERVAL 300 SECOND
                 WHERE event_id=? AND lease_version=? AND owner <=> ? AND state=?
                """,reason,event.id(),event.version()-1,event.previousOwner(),event.previousState());
        meters.counter("ai.outbox.failed", "topic", policy(event).tag(), "reason", reason).increment();
        LOG.warn("Outbox FAILED topic={} event={} reason={}",event.topic(),event.id(),reason);
    }

    // Separate ordered indexes keep SKIP LOCKED scans from locking an entire sorted backlog.
    private List<Event> select(boolean expired, boolean reserved, int limit) {
        if (limit == 0) return List.of();
        String index = expired ? (reserved ? "ix_class_lease" : "ix_lease")
                               : (reserved ? "ix_class_ready" : "ix_ready");
        String time = expired ? "lease_until" : "next_send_at";
        String state = expired ? "SENDING" : "PENDING";
        String dispatchFilter = reserved ? "dispatch_class='CORE' AND " : "";
        return jdbc.query("""
                SELECT event_id,topic,biz_id,payload,deliver_at,lease_version,attempts,owner,state,created_at
                  FROM outbox_event FORCE INDEX (%s) WHERE %sstate=? AND %s<=UTC_TIMESTAMP(3)
                 ORDER BY %s,event_id LIMIT ? FOR UPDATE SKIP LOCKED
                """.formatted(index,dispatchFilter,time,time), (rs, i) -> {
            LocalDateTime delivery = rs.getObject("deliver_at", LocalDateTime.class);
            return new Event(rs.getString("event_id"), rs.getString("topic"), rs.getString("biz_id"),
                    rs.getString("payload"), delivery == null ? null : delivery.toInstant(ZoneOffset.UTC),
                    rs.getLong("lease_version") + 1, rs.getInt("attempts") + 1,
                    rs.getString("owner"), rs.getString("state"), rs.getObject("created_at",LocalDateTime.class),null);
        },state,limit);
    }

    private <T> T inDatabase(String phase, Supplier<T> operation) {
        Timer.Sample waiting = Timer.start(meters);
        database.acquireUninterruptibly();
        waiting.stop(meters.timer("ai.outbox.db.wait", "phase", phase));
        try {
            return meters.timer("ai.outbox.db", "phase", phase).record(operation);
        } finally {
            database.release();
        }
    }

    private <T> T whileOwned(Event event, String phase, Supplier<T> update, T missing) {
        return inDatabase(phase, () -> tx.execute(status -> {
            // Get the row lock before taking the statement timestamp for lease checks.
            var locked = jdbc.queryForList("""
                    SELECT event_id FROM outbox_event WHERE event_id=? AND state='SENDING'
                       AND owner=? AND lease_version=? FOR UPDATE
                    """,String.class,event.id(),owner,event.version());
            return locked.isEmpty() ? missing : update.get();
        }));
    }

    private SendWindow startSend(Event event, Policy policy) {
        return whileOwned(event,"start", () -> {
            int changed = jdbc.update("""
                    UPDATE outbox_event SET attempts=attempts+1,lease_until=TIMESTAMPADD(SECOND,?,UTC_TIMESTAMP(3))
                     WHERE event_id=? AND state='SENDING' AND owner=? AND lease_version=?
                       AND lease_until>UTC_TIMESTAMP(3) AND attempts=?
                       AND (? IS NULL OR ?>UTC_TIMESTAMP(3))
                    """,policy.leaseSeconds(),event.id(),owner,event.version(),event.attempt()-1,
                    event.deadline(),event.deadline());
            if (changed == 0) {
                if (event.deadline() != null) failOwnedDeadline(event);
                return null;
            }
            long sampledAt = System.nanoTime();
            Long remainingMicros = event.deadline() == null ? null : jdbc.queryForObject(
                    "SELECT TIMESTAMPDIFF(MICROSECOND,UTC_TIMESTAMP(3),?)",Long.class,event.deadline());
            return new SendWindow(sampledAt,remainingMicros);
        },null);
    }

    private int failOwnedDeadline(Event event) {
        return jdbc.update("""
                UPDATE outbox_event SET state='FAILED',owner=NULL,lease_until=NULL,last_error='DEADLINE_EXPIRED'
                 WHERE event_id=? AND state='SENDING' AND owner=? AND lease_version=?
                   AND lease_until>UTC_TIMESTAMP(3) AND ?<=UTC_TIMESTAMP(3)
                """,event.id(),owner,event.version(),event.deadline());
    }

    void send(Event event) {
        Policy policy = policy(event);
        SendWindow window = startSend(event,policy);
        if (window == null) return;
        byte[] body = event.json().getBytes(StandardCharsets.UTF_8);
        Duration timeout = Duration.ofSeconds(policy.timeoutSeconds());
        if (window.remainingMicros() != null) {
            var remaining = Duration.of(window.remainingMicros(),java.time.temporal.ChronoUnit.MICROS)
                    .minusNanos(System.nanoTime()-window.sampledAtNanos());
            if (remaining.isZero() || remaining.isNegative()) {
                abandonUnsentDeadline(event);
                return;
            }
            if (remaining.compareTo(timeout) < 0) timeout = remaining;
        }
        var elapsed = Timer.start(meters);
        Exception failure = null;
        boolean acknowledged = false;
        try {
            if (policy.timeoutSeconds() == 0) {
                transport.publish(event.topic(),event.key(),body,event.deliverAt());
            } else {
                transport.publishWithin(event.topic(),event.key(),body,event.deliverAt(),timeout);
            }
            acknowledged = true;
        } catch (Exception notAcknowledged) {
            failure = notAcknowledged;
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
        } finally {
            elapsed.stop(meters.timer("ai.outbox.publish", "topic",policy.tag(),"outcome",acknowledged ? "sent" : "failed"));
        }
        if (failure != null) {
            LOG.warn("RocketMQ publish failed for {}",event.id(),failure);
            recordFailure(event,failure);
            return;
        }
        int changed = whileOwned(event,"finish", () -> jdbc.update("""
                UPDATE outbox_event SET state='SENT',owner=NULL,lease_until=NULL,last_error=NULL
                 WHERE event_id=? AND state='SENDING' AND owner=? AND lease_version=? AND lease_until>UTC_TIMESTAMP(3)
                """,event.id(),owner,event.version()),0);
        if (changed == 0) {
            meters.counter("ai.outbox.late.acks","topic",policy.tag()).increment();
            LOG.warn("Ignoring late acknowledgement event={} version={}",event.id(),event.version());
        }
    }

    private void abandonUnsentDeadline(Event event) {
        // Reserve no attempt when the database window closes before contacting the broker.
        whileOwned(event,"finish", () -> jdbc.update("""
                UPDATE outbox_event SET state=IF(?<=UTC_TIMESTAMP(3),'FAILED','PENDING'),
                       last_error=IF(?<=UTC_TIMESTAMP(3),'DEADLINE_EXPIRED',last_error),
                       next_send_at=?,attempts=attempts-1,owner=NULL,lease_until=NULL
                 WHERE event_id=? AND state='SENDING' AND owner=? AND lease_version=?
                   AND attempts=? AND lease_until>UTC_TIMESTAMP(3)
                """,event.deadline(),event.deadline(),event.deadline(),event.id(),owner,event.version(),event.attempt()),0);
    }

    private void recordFailure(Event event, Exception failure) {
        long backoffMs = CONFIRM.equals(event.topic())
                ? 1_000L * (1L << Math.min(2,event.attempt()-1)) - java.util.concurrent.ThreadLocalRandom.current().nextLong(250)
                : 1_000L * (1L << Math.min(9,event.attempt()));
        long backoffMicros = Math.min(300_000L,backoffMs) * 1_000;
        int changed = whileOwned(event,"finish", () -> {
            if (event.deadline() != null && failOwnedDeadline(event) == 1) return 1;
            return jdbc.update("""
                    UPDATE outbox_event SET state=IF(attempts>=?,'FAILED','PENDING'),
                           next_send_at=LEAST(TIMESTAMPADD(MICROSECOND,?,UTC_TIMESTAMP(3)),
                               COALESCE(?,TIMESTAMPADD(MICROSECOND,?,UTC_TIMESTAMP(3)))),
                           owner=NULL,lease_until=NULL,last_error=?
                     WHERE event_id=? AND state='SENDING' AND owner=? AND lease_version=? AND lease_until>UTC_TIMESTAMP(3)
                    """,MAX_ATTEMPTS,backoffMicros,event.deadline(),backoffMicros,failure.getClass().getSimpleName(),
                    event.id(),owner,event.version());
        },0);
        if (changed == 1 && event.attempt() >= MAX_ATTEMPTS) {
            meters.counter("ai.outbox.failed","topic",policy(event).tag(),"reason","attempts").increment();
            LOG.error("Outbox FAILED topic={} event={} attempts={}",event.topic(),event.id(),event.attempt());
        }
    }

    private void releaseUnstarted(Event event) {
        whileOwned(event,"finish", () -> jdbc.update("""
                UPDATE outbox_event SET state='PENDING',owner=NULL,lease_until=NULL
                 WHERE event_id=? AND state='SENDING' AND owner=? AND lease_version=?
                   AND attempts=? AND lease_until>UTC_TIMESTAMP(3)
                """,event.id(),owner,event.version(),event.attempt()-1),0);
    }

    private static Policy policy(Event event) {
        return switch (event.topic()) {
            case CONFIRM -> CONFIRM_POLICY;
            case CREATE, CREATE_PROBE -> CREATE_POLICY;
            default -> DEFAULT_POLICY;
        };
    }

    @Override
    public void close() throws InterruptedException {
        synchronized (this) {
            closed = true;
            slots.forEach(Slot::signal);
            workers.shutdown();
        }
        if (!workers.awaitTermination(10, TimeUnit.SECONDS)) workers.shutdownNow();
    }
}
