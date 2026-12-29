package com.lingcanvas.ai.campaign;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import static org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE;
import static org.springframework.http.HttpStatus.TOO_MANY_REQUESTS;

@Component
class PurchaseReplay {
    record Key(long user, String requestId) {}
    record Committed(String number, byte[] hash) {}

    private final JdbcTemplate db;
    private final MeterRegistry meters;
    private final Semaphore queries;
    private final long waitMs;
    private final long sharedWaitMs;
    private final int queryTimeoutSeconds;
    // Each Campaign instance serves one environment and its purchase primary.
    private final Cache<Key, Committed> committed = Caffeine.newBuilder().maximumSize(10_000)
            .expireAfterWrite(Duration.ofSeconds(60)).build();
    private final ConcurrentHashMap<Key, CompletableFuture<Optional<Committed>>> inFlight = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Key, CompletableFuture<Optional<Committed>>> verifyInFlight = new ConcurrentHashMap<>();

    @Autowired
    PurchaseReplay(JdbcTemplate db, MeterRegistry meters, CampaignDbBudget budget,
                   @Value("${AI_CAMPAIGN_REPLAY_WAIT_MS:100}") long waitMs,
                   @Value("${AI_CAMPAIGN_REPLAY_SHARED_WAIT_MS:300}") long sharedWaitMs,
                   @Value("${AI_CAMPAIGN_REPLAY_QUERY_TIMEOUT_SECONDS:1}") int queryTimeoutSeconds) {
        this(db,meters,budget.replayPermit(),waitMs,sharedWaitMs,queryTimeoutSeconds);
    }

    PurchaseReplay(JdbcTemplate db, MeterRegistry meters, int reads, long waitMs, long sharedWaitMs,int queryTimeoutSeconds) {
        this(db,meters,new Semaphore(reads,true),waitMs,sharedWaitMs,queryTimeoutSeconds);
        if (reads<1) throw new IllegalArgumentException("Invalid campaign replay query budget");
    }

    private PurchaseReplay(JdbcTemplate db, MeterRegistry meters, Semaphore queries, long waitMs,
                           long sharedWaitMs,int queryTimeoutSeconds) {
        if (waitMs < 0 || sharedWaitMs < 1 || queryTimeoutSeconds < 1) {
            throw new IllegalArgumentException("Invalid campaign replay query budget");
        }
        this.db = db;
        this.meters = meters;
        this.queries = queries;
        this.waitMs = waitMs;
        this.sharedWaitMs = sharedWaitMs;
        this.queryTimeoutSeconds = queryTimeoutSeconds;
    }

    Optional<Committed> findCached(Key key) {
        Committed hit = committed.getIfPresent(key);
        if (hit != null) {
            meters.counter("ai.campaign.replay.cache.hits").increment();
            return Optional.of(hit);
        }
        return Optional.empty();
    }

    Optional<Committed> find(Key key) {
        Committed hit = committed.getIfPresent(key);
        if (hit != null) {
            meters.counter("ai.campaign.replay.cache.hits").increment();
            return Optional.of(hit);
        }
        var pending = new CompletableFuture<Optional<Committed>>();
        var current = inFlight.putIfAbsent(key, pending);
        if (current != null) {
            try {
                return current.get(sharedWaitMs,TimeUnit.MILLISECONDS);
            } catch (TimeoutException timeout) {
                meters.counter("ai.campaign.replay.shared.timeouts").increment();
                throw new ResponseStatusException(SERVICE_UNAVAILABLE,"PURCHASE_RESULT_UNKNOWN",timeout);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new ResponseStatusException(SERVICE_UNAVAILABLE,"PURCHASE_RESULT_UNKNOWN",interrupted);
            } catch (ExecutionException failure) {
                if (failure.getCause() instanceof RuntimeException cause) throw cause;
                if (failure.getCause() instanceof Error fatal) throw fatal;
                throw new ResponseStatusException(SERVICE_UNAVAILABLE,"PURCHASE_RESULT_UNKNOWN",failure);
            }
        }
        try {
            hit = committed.getIfPresent(key);
            var result = hit == null ? readPrimary(key, "cold") : Optional.of(hit);
            pending.complete(result);
            return result;
        } catch (RuntimeException | Error failure) {
            pending.completeExceptionally(failure);
            throw failure;
        } finally {
            inFlight.remove(key, pending);
        }
    }

    Optional<Committed> verifyAfterRollback(Key key) {
        Committed hit = committed.getIfPresent(key);
        if (hit != null) {
            meters.counter("ai.campaign.replay.cache.hits").increment();
            return Optional.of(hit);
        }
        var pending = new CompletableFuture<Optional<Committed>>();
        var current = verifyInFlight.putIfAbsent(key, pending);
        if (current != null) {
            meters.counter("ai.campaign.replay.coalesced", "phase", "verify").increment();
            try {
                return current.get(sharedWaitMs, TimeUnit.MILLISECONDS);
            } catch (TimeoutException timeout) {
                meters.counter("ai.campaign.replay.shared.timeouts").increment();
                throw new ResponseStatusException(SERVICE_UNAVAILABLE, "PURCHASE_RESULT_UNKNOWN", timeout);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new ResponseStatusException(SERVICE_UNAVAILABLE, "PURCHASE_RESULT_UNKNOWN", interrupted);
            } catch (ExecutionException failure) {
                if (failure.getCause() instanceof RuntimeException cause) throw cause;
                if (failure.getCause() instanceof Error fatal) throw fatal;
                throw new ResponseStatusException(SERVICE_UNAVAILABLE, "PURCHASE_RESULT_UNKNOWN", failure);
            }
        }
        try {
            hit = committed.getIfPresent(key);
            var result = hit == null ? readPrimary(key, "verify") : Optional.of(hit);
            pending.complete(result);
            return result;
        } catch (RuntimeException | Error failure) {
            pending.completeExceptionally(failure);
            throw failure;
        } finally {
            verifyInFlight.remove(key, pending);
        }
    }

    void recordVerification(String trigger, String outcome) {
        meters.counter("ai.campaign.replay.verifications", "trigger", trigger, "outcome", outcome).increment();
    }

    void remember(Key key, Committed result) {
        committed.put(key, result);
    }

    private Optional<Committed> readPrimary(Key key, String phase) {
        boolean acquired;
        var wait = Timer.start(meters);
        try {
            acquired = queries.tryAcquire(waitMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(SERVICE_UNAVAILABLE, "PURCHASE_RESULT_UNKNOWN", interrupted);
        } finally {
            wait.stop(meters.timer("ai.campaign.replay.wait", "phase", phase));
        }
        if (!acquired) {
            meters.counter("ai.campaign.replay.busy", "phase", phase).increment();
            throw new ResponseStatusException(TOO_MANY_REQUESTS, "CAMPAIGN_BUSY");
        }
        try {
            var result = meters.timer("ai.campaign.replay.query", "phase", phase).record(() -> db.query("""
                    SELECT purchase_no,payload_hash FROM purchase_request WHERE user_id=? AND request_id=?
                    """, statement -> {
                        statement.setQueryTimeout(queryTimeoutSeconds);
                        statement.setLong(1,key.user());
                        statement.setString(2,key.requestId());
                    }, (r, i) -> new Committed(r.getString(1), r.getBytes(2)))
                    .stream().findFirst());
            result.ifPresent(saved -> remember(key, saved));
            return result;
        } catch (DataAccessException unavailable) {
            throw new ResponseStatusException(SERVICE_UNAVAILABLE, "PURCHASE_RESULT_UNKNOWN", unavailable);
        } finally {
            queries.release();
        }
    }
}
