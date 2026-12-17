package com.lingcanvas.ai.creation;

import com.lingcanvas.ai.creation.api.ApiException;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import static org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE;
import static org.springframework.http.HttpStatus.TOO_MANY_REQUESTS;

@Component
class InboxStreams {
    private static final Logger LOG = LoggerFactory.getLogger(InboxStreams.class);
    private static final int MAX_STREAMS = 128;
    private static final long RENEW_EVERY = TimeUnit.SECONDS.toNanos(20);
    private static final long STREAM_MILLIS = TimeUnit.MINUTES.toMillis(5);
    private static final Snapshot EMPTY = new Snapshot(0,0,null);
    private final Map<String,Connection> active = new ConcurrentHashMap<>();
    private final Semaphore slots = new Semaphore(MAX_STREAMS);
    private final CreationWorkerPool scans = new CreationWorkerPool("inbox-scan",1,1);
    private final ThreadPoolExecutor io = new ThreadPoolExecutor(4,4,0,TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(2*MAX_STREAMS),job -> new Thread(job,"inbox-write"));
    private final JdbcTemplate db;
    private final InboxLeases leases;
    private final boolean enabled;
    private volatile boolean stopping;

    record Snapshot(long total, long unreadCount, String messageId) {}
    private static final class Connection {
        final long user;
        final String id = UUID.randomUUID().toString();
        final SseEmitter emitter = new SseEmitter(STREAM_MILLIS);
        final AtomicBoolean sending = new AtomicBoolean();
        volatile Snapshot previous;
        long renewed = System.nanoTime();

        Connection(long user) { this.user = user; }
    }

    InboxStreams(JdbcTemplate db, InboxLeases leases, @Value("${AI_INBOX_STREAM_ENABLED:false}") boolean enabled) {
        this.db = db;
        this.leases = leases;
        this.enabled = enabled;
    }

    SseEmitter open(long user) {
        if (!enabled || stopping) throw new ApiException(SERVICE_UNAVAILABLE,"INBOX_STREAM_DISABLED","消息实时推送暂不可用。",null);
        if (!slots.tryAcquire()) throw new ApiException(TOO_MANY_REQUESTS,"INBOX_STREAM_LIMIT","消息连接已达上限。",null,20);
        var connection = new Connection(user);
        boolean acquired = false;
        boolean registered = false;
        try {
            try {
                acquired = leases.acquire(user,connection.id);
            } catch (DataAccessException unavailable) {
                throw new ApiException(SERVICE_UNAVAILABLE,"INBOX_STREAM_UNAVAILABLE","消息实时推送暂不可用。",null);
            }
            if (!acquired) throw new ApiException(TOO_MANY_REQUESTS,"INBOX_STREAM_LIMIT","当前账号已有两条消息连接。",null,20);
            connection.previous = snapshot(List.of(user)).getOrDefault(user,EMPTY);
            send(connection,"snapshot",connection.previous);
            connection.emitter.onCompletion(() -> retire(connection));
            connection.emitter.onTimeout(() -> retire(connection));
            connection.emitter.onError(error -> retire(connection));
            active.put(connection.id,connection);
            registered = true;
            if (stopping) retire(connection);
            return connection.emitter;
        } catch (IOException failure) {
            throw new ApiException(SERVICE_UNAVAILABLE,"INBOX_STREAM_UNAVAILABLE","消息实时推送暂不可用。",null);
        } finally {
            if (!registered) {
                if (acquired) release(connection);
                slots.release();
            }
        }
    }

    @Scheduled(fixedDelay = 5000)
    void wake() {
        if (!active.isEmpty()) scans.execute(this::tick);
    }

    private void tick() {
        var connections = List.copyOf(active.values());
        long now = System.nanoTime();
        try {
            for (var connection : connections) {
                if (now - connection.renewed < RENEW_EVERY) continue;
                if (!leases.renew(connection.user,connection.id)) {
                    retire(connection);
                } else {
                    connection.renewed = now;
                    dispatch(connection,null);
                }
            }
        } catch (DataAccessException failure) {
            // Redis is shared by the active leases. Stop streams when their ownership cannot be verified.
            connections.forEach(this::retire);
            return;
        }
        try {
            var summaries = snapshot(connections.stream().map(connection -> connection.user).distinct().toList());
            for (var connection : connections) {
                var current = summaries.getOrDefault(connection.user,EMPTY);
                if (!current.equals(connection.previous)) dispatch(connection,current);
            }
        } catch (DataAccessException failure) {
            LOG.warn("Inbox refresh query failed",failure);
        }
    }

    private Map<Long,Snapshot> snapshot(List<Long> users) {
        if (users.isEmpty()) return Map.of();
        String placeholders = String.join(",",Collections.nCopies(users.size(),"?"));
        // Counts detect both inserts and read-state changes, including a late commit with an older random ID.
        return db.query("""
                SELECT m.user_id,COUNT(*) total,COUNT(*)-COUNT(m.read_at) unread,
                       (SELECT recent.message_id FROM user_message recent WHERE recent.user_id=m.user_id
                        ORDER BY recent.created_at DESC,recent.message_id DESC LIMIT 1) latest
                  FROM user_message m WHERE m.user_id IN (
                """ + placeholders + ") GROUP BY m.user_id",
                (r,n) -> Map.entry(r.getLong(1),new Snapshot(r.getLong(2),r.getLong(3),r.getString(4))),users.toArray())
                .stream().collect(Collectors.toMap(Map.Entry::getKey,Map.Entry::getValue));
    }

    private void dispatch(Connection connection, Snapshot snapshot) {
        if (!active.containsKey(connection.id) || !connection.sending.compareAndSet(false,true)) return;
        try {
            io.execute(() -> {
                try {
                    if (!active.containsKey(connection.id)) return;
                    if (snapshot == null) connection.emitter.send(SseEmitter.event().comment("heartbeat"));
                    else {
                        send(connection,"inbox",snapshot);
                        connection.previous = snapshot;
                    }
                } catch (IOException | IllegalStateException closed) {
                    retire(connection);
                } finally {
                    connection.sending.set(false);
                }
            });
        } catch (RejectedExecutionException stopped) {
            connection.sending.set(false);
            retire(connection);
        }
    }

    private static void send(Connection connection, String type, Snapshot snapshot) throws IOException {
        var event = SseEmitter.event().name(type);
        if (snapshot.messageId() != null) event.id(snapshot.messageId());
        if ("snapshot".equals(type)) event.data(Map.of("unreadCount",snapshot.unreadCount()));
        else event.data(Map.of("messageId",snapshot.messageId() == null ? "" : snapshot.messageId()));
        connection.emitter.send(event);
    }

    private void retire(Connection connection) {
        if (!active.remove(connection.id,connection)) return;
        try {
            io.execute(() -> {
                try {
                    release(connection);
                    connection.emitter.complete();
                } finally {
                    slots.release();
                }
            });
        } catch (RejectedExecutionException stopped) {
            slots.release();
        }
    }

    private void release(Connection connection) {
        try { leases.release(connection.user,connection.id); }
        catch (DataAccessException unavailable) { LOG.debug("Inbox lease will expire after disconnect",unavailable); }
    }

    @PreDestroy
    void stop() {
        stopping = true;
        scans.shutdownNow();
        List.copyOf(active.values()).forEach(this::retire);
        io.shutdown();
    }
}
