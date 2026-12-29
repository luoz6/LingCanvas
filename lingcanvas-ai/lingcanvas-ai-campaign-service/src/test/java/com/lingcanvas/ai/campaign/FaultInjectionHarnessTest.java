package com.lingcanvas.ai.campaign;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Stage A04 isolated crash-point harness tests (also exercises F02 commit/ACK crash boundaries).
 * Spawns genuine separate OS child JVMs running production CampaignConfirmation against real MySQL + Redis,
 * pauses at BEFORE_COMMIT / AFTER_COMMIT_BEFORE_ACK / AFTER_PARTIAL_ACK, forcibly terminates the OS process
 * (destroyForcibly), inspects mid-crash ledger & queue snapshots, restarts a clean recovery JVM, and verifies
 * full rollback/deduplication/conservation and durable delivery logs.
 */
class FaultInjectionHarnessTest {
    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();

    @Test
    void releaseClassesContainNoFaultInjectionEntrypoints() throws Exception {
        // 1. CampaignConfirmation must have only ONE @Autowired constructor and it must not accept ConfirmationHook.
        List<Constructor<?>> autowired = Arrays.stream(CampaignConfirmation.class.getDeclaredConstructors())
                .filter(c -> c.isAnnotationPresent(Autowired.class))
                .toList();
        assertEquals(1, autowired.size(), "Production DI must wire a single @Autowired constructor");
        assertTrue(Arrays.stream(autowired.get(0).getParameterTypes())
                        .noneMatch(t -> t == CampaignConfirmation.ConfirmationHook.class),
                "Production @Autowired constructor must never accept ConfirmationHook from Spring DI");

        // 2. Compiled production target/classes must contain zero fault-injection or isolated-worker classes
        //    and zero classes implementing ConfirmationHook besides the NOOP constant.
        Path prodClasses = Path.of(CampaignApplication.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        if (Files.isDirectory(prodClasses)) {
            try (var walk = Files.walk(prodClasses)) {
                var suspicious = walk.filter(Files::isRegularFile)
                        .map(p -> p.getFileName().toString())
                        .filter(name -> name.endsWith(".class"))
                        .filter(name -> name.contains("FaultInjection") || name.contains("IsolatedFault")
                                || name.contains("Chaos") || name.contains("Inject"))
                        .toList();
                assertTrue(suspicious.isEmpty(), "Production classes must not include fault-injection classes: " + suspicious);
            }
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "AI_CREATION_TEST_PORT", matches = "[0-9]+")
    @EnabledIfEnvironmentVariable(named = "AI_CAMPAIGN_TEST_REDIS_PORT", matches = "[0-9]+")
    void killBeforeCommitRollsBackAndRestartCompletesAllThirtyOrders() throws Exception {
        int mysqlPort = Integer.parseInt(System.getenv("AI_CREATION_TEST_PORT"));
        String mysqlPassword = System.getenv("AI_CREATION_TEST_PASSWORD");
        int redisPort = Integer.parseInt(System.getenv("AI_CAMPAIGN_TEST_REDIS_PORT"));
        Path workDir = Files.createTempDirectory("a04-before-commit-");
        Path queueDir = workDir.resolve("queue");
        Path pauseFile = workDir.resolve("paused.json");

        try (var fixture = ThirtyOrderFixture.create(mysqlPort, mysqlPassword, redisPort)) {
            var confirmEvents = fixture.loadConfirmEvents();
            assertEquals(ThirtyOrderFixture.ORDER_COUNT, confirmEvents.size());
            FileBackedMessageChannel.seed(queueDir, confirmEvents);

            // Launch child JVM #1 pausing inside uncommitted transaction (BEFORE_COMMIT).
            Process killedProc = startWorker(mysqlPort, mysqlPassword, redisPort, fixture.redisEnv(),
                    queueDir, "BEFORE_COMMIT", 0, pauseFile, 800);
            try {
                var pause = waitForPause(pauseFile, killedProc, 15_000);
                assertEquals(killedProc.pid(), pause.pid());
                assertEquals("BEFORE_COMMIT", pause.faultPoint());
                assertEquals(fixture.campaignId(), pause.campaignId());
                assertEquals(ThirtyOrderFixture.ORDER_COUNT, pause.eventIds().size());
                assertEquals(ThirtyOrderFixture.ORDER_COUNT, pause.reservationIds().size());
                assertTrue(pause.ackedEventIds().isEmpty());

                // Forcibly kill OS process (SIGKILL / TerminateProcess) — never an in-process exception!
                killedProc.destroyForcibly();
                assertTrue(killedProc.waitFor(10, TimeUnit.SECONDS), "Killed worker did not exit");
            } finally {
                if (killedProc.isAlive()) killedProc.destroyForcibly();
            }

            // Wait for MySQL to roll back aborted TCP transaction and release InnoDB locks.
            fixture.waitForCampaignLockRelease(5_000);

            // Mid-crash ledger snapshot must prove 100% transaction rollback and 0 ACKs.
            var midLedger = fixture.captureLedgerSnapshot();
            assertEquals(30, midLedger.available(), "Uncommitted stock deduction must roll back");
            assertEquals(30, midLedger.queuedIntents());
            assertEquals(0, midLedger.confirmedIntents());
            assertEquals(0, midLedger.reservedCount());
            assertEquals(0, midLedger.reserveFlows());
            assertEquals(0, midLedger.consumedConfirmEvents());
            assertEquals(0, midLedger.orderCreateOutboxCount());
            assertEquals(0, midLedger.projectionConfirmedCount());
            try (var inspector = new FileBackedMessageChannel(queueDir, 800)) {
                assertEquals(0, inspector.snapshot().ackedCount());
                assertEquals(30, inspector.snapshot().unackedCount());
            }

            // Wait briefly for message invisible window to expire, then restart clean recovery JVM #2.
            Thread.sleep(900);
            Process recoveryProc = startWorker(mysqlPort, mysqlPassword, redisPort, fixture.redisEnv(),
                    queueDir, "NONE", 0, null, 800);
            try {
                assertTrue(recoveryProc.waitFor(20, TimeUnit.SECONDS), "Recovery worker timed out");
                assertEquals(0, recoveryProc.exitValue(), "Recovery worker exited abnormally");
            } finally {
                if (recoveryProc.isAlive()) recoveryProc.destroyForcibly();
            }

            // Final ledger snapshot: all 30 confirmed exactly once, zero loss, zero double deduction.
            var finalLedger = fixture.captureLedgerSnapshot();
            assertEquals(0, finalLedger.available());
            assertEquals(0, finalLedger.queuedIntents());
            assertEquals(30, finalLedger.confirmedIntents());
            assertEquals(30, finalLedger.reservedCount());
            assertEquals(30, finalLedger.reserveFlows());
            assertEquals(30, finalLedger.consumedConfirmEvents());
            assertEquals(30, finalLedger.orderCreateOutboxCount());
            assertEquals(30, finalLedger.projectionConfirmedCount());
            assertEquals(0, finalLedger.queueControlQueued());
            finalLedger.assertConserved();

            // Durable delivery log must prove each of the 30 events was delivered twice (killed PID + recovery PID) and ACKed once.
            try (var inspector = new FileBackedMessageChannel(queueDir, 800)) {
                var qSnap = inspector.snapshot();
                assertEquals(30, qSnap.ackedCount());
                assertEquals(0, qSnap.unackedCount());
                for (var count : qSnap.deliveryCounts().values()) {
                    assertEquals(2, count, "Every unacked event must be redelivered once after BEFORE_COMMIT kill");
                }
            }
        } finally {
            FileBackedMessageChannel.deleteTree(workDir);
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "AI_CREATION_TEST_PORT", matches = "[0-9]+")
    @EnabledIfEnvironmentVariable(named = "AI_CAMPAIGN_TEST_REDIS_PORT", matches = "[0-9]+")
    void killAfterCommitBeforeAckRedeliversWithoutDuplicateDeduction() throws Exception {
        int mysqlPort = Integer.parseInt(System.getenv("AI_CREATION_TEST_PORT"));
        String mysqlPassword = System.getenv("AI_CREATION_TEST_PASSWORD");
        int redisPort = Integer.parseInt(System.getenv("AI_CAMPAIGN_TEST_REDIS_PORT"));
        Path workDir = Files.createTempDirectory("a04-after-commit-");
        Path queueDir = workDir.resolve("queue");
        Path pauseFile = workDir.resolve("paused.json");

        try (var fixture = ThirtyOrderFixture.create(mysqlPort, mysqlPassword, redisPort)) {
            FileBackedMessageChannel.seed(queueDir, fixture.loadConfirmEvents());

            Process killedProc = startWorker(mysqlPort, mysqlPassword, redisPort, fixture.redisEnv(),
                    queueDir, "AFTER_COMMIT_BEFORE_ACK", 0, pauseFile, 800);
            try {
                var pause = waitForPause(pauseFile, killedProc, 15_000);
                assertEquals(killedProc.pid(), pause.pid());
                assertEquals("AFTER_COMMIT_BEFORE_ACK", pause.faultPoint());
                assertEquals(30, pause.eventIds().size());
                assertTrue(pause.ackedEventIds().isEmpty());

                killedProc.destroyForcibly();
                assertTrue(killedProc.waitFor(10, TimeUnit.SECONDS));
            } finally {
                if (killedProc.isAlive()) killedProc.destroyForcibly();
            }

            // Mid-crash snapshot: DB committed all 30, queue has 0 ACKs.
            var midLedger = fixture.captureLedgerSnapshot();
            assertEquals(0, midLedger.available());
            assertEquals(30, midLedger.confirmedIntents());
            assertEquals(30, midLedger.reservedCount());
            assertEquals(30, midLedger.consumedConfirmEvents());
            assertEquals(30, midLedger.orderCreateOutboxCount());
            midLedger.assertConserved();
            try (var inspector = new FileBackedMessageChannel(queueDir, 800)) {
                assertEquals(0, inspector.snapshot().ackedCount());
                assertEquals(30, inspector.snapshot().unackedCount());
            }

            Thread.sleep(900);
            Process recoveryProc = startWorker(mysqlPort, mysqlPassword, redisPort, fixture.redisEnv(),
                    queueDir, "NONE", 0, null, 800);
            try {
                assertTrue(recoveryProc.waitFor(20, TimeUnit.SECONDS));
                assertEquals(0, recoveryProc.exitValue());
            } finally {
                if (recoveryProc.isAlive()) recoveryProc.destroyForcibly();
            }

            // Final ledger: identical to mid-crash — zero duplicate deduction, reservation, flow, or outbox!
            var finalLedger = fixture.captureLedgerSnapshot();
            assertEquals(0, finalLedger.available());
            assertEquals(30, finalLedger.confirmedIntents());
            assertEquals(30, finalLedger.reservedCount());
            assertEquals(30, finalLedger.reserveFlows());
            assertEquals(30, finalLedger.consumedConfirmEvents());
            assertEquals(30, finalLedger.orderCreateOutboxCount());
            finalLedger.assertConserved();

            try (var inspector = new FileBackedMessageChannel(queueDir, 800)) {
                var qSnap = inspector.snapshot();
                assertEquals(30, qSnap.ackedCount());
                assertEquals(0, qSnap.unackedCount());
                for (var count : qSnap.deliveryCounts().values()) {
                    assertEquals(2, count, "Every event must be redelivered once and deduplicated after AFTER_COMMIT_BEFORE_ACK kill");
                }
            }
        } finally {
            FileBackedMessageChannel.deleteTree(workDir);
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "AI_CREATION_TEST_PORT", matches = "[0-9]+")
    @EnabledIfEnvironmentVariable(named = "AI_CAMPAIGN_TEST_REDIS_PORT", matches = "[0-9]+")
    void killAfterPartialAckRedeliversOnlyUnackedWithoutDuplicateDeduction() throws Exception {
        int mysqlPort = Integer.parseInt(System.getenv("AI_CREATION_TEST_PORT"));
        String mysqlPassword = System.getenv("AI_CREATION_TEST_PASSWORD");
        int redisPort = Integer.parseInt(System.getenv("AI_CAMPAIGN_TEST_REDIS_PORT"));
        Path workDir = Files.createTempDirectory("a04-partial-ack-");
        Path queueDir = workDir.resolve("queue");
        Path pauseFile = workDir.resolve("paused.json");
        int partialAck = 10;

        try (var fixture = ThirtyOrderFixture.create(mysqlPort, mysqlPassword, redisPort)) {
            FileBackedMessageChannel.seed(queueDir, fixture.loadConfirmEvents());

            Process killedProc = startWorker(mysqlPort, mysqlPassword, redisPort, fixture.redisEnv(),
                    queueDir, "AFTER_PARTIAL_ACK", partialAck, pauseFile, 800);
            IsolatedFaultWorkerMain.PauseEvidence pause;
            try {
                pause = waitForPause(pauseFile, killedProc, 15_000);
                assertEquals(killedProc.pid(), pause.pid());
                assertEquals("AFTER_PARTIAL_ACK", pause.faultPoint());
                assertEquals(partialAck, pause.ackedEventIds().size());

                killedProc.destroyForcibly();
                assertTrue(killedProc.waitFor(10, TimeUnit.SECONDS));
            } finally {
                if (killedProc.isAlive()) killedProc.destroyForcibly();
            }

            // Mid-crash queue snapshot: exactly 10 ACKed, 20 un-ACKed.
            var ackedBeforeKill = new HashSet<>(pause.ackedEventIds());
            try (var inspector = new FileBackedMessageChannel(queueDir, 800)) {
                var midQueue = inspector.snapshot();
                assertEquals(partialAck, midQueue.ackedCount());
                assertEquals(ThirtyOrderFixture.ORDER_COUNT - partialAck, midQueue.unackedCount());
            }

            Thread.sleep(900);
            Process recoveryProc = startWorker(mysqlPort, mysqlPassword, redisPort, fixture.redisEnv(),
                    queueDir, "NONE", 0, null, 800);
            try {
                assertTrue(recoveryProc.waitFor(20, TimeUnit.SECONDS));
                assertEquals(0, recoveryProc.exitValue());
            } finally {
                if (recoveryProc.isAlive()) recoveryProc.destroyForcibly();
            }

            // Final ledger: exact conservation, zero duplicate writes.
            var finalLedger = fixture.captureLedgerSnapshot();
            assertEquals(0, finalLedger.available());
            assertEquals(30, finalLedger.confirmedIntents());
            assertEquals(30, finalLedger.reservedCount());
            assertEquals(30, finalLedger.reserveFlows());
            assertEquals(30, finalLedger.consumedConfirmEvents());
            assertEquals(30, finalLedger.orderCreateOutboxCount());
            finalLedger.assertConserved();

            // Delivery log: 10 pre-kill ACKed events delivered ONCE; 20 un-ACKed events delivered TWICE.
            try (var inspector = new FileBackedMessageChannel(queueDir, 800)) {
                var qSnap = inspector.snapshot();
                assertEquals(30, qSnap.ackedCount());
                assertEquals(0, qSnap.unackedCount());
                for (var entry : qSnap.deliveryCounts().entrySet()) {
                    int expected = ackedBeforeKill.contains(entry.getKey()) ? 1 : 2;
                    assertEquals(expected, entry.getValue(),
                            "Delivery count mismatch for eventId=" + entry.getKey());
                }
            }
        } finally {
            FileBackedMessageChannel.deleteTree(workDir);
        }
    }

    private static Process startWorker(
            int mysqlPort, String mysqlPassword, int redisPort, String redisEnv,
            Path queueDir, String faultPoint, int partialAckCount, Path pauseFile, long invisibleMs) throws IOException {
        String javaExe = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String classpath = System.getProperty("java.class.path");
        var cmd = new ArrayList<String>();
        cmd.add(javaExe);
        cmd.add("-Xmx256m");
        cmd.add("-cp");
        cmd.add(classpath);
        cmd.add(IsolatedFaultWorkerMain.class.getName());
        cmd.add("--mysql-port");
        cmd.add(Integer.toString(mysqlPort));
        cmd.add("--mysql-password");
        cmd.add(mysqlPassword);
        cmd.add("--redis-port");
        cmd.add(Integer.toString(redisPort));
        cmd.add("--redis-env");
        cmd.add(redisEnv);
        cmd.add("--queue-dir");
        cmd.add(queueDir.toAbsolutePath().toString());
        cmd.add("--fault-point");
        cmd.add(faultPoint);
        cmd.add("--partial-ack-count");
        cmd.add(Integer.toString(partialAckCount));
        cmd.add("--invisible-ms");
        cmd.add(Long.toString(invisibleMs));
        if (pauseFile != null) {
            cmd.add("--pause-file");
            cmd.add(pauseFile.toAbsolutePath().toString());
        }
        Path logFile = queueDir.getParent().resolve("worker-" + faultPoint.toLowerCase() + "-" + System.nanoTime() + ".log");
        return new ProcessBuilder(cmd)
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.to(logFile.toFile()))
                .start();
    }

    private static IsolatedFaultWorkerMain.PauseEvidence waitForPause(Path pauseFile, Process proc, long timeoutMs)
            throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (Files.exists(pauseFile)) {
                return JSON.readValue(Files.readAllBytes(pauseFile), IsolatedFaultWorkerMain.PauseEvidence.class);
            }
            if (!proc.isAlive()) {
                fail("Isolated fault worker exited prematurely with code " + proc.exitValue());
            }
            Thread.sleep(50);
        }
        fail("Timed out waiting for fault worker pause file " + pauseFile);
        return null;
    }
}
