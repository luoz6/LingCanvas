package com.lingcanvas.ai.campaign;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lingcanvas.ai.outbox.CampaignOutboxFixture;
import com.lingcanvas.ai.trade.TradeMessages;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Test-only standalone child JVM worker for Stage A04 crash-point fault injection.
 * Compiled strictly under test-classes — NEVER included in production/release builds.
 *
 * Supports controllable pause points:
 *   - BEFORE_COMMIT: pauses inside active uncommitted MySQL transaction after all stock/intent/outbox writes
 *   - AFTER_COMMIT_BEFORE_ACK: pauses right after MySQL commit and before the first queue ACK
 *   - AFTER_PARTIAL_ACK: pauses after durably ACKing N messages while remaining messages are still un-ACKed
 *   - NONE: recovery mode; drains all un-ACKed messages cleanly and exits with code 0
 */
public final class IsolatedFaultWorkerMain {
    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();

    enum FaultPoint {
        NONE, BEFORE_COMMIT, AFTER_COMMIT_BEFORE_ACK, AFTER_PARTIAL_ACK
    }

    record PauseEvidence(
            long pid,
            String faultPoint,
            long campaignId,
            List<String> eventIds,
            List<Long> reservationIds,
            List<String> ackedEventIds,
            String timestampUtc
    ) {}

    public static void main(String[] args) throws Exception {
        Map<String, String> opts = parseArgs(args);
        int mysqlPort = Integer.parseInt(opts.get("mysql-port"));
        String mysqlPassword = opts.get("mysql-password");
        int redisPort = Integer.parseInt(opts.get("redis-port"));
        String redisEnv = opts.get("redis-env");
        Path queueDir = Path.of(opts.get("queue-dir"));
        FaultPoint faultPoint = FaultPoint.valueOf(opts.getOrDefault("fault-point", "NONE"));
        int partialAckCount = Integer.parseInt(opts.getOrDefault("partial-ack-count", "10"));
        Path pauseFile = opts.containsKey("pause-file") ? Path.of(opts.get("pause-file")) : null;
        long invisibleMs = Long.parseLong(opts.getOrDefault("invisible-ms", "1000"));
        long exitTimeoutMs = Long.parseLong(opts.getOrDefault("exit-timeout-ms", "15000"));

        var pool = new HikariConfig();
        pool.setJdbcUrl("jdbc:mysql://127.0.0.1:" + mysqlPort
                + "/ai_campaign_db?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&allowPublicKeyRetrieval=true&useSSL=false");
        pool.setUsername("task_test");
        pool.setPassword(mysqlPassword);
        pool.setMaximumPoolSize(8);

        var meters = new SimpleMeterRegistry();
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("isolated-proj-");
        scheduler.initialize();

        try (var source = new HikariDataSource(pool);
             var channel = new FileBackedMessageChannel(queueDir, invisibleMs)) {
            var db = new JdbcTemplate(source);
            var tx = new TransactionTemplate(new DataSourceTransactionManager(source));
            var redisConnection = new LettuceConnectionFactory("127.0.0.1", redisPort);
            redisConnection.afterPropertiesSet();
            try {
                var redisTemplate = new StringRedisTemplate(redisConnection);
                var json = new ObjectMapper().findAndRegisterModules();
                var budget = new CampaignDbBudget(meters, 16, 2, 2, 500);
                var pressure = new CampaignPressure(db, budget, meters, tx, 2_000, 1);
                var runtime = new CampaignRuntime(db, meters, 500, 30, pressure);
                var redis = new CampaignQueueRedis(redisTemplate, meters, redisEnv, 100_000, 2_000, 2_000);
                var tasks = new CampaignQueueTasks(db, tx, budget, redis, runtime, meters, scheduler, 1, 32, 8);
                var events = CampaignOutboxFixture.create(db, json, tx);
                var messages = new TradeMessages(null, events, json, meters);
                var reservations = new CampaignReservations(db);

                var hook = buildHook(faultPoint, partialAckCount, pauseFile);
                var confirmation = new CampaignConfirmation(
                        db, tx, messages, runtime, reservations, tasks, budget, meters, 1, 200, hook);

                try (var runner = confirmation.startRunner(channel, 1)) {
                    if (faultPoint == FaultPoint.NONE) {
                        long deadline = System.currentTimeMillis() + exitTimeoutMs;
                        while (System.currentTimeMillis() < deadline) {
                            if (channel.snapshot().unackedCount() == 0) {
                                break;
                            }
                            Thread.sleep(50);
                        }
                        if (channel.snapshot().unackedCount() > 0) {
                            System.err.println("Recovery worker timed out with unacked=" + channel.snapshot().unackedCount());
                            System.exit(2);
                        }
                    } else {
                        // Stay alive until external test harness terminates this OS process.
                        Thread.sleep(exitTimeoutMs);
                        System.err.println("Fault worker was not terminated before timeout");
                        System.exit(3);
                    }
                }
            } finally {
                redisConnection.destroy();
            }
        } finally {
            scheduler.shutdown();
            meters.close();
        }
    }

    private static CampaignConfirmation.ConfirmationHook buildHook(
            FaultPoint faultPoint, int partialAckCount, Path pauseFile) {
        if (faultPoint == FaultPoint.NONE) return CampaignConfirmation.ConfirmationHook.NOOP;
        long pid = ProcessHandle.current().pid();
        var acked = Collections.synchronizedList(new ArrayList<String>());
        var lastEventIds = new java.util.concurrent.atomic.AtomicReference<List<String>>(List.of());
        var lastResIds = new java.util.concurrent.atomic.AtomicReference<List<Long>>(List.of());

        return new CampaignConfirmation.ConfirmationHook() {
            @Override
            public void beforeCommit(long campaign, List<String> eventIds, List<Long> reservationIds) {
                lastEventIds.set(List.copyOf(eventIds));
                lastResIds.set(List.copyOf(reservationIds));
                if (faultPoint == FaultPoint.BEFORE_COMMIT) {
                    writePauseAndBlock(pauseFile, new PauseEvidence(
                            pid, faultPoint.name(), campaign, List.copyOf(eventIds),
                            List.copyOf(reservationIds), List.of(), Instant.now().toString()));
                }
            }

            @Override
            public void afterCommitBeforeAck(long campaign, List<String> eventIds, List<Long> reservationIds) {
                lastEventIds.set(List.copyOf(eventIds));
                lastResIds.set(List.copyOf(reservationIds));
                if (faultPoint == FaultPoint.AFTER_COMMIT_BEFORE_ACK) {
                    writePauseAndBlock(pauseFile, new PauseEvidence(
                            pid, faultPoint.name(), campaign, List.copyOf(eventIds),
                            List.copyOf(reservationIds), List.of(), Instant.now().toString()));
                }
            }

            @Override
            public void afterAck(long campaign, String eventId, int ackedCount, int totalCount) {
                acked.add(eventId);
                if (faultPoint == FaultPoint.AFTER_PARTIAL_ACK && ackedCount == partialAckCount) {
                    writePauseAndBlock(pauseFile, new PauseEvidence(
                            pid, faultPoint.name(), campaign, lastEventIds.get(),
                            lastResIds.get(), List.copyOf(acked), Instant.now().toString()));
                }
            }
        };
    }

    private static void writePauseAndBlock(Path pauseFile, PauseEvidence evidence) {
        try {
            if (pauseFile != null) {
                Files.createDirectories(pauseFile.getParent());
                Path tmp = pauseFile.resolveSibling(pauseFile.getFileName() + ".tmp");
                Files.write(tmp, JSON.writerWithDefaultPrettyPrinter().writeValueAsBytes(evidence));
                try {
                    Files.move(tmp, pauseFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (IOException fallback) {
                    Files.move(tmp, pauseFile, StandardCopyOption.REPLACE_EXISTING);
                }
            }
            System.out.println("PAUSED_AT=" + evidence.faultPoint() + " PID=" + evidence.pid());
            System.out.flush();
            while (true) {
                Thread.sleep(60_000);
            }
        } catch (Exception e) {
            throw new IllegalStateException("Pause hook failed", e);
        }
    }

    private static Map<String, String> parseArgs(String[] args) {
        var map = new HashMap<String, String>();
        for (int i = 0; i < args.length; i++) {
            if (args[i].startsWith("--") && i + 1 < args.length) {
                map.put(args[i].substring(2), args[++i]);
            }
        }
        return map;
    }
}
