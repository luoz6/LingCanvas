package com.lingcanvas.ai.campaign;

import com.lingcanvas.ai.outbox.LocalEvents;
import com.lingcanvas.ai.trade.TradeMessages;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.rocketmq.client.apis.message.MessageView;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DeadlockLoserDataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.BadSqlGrammarException;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import static com.lingcanvas.ai.trade.Trade.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Stage B (B01-B05) comprehensive functional & fault-isolation verification covering F01, F03, F04, F05
 * (F02 real OS process kill & restart is verified in FaultInjectionHarnessTest).
 */
@EnabledIfEnvironmentVariable(named = "AI_CREATION_TEST_PORT", matches = "[0-9]+")
@EnabledIfEnvironmentVariable(named = "AI_CAMPAIGN_TEST_REDIS_PORT", matches = "[0-9]+")
class CampaignConfirmationFaultIsolationTest {

    private int mysqlPort() { return Integer.parseInt(System.getenv("AI_CREATION_TEST_PORT")); }
    private String mysqlPassword() { return System.getenv("AI_CREATION_TEST_PASSWORD"); }
    private int redisPort() { return Integer.parseInt(System.getenv("AI_CAMPAIGN_TEST_REDIS_PORT")); }

    private CampaignConfirmation createConfirmation(
            ThirtyOrderFixture fixture, SimpleMeterRegistry meters,
            CampaignConfirmationExceptions exceptions, CampaignConfirmation.Config config,
            TransactionTemplate customOuterTx) {
        var messages = new TradeMessages(null, fixture.events(), fixture.json(), meters);
        return new CampaignConfirmation(
                fixture.db(), fixture.tx(), messages, fixture.runtime(), fixture.reservations(),
                fixture.tasks(), fixture.budget(), meters, exceptions, config,
                CampaignConfirmation.ConfirmationHook.NOOP, customOuterTx);
    }

    private static void waitUntil(java.util.function.BooleanSupplier condition, long timeoutMs, String desc) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline, "Timed out waiting for: " + desc);
            Thread.sleep(25);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 17, 30})
    void f01_expiredOrderAtPositionIsRejectedInlineWithZeroBatchRollback(int expiredPosition) throws Exception {
        Path queueDir = Files.createTempDirectory("f01-exp-" + expiredPosition + "-");
        var meters = new SimpleMeterRegistry();
        try (var fixture = ThirtyOrderFixture.create(mysqlPort(), mysqlPassword(), redisPort())) {
            var target = fixture.orders().get(expiredPosition - 1);
            fixture.db().update("UPDATE campaign_intent SET accepted_at=UTC_TIMESTAMP(3)-INTERVAL 35 SECOND, confirm_by=UTC_TIMESTAMP(3)-INTERVAL 2 SECOND WHERE reservation_id=?",
                    id(target.reservationId()));

            var seeds = fixture.loadConfirmEvents();
            FileBackedMessageChannel.seed(queueDir, seeds);
            var exceptions = new CampaignConfirmationExceptions(fixture.db(), fixture.tx(), fixture.json(), meters, "campaign-ops-quarantine");
            var confirmation = createConfirmation(fixture, meters, exceptions, CampaignConfirmation.Config.defaults(1, 200), null);

            try (var channel = new FileBackedMessageChannel(queueDir, 5_000);
                 var runner = confirmation.startRunner(channel, 1)) {
                waitUntil(() -> {
                    try { return channel.snapshot().ackedCount() == 30; } catch (Exception e) { return false; }
                }, 10_000, "all 30 acked");
            }

            // ZERO rollbacks! 1 single batch transaction rejected the expired row inline and confirmed the other 29.
            assertEquals(1.0, meters.get("ai.campaign.confirm.tx.attempts").tag("path", "batch").tag("retry", "false").counter().count());
            assertNull(meters.find("ai.campaign.confirm.split").counter(), "Inline expiry must never trigger batch split");
            var snap = fixture.captureLedgerSnapshot();
            assertEquals(29, snap.confirmedIntents());
            assertEquals(1, snap.rejectedIntents());
            assertEquals(0, snap.queuedIntents());
            assertEquals(1, snap.available());
            assertEquals(29, snap.reservedCount());
            assertEquals(29, snap.orderCreateOutboxCount());
            snap.assertConserved();
            assertEquals("QUEUE_EXPIRED", fixture.db().queryForObject(
                    "SELECT reason FROM campaign_intent WHERE reservation_id=?", String.class, id(target.reservationId())));
        } finally {
            FileBackedMessageChannel.deleteTree(queueDir);
            meters.close();
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 17, 30})
    void f01_corruptedSnapshotAtPositionBinarySplitsIsolatesOnlyBadOrderAndConfirmsOther29(int badPosition) throws Exception {
        Path queueDir = Files.createTempDirectory("f01-snap-" + badPosition + "-");
        var meters = new SimpleMeterRegistry();
        try (var fixture = ThirtyOrderFixture.create(mysqlPort(), mysqlPassword(), redisPort())) {
            var bad = fixture.orders().get(badPosition - 1);
            // Corrupt snapshot campaignId so batch detects invalid snapshot and rolls back -> binary splits to isolate only badPosition.
            fixture.db().update("""
                    UPDATE purchase_request
                       SET snapshot=JSON_SET(snapshot, '$.campaignId', '999999999')
                     WHERE purchase_no=?
                    """, id(bad.purchaseNo()));

            var seeds = fixture.loadConfirmEvents();
            String badEventId = seeds.get(badPosition - 1).eventId();
            FileBackedMessageChannel.seed(queueDir, seeds);
            var exceptions = new CampaignConfirmationExceptions(fixture.db(), fixture.tx(), fixture.json(), meters, "campaign-ops-quarantine");
            var confirmation = createConfirmation(fixture, meters, exceptions, CampaignConfirmation.Config.defaults(1, 200), null);

            try (var channel = new FileBackedMessageChannel(queueDir, 5_000);
                 var runner = confirmation.startRunner(channel, 1)) {
                waitUntil(() -> {
                    try { return channel.snapshot().ackedCount() == 30; } catch (Exception e) { return false; }
                }, 15_000, "all 30 settled (29 confirmed + 1 isolated)");
            }

            // Total tx attempts must fit within 12-attempt budget (<= 11 for 30 items, 1 bad leaf).
            double totalAttempts = meters.find("ai.campaign.confirm.tx.attempts").counters().stream()
                    .mapToDouble(c -> c.count()).sum();
            assertTrue(totalAttempts <= 12.0, "Expected <= 12 tx attempts for 1 bad leaf, actual=" + totalAttempts);
            // Patch #9: exact split metrics (29 normal orders impacted on first rollback, 1 quarantine success).
            assertEquals(29.0, meters.get("ai.campaign.confirm.rollback.first.impact")
                    .tag("path", "batch").tag("cause", "isolatable_data").counter().count());
            assertTrue(meters.get("ai.campaign.confirm.rollback.total.impact")
                    .tag("path", "batch").tag("cause", "isolatable_data").counter().count() >= 30.0);
            assertTrue(meters.get("ai.campaign.confirm.tx.rollback")
                    .tag("path", "batch").tag("cause", "isolatable_data").counter().count() >= 1.0);
            assertEquals(1.0, meters.get("ai.campaign.confirm.quarantine.success")
                    .tag("source", "single").counter().count());

            var snap = fixture.captureLedgerSnapshot();
            assertEquals(29, snap.confirmedIntents());
            assertEquals(1, snap.queuedIntents());
            assertEquals(1, snap.available());
            assertEquals(29, snap.reservedCount());
            assertEquals(29, snap.reserveFlows());
            assertEquals(29, snap.orderCreateOutboxCount());
            assertEquals(29, snap.consumedConfirmEvents());
            snap.assertConserved();

            // Bad event is durably ISOLATED with verified event:<eventId> key and not marked consumed.
            var excRow = fixture.db().queryForMap("""
                    SELECT identity_key, verified_event_id, error_code, status, owner, audit_ref
                      FROM campaign_confirmation_exception
                     WHERE consumer_group=? AND verified_event_id=?
                    """, CampaignConfirmation.GROUP, badEventId);
            assertEquals("event:" + badEventId, excRow.get("identity_key"));
            assertEquals("INVALID_SNAPSHOT", excRow.get("error_code"));
            assertEquals("ISOLATED", excRow.get("status"));
            assertEquals("campaign-ops-quarantine", excRow.get("owner"));
            assertNotNull(excRow.get("audit_ref"));
        } finally {
            FileBackedMessageChannel.deleteTree(queueDir);
            meters.close();
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 17, 30})
    void f01_singleRowSqlIntegrityErrorAtPositionIsolatesOnlyBadRowAndConfirmsOther29(int badPosition) throws Exception {
        Path queueDir = Files.createTempDirectory("f01-sql-" + badPosition + "-");
        var meters = new SimpleMeterRegistry();
        try (var fixture = ThirtyOrderFixture.create(mysqlPort(), mysqlPassword(), redisPort())) {
            var bad = fixture.orders().get(badPosition - 1);
            // Pre-insert a conflicting stock_flow row so MySQL raises real DuplicateKeyException (1062) on uk_stock_operation!
            fixture.db().update("""
                    INSERT INTO campaign_stock_flow(flow_id,campaign_id,reservation_id,operation,delta)
                    VALUES (?,?,?,'RESERVE',-1)
                    """, id(newId()), fixture.campaignId(), id(bad.reservationId()));

            var seeds = fixture.loadConfirmEvents();
            String badEventId = seeds.get(badPosition - 1).eventId();
            FileBackedMessageChannel.seed(queueDir, seeds);
            var exceptions = new CampaignConfirmationExceptions(fixture.db(), fixture.tx(), fixture.json(), meters, "campaign-ops-quarantine");
            var confirmation = createConfirmation(fixture, meters, exceptions, CampaignConfirmation.Config.defaults(1, 200), null);

            try (var channel = new FileBackedMessageChannel(queueDir, 5_000);
                 var runner = confirmation.startRunner(channel, 1)) {
                waitUntil(() -> {
                    try { return channel.snapshot().ackedCount() == 30; } catch (Exception e) { return false; }
                }, 15_000, "all 30 settled after SQL 1062 isolation at position " + badPosition);
            }

            double totalAttempts = meters.find("ai.campaign.confirm.tx.attempts").counters().stream()
                    .mapToDouble(c -> c.count()).sum();
            assertTrue(totalAttempts <= 12.0, "Expected <= 12 tx attempts for SQL 1062 at pos " + badPosition + ", actual=" + totalAttempts);
            assertEquals(29.0, meters.get("ai.campaign.confirm.rollback.first.impact")
                    .tag("path", "batch").tag("cause", "isolatable_data").counter().count());
            assertEquals(1.0, meters.get("ai.campaign.confirm.quarantine.success")
                    .tag("source", "single").counter().count());
            assertEquals(29, fixture.db().queryForObject(
                    "SELECT COUNT(*) FROM campaign_intent WHERE campaign_id=? AND state='CONFIRMED'",
                    Integer.class, fixture.campaignId()));
            assertEquals(1, fixture.db().queryForObject(
                    "SELECT available FROM campaign WHERE campaign_id=?", Integer.class, fixture.campaignId()));
            assertEquals("ISOLATED", fixture.db().queryForObject("""
                    SELECT status FROM campaign_confirmation_exception
                     WHERE consumer_group=? AND identity_key=?
                    """, String.class, CampaignConfirmation.GROUP, "event:" + badEventId));
        } finally {
            FileBackedMessageChannel.deleteTree(queueDir);
            meters.close();
        }
    }

    @Test
    void patch01_genuineSharedSqlIntegrityFaultAcrossDisjointSubbatchesHaltsWithoutFalseQuarantine() throws Exception {
        Path queueDir = Files.createTempDirectory("patch01-shared-sql-");
        var meters = new SimpleMeterRegistry();
        try (var fixture = ThirtyOrderFixture.create(mysqlPort(), mysqlPassword(), redisPort(), 8, 8)) {
            FileBackedMessageChannel.seed(queueDir, fixture.loadConfirmEvents());
            var calls = new AtomicInteger();
            var sharedIntegrityTx = new TransactionTemplate(fixture.tx().getTransactionManager()) {
                { setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW); }
                @Override public <T> T execute(TransactionCallback<T> action) {
                    calls.incrementAndGet();
                    return super.execute(status -> {
                        // Enter callback so enteredTx=true, then raise identical SQL 1062 across every sub-batch!
                        action.doInTransaction(status);
                        throw new DuplicateKeyException("Global trigger/schema integrity fault",
                                new java.sql.SQLException("Duplicate entry", "23000", 1062));
                    });
                }
            };
            var exceptions = new CampaignConfirmationExceptions(fixture.db(), fixture.tx(), fixture.json(), meters, "campaign-ops-quarantine");
            var confirm = createConfirmation(fixture, meters, exceptions, CampaignConfirmation.Config.defaults(1, 200), sharedIntegrityTx);
            try (var channel = new FileBackedMessageChannel(queueDir, 10_000);
                 var runner = confirm.startRunner(channel, 1)) {
                waitUntil(() -> calls.get() >= 5, 10_000, "shared integrity fault halted across disjoint slices");
                Thread.sleep(250);
                // BFS on 8 items: [0..7] (1) -> [0..3] (2, narrowed) -> [4..7] (3, disjoint=2) -> [0..1] (4, narrowed) -> [2..3] (5, disjoint=3 -> HALT!)
                assertEquals(5, calls.get(), "Must halt once 3 disjoint sub-batches fail identically");
                assertEquals(0, channel.snapshot().ackedCount(), "Genuine shared fault must leave all messages un-ACKed");
            }
            assertEquals(0, fixture.db().queryForObject(
                    "SELECT COUNT(*) FROM campaign_confirmation_exception WHERE consumer_group=?",
                    Integer.class, CampaignConfirmation.GROUP),
                    "Genuine shared integrity fault must NOT falsely quarantine healthy single items");
        } finally {
            FileBackedMessageChannel.deleteTree(queueDir);
            meters.close();
        }
    }

    @Test
    void f01_thirtyTwoOrdersWithFourBadRowsExhaustsBudgetPreservesCommittedAndSeparatesRetriesFromFreshOrders() throws Exception {
        Path queueDir = Files.createTempDirectory("f01-budget-");
        var meters = new SimpleMeterRegistry();
        try (var fixture = ThirtyOrderFixture.create(mysqlPort(), mysqlPassword(), redisPort(), 38, 32)) {
            int[] badIndexes = {1, 9, 19, 30}; // 4 bad rows spread across 32 orders.
            for (int idx : badIndexes) {
                fixture.db().update("UPDATE purchase_request SET snapshot=JSON_SET(snapshot,'$.campaignId','999999999') WHERE purchase_no=?",
                        id(fixture.orders().get(idx).purchaseNo()));
            }
            var seeds32 = fixture.loadConfirmEvents();
            FileBackedMessageChannel.seed(queueDir, seeds32);
            var exceptions = new CampaignConfirmationExceptions(fixture.db(), fixture.tx(), fixture.json(), meters, "campaign-ops-quarantine");

            // Wave 1: tight budget (6 attempts) -> must stop early, ACK only committed/isolated, leave unresolved un-ACKed.
            var tightConfig = new CampaignConfirmation.Config(1, 200, 32, 32, 4, 6, 5, 15, 2_000L);
            var tightConfirm = createConfirmation(fixture, meters, exceptions, tightConfig, null);
            try (var channel = new FileBackedMessageChannel(queueDir, 400);
                 var runner = tightConfirm.startRunner(channel, 1)) {
                waitUntil(() -> meters.find("ai.campaign.confirm.budget.exhausted").tag("reason", "tx_attempts").counter() != null
                        && meters.get("ai.campaign.confirm.budget.exhausted").tag("reason", "tx_attempts").counter().count() >= 1.0,
                        10_000, "budget exhaustion triggered");
            }
            FileBackedMessageChannel.QueueSnapshot afterTight;
            try (var inspector = new FileBackedMessageChannel(queueDir, 400)) {
                afterTight = inspector.snapshot();
            }
            assertTrue(afterTight.unackedCount() > 0, "Budget exhaustion must leave unresolved items un-ACKed");
            long committedAfterTight = fixture.captureLedgerSnapshot().confirmedIntents();
            assertEquals(committedAfterTight, fixture.captureLedgerSnapshot().reservedCount());

            // Wave 2: add 6 brand-new first-delivery orders while un-ACKed items redeliver with attempt=2!
            Thread.sleep(500); // allow 400ms invisible window to expire so unresolved items redeliver
            var freshSeeds = new ArrayList<FileBackedMessageChannel.SeedMessage>();
            for (int i = 1; i <= 6; i++) {
                var added = fixture.submitAdditional("f01-fresh-" + i);
                freshSeeds.add(fixture.loadConfirmEvent(added));
            }
            try (var appender = new FileBackedMessageChannel(queueDir, 5_000)) {
                appender.appendSeeds(freshSeeds);
            }

            var normalConfirm = createConfirmation(fixture, meters, exceptions, CampaignConfirmation.Config.defaults(1, 200), null);
            try (var channel = new FileBackedMessageChannel(queueDir, 5_000);
                 var runner = normalConfirm.startRunner(channel, 1)) {
                waitUntil(() -> {
                    try { return channel.snapshot().ackedCount() == 38; } catch (Exception e) { return false; }
                }, 15_000, "all 38 settled (34 confirmed + 4 isolated)");
            }

            // Verify retry group was routed separately from first-delivery group (fresh 6 did not mix with bad retries).
            assertTrue(meters.get("ai.campaign.confirm.group.size").tag("delivery", "retry").summary().count() >= 1);
            assertTrue(meters.get("ai.campaign.confirm.group.size").tag("delivery", "retry").summary().max() <= 4.0,
                    "Retry group transaction size must be capped at 4");
            var finalSnap = fixture.captureLedgerSnapshot();
            assertEquals(34, finalSnap.confirmedIntents());
            assertEquals(4, finalSnap.queuedIntents());
            assertEquals(4, finalSnap.available());
            assertEquals(34, finalSnap.reservedCount());
            assertEquals(34, finalSnap.reserveFlows());
            assertEquals(34, finalSnap.orderCreateOutboxCount());
            finalSnap.assertConserved();
        } finally {
            FileBackedMessageChannel.deleteTree(queueDir);
            meters.close();
        }
    }

    @Test
    void f03_twoInstancesReverseOrderOverlapAndInvisibleWindowRenewalFailure() throws Exception {
        Path q1Dir = Files.createTempDirectory("f03-inst1-");
        Path q2Dir = Files.createTempDirectory("f03-inst2-");
        Path q3Dir = Files.createTempDirectory("f03-renew-");
        var meters = new SimpleMeterRegistry();
        try (var fixture = ThirtyOrderFixture.create(mysqlPort(), mysqlPassword(), redisPort(), 16, 16)) {
            var forward = fixture.loadConfirmEvents();
            var reverse = new ArrayList<>(forward);
            Collections.reverse(reverse);
            FileBackedMessageChannel.seed(q1Dir, forward);
            FileBackedMessageChannel.seed(q2Dir, reverse);

            var exceptions = new CampaignConfirmationExceptions(fixture.db(), fixture.tx(), fixture.json(), meters, "campaign-ops-quarantine");
            var inst1 = createConfirmation(fixture, meters, exceptions, CampaignConfirmation.Config.defaults(2, 200), null);
            var inst2 = createConfirmation(fixture, meters, exceptions, CampaignConfirmation.Config.defaults(2, 200), null);

            // Part A: Two independent consumers process exact same 16 events concurrently in reverse order.
            try (var c1 = new FileBackedMessageChannel(q1Dir, 5_000);
                 var c2 = new FileBackedMessageChannel(q2Dir, 5_000);
                 var r1 = inst1.startRunner(c1, 1);
                 var r2 = inst2.startRunner(c2, 1)) {
                waitUntil(() -> {
                    try { return c1.snapshot().ackedCount() == 16 && c2.snapshot().ackedCount() == 16; }
                    catch (Exception e) { return false; }
                }, 15_000, "both reverse-order instances completed all 16");
            }

            var snap = fixture.captureLedgerSnapshot();
            assertEquals(0, snap.available());
            assertEquals(16, snap.confirmedIntents());
            assertEquals(16, snap.reservedCount());
            assertEquals(16, snap.reserveFlows());
            assertEquals(16, snap.orderCreateOutboxCount());
            assertEquals(16, snap.consumedConfirmEvents());
            snap.assertConserved();
        } finally {
            FileBackedMessageChannel.deleteTree(q1Dir);
            FileBackedMessageChannel.deleteTree(q2Dir);
        }

        // Part B: Invisible window expires & renewal fails -> stops opening transactions, never resurrects expired intent.
        try (var fixture = ThirtyOrderFixture.create(mysqlPort(), mysqlPassword(), redisPort(), 4, 4)) {
            var seeds = fixture.loadConfirmEvents();
            FileBackedMessageChannel.seed(q3Dir, seeds);
            var exceptions = new CampaignConfirmationExceptions(fixture.db(), fixture.tx(), fixture.json(), meters, "campaign-ops-quarantine");
            // invisibleSeconds=1, safetyBufferMs=1500 => immediately triggers renewal check before opening tx!
            var tightWindow = new CampaignConfirmation.Config(1, 200, 32, 32, 4, 12, 5, 1, 1_500L);
            var confirm = createConfirmation(fixture, meters, exceptions, tightWindow, null);

            try (var channel = new FileBackedMessageChannel(q3Dir, 1_000);
                 var runner = confirm.startRunner(channel, 1)) {
                channel.setFailRenewal(true);
                waitUntil(() -> meters.find("ai.campaign.confirm.window.renew").tag("outcome", "failed").counter() != null
                        && meters.get("ai.campaign.confirm.window.renew").tag("outcome", "failed").counter().count() >= 1.0,
                        10_000, "window renewal failure recorded");
            }
            assertTrue(meters.get("ai.campaign.confirm.budget.exhausted").tag("reason", "renewal_failed").counter().count() >= 1.0);
            assertEquals(4, fixture.captureLedgerSnapshot().queuedIntents(), "No tx should run after renewal fails");

            // Expire all 4 intents past confirm_by and verify maintenance rejects them and redelivery cannot resurrect.
            fixture.db().update("UPDATE campaign_intent SET accepted_at=UTC_TIMESTAMP(3)-INTERVAL 35 SECOND, confirm_by=UTC_TIMESTAMP(3)-INTERVAL 1 SECOND, next_check_at='2000-01-01' WHERE campaign_id=?",
                    fixture.campaignId());
            var maintenance = new CampaignQueueMaintenance(fixture.db(), fixture.tx(), fixture.json(),
                    fixture.runtime(), fixture.redis(), fixture.tasks(), fixture.budget(), 64, 8);
            maintenance.scan();
            assertEquals(4, fixture.captureLedgerSnapshot().rejectedIntents());

            // Redeliver with normal window: rejected intents stay REJECTED (never resurrected!).
            Thread.sleep(1_100);
            var normalConfirm = createConfirmation(fixture, meters, exceptions, CampaignConfirmation.Config.defaults(1, 200), null);
            try (var channel = new FileBackedMessageChannel(q3Dir, 5_000);
                 var runner = normalConfirm.startRunner(channel, 1)) {
                waitUntil(() -> {
                    try { return channel.snapshot().ackedCount() == 4; } catch (Exception e) { return false; }
                }, 10_000, "expired redeliveries idempotently acked");
            }
            assertEquals(0, fixture.captureLedgerSnapshot().confirmedIntents());
            assertEquals(4, fixture.captureLedgerSnapshot().rejectedIntents());
            assertEquals(4, fixture.captureLedgerSnapshot().available());
        } finally {
            FileBackedMessageChannel.deleteTree(q3Dir);
            meters.close();
        }
    }

    @Test
    void f04_outageDeadlockLostCommitAckAndSchemaErrorDoNotTriggerSplitStorm() throws Exception {
        // 1. Dependency outage -> 1 attempt only, ZERO splitting, 0 ACKs.
        {
            Path qDir = Files.createTempDirectory("f04-outage-");
            var meters = new SimpleMeterRegistry();
            try (var fixture = ThirtyOrderFixture.create(mysqlPort(), mysqlPassword(), redisPort(), 8, 8)) {
                FileBackedMessageChannel.seed(qDir, fixture.loadConfirmEvents());
                var calls = new AtomicInteger();
                var failingTx = new TransactionTemplate(fixture.tx().getTransactionManager()) {
                    @Override public <T> T execute(TransactionCallback<T> action) {
                        calls.incrementAndGet();
                        throw new DataAccessResourceFailureException("Simulated MySQL outage");
                    }
                };
                var exceptions = new CampaignConfirmationExceptions(fixture.db(), fixture.tx(), fixture.json(), meters, "campaign-ops-quarantine");
                var confirm = createConfirmation(fixture, meters, exceptions, CampaignConfirmation.Config.defaults(1, 200), failingTx);
                try (var channel = new FileBackedMessageChannel(qDir, 10_000);
                     var runner = confirm.startRunner(channel, 1)) {
                    waitUntil(() -> calls.get() >= 1
                            && meters.find("ai.campaign.confirm.tx.outcome").tag("path", "batch").tag("outcome", "dependency_outage").counter() != null,
                            10_000, "outage recorded");
                    Thread.sleep(200);
                    assertEquals(1, calls.get(), "Dependency outage must stop immediately with ZERO splitting");
                    assertEquals(0, channel.snapshot().ackedCount());
                }
                assertNull(meters.find("ai.campaign.confirm.split").counter());
                // Patch #9: pre-tx DB outage must be counted as admission.rejected, NEVER as tx.rollback!
                assertEquals(1.0, meters.get("ai.campaign.confirm.tx.admission.rejected")
                        .tag("path", "batch").tag("reason", "connect").counter().count());
                assertNull(meters.find("ai.campaign.confirm.tx.rollback").counter());
                assertNull(meters.find("ai.campaign.confirm.rollback.first.impact").counter());
            } finally {
                FileBackedMessageChannel.deleteTree(qDir);
                meters.close();
            }
        }

        // 2. Deadlock -> bounded retry up to 3 total attempts (no splitting); succeeds on 3rd attempt.
        {
            Path qDir = Files.createTempDirectory("f04-deadlock-");
            var meters = new SimpleMeterRegistry();
            try (var fixture = ThirtyOrderFixture.create(mysqlPort(), mysqlPassword(), redisPort(), 8, 8)) {
                FileBackedMessageChannel.seed(qDir, fixture.loadConfirmEvents());
                var calls = new AtomicInteger();
                var deadlockTx = new TransactionTemplate(fixture.tx().getTransactionManager()) {
                    { setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW); }
                    @Override public <T> T execute(TransactionCallback<T> action) {
                        if (calls.incrementAndGet() <= 2) {
                            throw new DeadlockLoserDataAccessException("Simulated deadlock", new java.sql.SQLException("Deadlock", "40001", 1213));
                        }
                        return super.execute(action);
                    }
                };
                var exceptions = new CampaignConfirmationExceptions(fixture.db(), fixture.tx(), fixture.json(), meters, "campaign-ops-quarantine");
                var confirm = createConfirmation(fixture, meters, exceptions, CampaignConfirmation.Config.defaults(1, 200), deadlockTx);
                try (var channel = new FileBackedMessageChannel(qDir, 10_000);
                     var runner = confirm.startRunner(channel, 1)) {
                    waitUntil(() -> {
                        try { return channel.snapshot().ackedCount() == 8; } catch (Exception e) { return false; }
                    }, 10_000, "deadlock resolved on 3rd attempt");
                }
                assertEquals(3, calls.get());
                assertNull(meters.find("ai.campaign.confirm.split").counter(), "Deadlock must retry, never split");
                assertEquals(8, fixture.captureLedgerSnapshot().confirmedIntents());
                // Patch #9: 2 confirmed lock rollbacks on 8-item batch -> first.impact=8, total.impact=16, tx.rollback=2.
                assertEquals(2.0, meters.get("ai.campaign.confirm.tx.rollback")
                        .tag("path", "batch").tag("cause", "lock_conflict").counter().count());
                assertEquals(8.0, meters.get("ai.campaign.confirm.rollback.first.impact")
                        .tag("path", "batch").tag("cause", "lock_conflict").counter().count());
                assertEquals(16.0, meters.get("ai.campaign.confirm.rollback.total.impact")
                        .tag("path", "batch").tag("cause", "lock_conflict").counter().count());
            } finally {
                FileBackedMessageChannel.deleteTree(qDir);
                meters.close();
            }
        }

        // 3. Lost commit acknowledgement (TransactionSystemException AFTER real commit) -> primary verify ACKs without splitting or duplicating!
        {
            Path qDir = Files.createTempDirectory("f04-lostack-");
            var meters = new SimpleMeterRegistry();
            try (var fixture = ThirtyOrderFixture.create(mysqlPort(), mysqlPassword(), redisPort(), 8, 8)) {
                FileBackedMessageChannel.seed(qDir, fixture.loadConfirmEvents());
                var calls = new AtomicInteger();
                var uncertainTx = new TransactionTemplate(fixture.tx().getTransactionManager()) {
                    { setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW); }
                    @Override public <T> T execute(TransactionCallback<T> action) {
                        calls.incrementAndGet();
                        super.execute(action);
                        throw new TransactionSystemException("Simulated lost commit ack");
                    }
                };
                var exceptions = new CampaignConfirmationExceptions(fixture.db(), fixture.tx(), fixture.json(), meters, "campaign-ops-quarantine");
                var confirm = createConfirmation(fixture, meters, exceptions, CampaignConfirmation.Config.defaults(1, 200), uncertainTx);
                try (var channel = new FileBackedMessageChannel(qDir, 10_000);
                     var runner = confirm.startRunner(channel, 1)) {
                    waitUntil(() -> {
                        try { return channel.snapshot().ackedCount() == 8; } catch (Exception e) { return false; }
                    }, 10_000, "primary verification acked all 8 committed items");
                }
                assertEquals(1, calls.get(), "Unknown commit outcome must NOT blind-split or re-run");
                assertNull(meters.find("ai.campaign.confirm.split").counter());
                assertEquals(1.0, meters.get("ai.campaign.confirm.tx.outcome").tag("path", "batch").tag("outcome", "outcome_unknown").counter().count());
                // Patch #9: OUTCOME_UNKNOWN must NEVER be counted in tx.rollback or rollback.*.impact!
                assertEquals(1.0, meters.get("ai.campaign.confirm.tx.outcome.unknown").tag("path", "batch").counter().count());
                assertNull(meters.find("ai.campaign.confirm.tx.rollback").counter());
                assertNull(meters.find("ai.campaign.confirm.rollback.first.impact").counter());
                assertNull(meters.find("ai.campaign.confirm.rollback.total.impact").counter());
                var snap = fixture.captureLedgerSnapshot();
                assertEquals(8, snap.confirmedIntents());
                assertEquals(0, snap.available());
                snap.assertConserved();
            } finally {
                FileBackedMessageChannel.deleteTree(qDir);
                meters.close();
            }
        }

        // 4. Shared SQL grammar/schema error -> 1 attempt only, ZERO splitting, 0 ACKs.
        {
            Path qDir = Files.createTempDirectory("f04-schema-");
            var meters = new SimpleMeterRegistry();
            try (var fixture = ThirtyOrderFixture.create(mysqlPort(), mysqlPassword(), redisPort(), 6, 6)) {
                FileBackedMessageChannel.seed(qDir, fixture.loadConfirmEvents());
                var calls = new AtomicInteger();
                var brokenSqlTx = new TransactionTemplate(fixture.tx().getTransactionManager()) {
                    @Override public <T> T execute(TransactionCallback<T> action) {
                        calls.incrementAndGet();
                        throw new BadSqlGrammarException("confirm", "SELECT bad_col", new java.sql.SQLException("Unknown column", "42S22", 1054));
                    }
                };
                var exceptions = new CampaignConfirmationExceptions(fixture.db(), fixture.tx(), fixture.json(), meters, "campaign-ops-quarantine");
                var confirm = createConfirmation(fixture, meters, exceptions, CampaignConfirmation.Config.defaults(1, 200), brokenSqlTx);
                try (var channel = new FileBackedMessageChannel(qDir, 10_000);
                     var runner = confirm.startRunner(channel, 1)) {
                    waitUntil(() -> calls.get() >= 1
                            && meters.find("ai.campaign.confirm.tx.outcome").tag("path", "batch").tag("outcome", "error").counter() != null,
                            10_000, "shared schema error recorded");
                    Thread.sleep(200);
                    assertEquals(1, calls.get(), "Shared schema defect must halt immediately with ZERO splitting");
                    assertEquals(0, channel.snapshot().ackedCount());
                }
                assertNull(meters.find("ai.campaign.confirm.split").counter());
            } finally {
                FileBackedMessageChannel.deleteTree(qDir);
                meters.close();
            }
        }
    }

    @Test
    void f05_malformedForgedMixedFenceUnknownCountConsumedButQueuedAndFullB05QuarantineReplayLifecycle() throws Exception {
        Path qDir = Files.createTempDirectory("f05-all-");
        var meters = new SimpleMeterRegistry();
        try (var fixture = ThirtyOrderFixture.create(mysqlPort(), mysqlPassword(), redisPort(), 10, 8)) {
            var orders = fixture.orders();
            var seeds = fixture.loadConfirmEvents();
            var exceptions = new CampaignConfirmationExceptions(fixture.db(), fixture.tx(), fixture.json(), meters, "campaign-ops-quarantine");
            var confirm = createConfirmation(fixture, meters, exceptions, CampaignConfirmation.Config.defaults(1, 200), null);

            // 1. Malformed JSON + unverified forged eventId claiming order[0]'s real eventId with wrong reservationId!
            var realSeed0 = seeds.get(0);
            String forgedPayload = String.format(
                    "{\"schemaVersion\":1,\"eventId\":\"%s\",\"bizId\":\"%s\",\"traceId\":\"forged\",\"occurredAt\":\"2026-12-29T00:00:00Z\",\"payload\":{\"purchaseNo\":\"%s\",\"reservationId\":\"999999999999\",\"campaignId\":\"%d\",\"epoch\":\"%d\"}}",
                    realSeed0.eventId(), orders.get(0).purchaseNo(), orders.get(0).purchaseNo(), fixture.campaignId(), fixture.epoch());
            var malformedSeed = new FileBackedMessageChannel.SeedMessage(
                    "malformed-msg-1", CAMPAIGN_CONFIRM, "1", "{not-valid-json", System.currentTimeMillis());
            var forgedSeed = new FileBackedMessageChannel.SeedMessage(
                    "forged-msg-1", CAMPAIGN_CONFIRM, orders.get(0).purchaseNo(), forgedPayload, System.currentTimeMillis());

            // 1a. Verify OPEN-only (no owner configured) does NOT ACK malformed message!
            Path qOpenDir = Files.createTempDirectory("f05-open-no-ack-");
            try {
                FileBackedMessageChannel.seed(qOpenDir, List.of(malformedSeed));
                var openOnlyExceptions = new CampaignConfirmationExceptions(fixture.db(), fixture.tx(), fixture.json(), meters, "");
                var openOnlyConfirm = createConfirmation(fixture, meters, openOnlyExceptions, CampaignConfirmation.Config.defaults(1, 200), null);
                try (var ch = new FileBackedMessageChannel(qOpenDir, 10_000);
                     var runner = openOnlyConfirm.startRunner(ch, 1)) {
                    waitUntil(() -> fixture.db().queryForObject(
                            "SELECT COUNT(*) FROM campaign_confirmation_exception WHERE consumer_group=? AND message_id='malformed-msg-1' AND status='OPEN'",
                            Integer.class, CampaignConfirmation.GROUP) == 1, 8_000, "OPEN record persisted");
                    Thread.sleep(150);
                    assertEquals(0, ch.snapshot().ackedCount(), "OPEN (non-ISOLATED) exception must NOT be ACKed");
                }
            } finally {
                FileBackedMessageChannel.deleteTree(qOpenDir);
            }

            // 1b. With auto-isolate owner configured: malformed + forged are quarantined under message:* (NOT event:<real0>!),
            //     so realSeed0 is NOT blocked and confirms cleanly!
            FileBackedMessageChannel.seed(qDir, List.of(malformedSeed, forgedSeed, realSeed0));
            try (var ch = new FileBackedMessageChannel(qDir, 5_000);
                 var runner = confirm.startRunner(ch, 1)) {
                waitUntil(() -> {
                    try { return ch.snapshot().ackedCount() == 3; } catch (Exception e) { return false; }
                }, 10_000, "malformed + forged isolated and realSeed0 confirmed");
            }
            assertEquals("CONFIRMED", fixture.db().queryForObject(
                    "SELECT state FROM campaign_intent WHERE reservation_id=?", String.class, id(orders.get(0).reservationId())));
            assertEquals(0, fixture.db().queryForObject(
                    "SELECT COUNT(*) FROM campaign_confirmation_exception WHERE identity_key=?",
                    Integer.class, "event:" + realSeed0.eventId()),
                    "Unverified forged eventId must NEVER create event:<id> quarantine entry");
            assertTrue(fixture.db().queryForObject(
                    "SELECT COUNT(*) FROM campaign_confirmation_exception WHERE identity_key LIKE 'message:%' AND verified_event_id IS NULL AND status='ISOLATED'",
                    Integer.class) >= 2);

            // 2. Mixed fence: order[0] (already CONFIRMED terminal, clear consumed_event to simulate late delivery) +
            //    order[1] (QUEUED) delivered together while campaign_runtime is REBUILDING!
            fixture.db().update("DELETE FROM consumed_event WHERE consumer_group=? AND event_id=?",
                    CampaignConfirmation.GROUP, realSeed0.eventId());
            fixture.db().update("UPDATE campaign_runtime SET state='REBUILDING' WHERE campaign_id=?", fixture.campaignId());
            Path qFenceDir = Files.createTempDirectory("f05-fence-");
            try {
                FileBackedMessageChannel.seed(qFenceDir, List.of(realSeed0, seeds.get(1)));
                try (var ch = new FileBackedMessageChannel(qFenceDir, 10_000);
                     var runner = confirm.startRunner(ch, 1)) {
                    waitUntil(() -> {
                        try { return ch.snapshot().ackedCount() == 1; } catch (Exception e) { return false; }
                    }, 10_000, "verified terminal order[0] completed even during REBUILDING");
                    Thread.sleep(200);
                    assertEquals(1, ch.snapshot().unackedCount(), "Fenced QUEUED order[1] must stay un-ACKed");
                }
                assertEquals(1, fixture.db().queryForObject(
                        "SELECT COUNT(*) FROM consumed_event WHERE consumer_group=? AND event_id=?",
                        Integer.class, CampaignConfirmation.GROUP, realSeed0.eventId()));
                assertEquals(0, fixture.db().queryForObject(
                        "SELECT COUNT(*) FROM consumed_event WHERE consumer_group=? AND event_id=?",
                        Integer.class, CampaignConfirmation.GROUP, seeds.get(1).eventId()),
                        "Fenced QUEUED item must NEVER be marked consumed");
                assertEquals("QUEUED", fixture.db().queryForObject(
                        "SELECT state FROM campaign_intent WHERE reservation_id=?", String.class, id(orders.get(1).reservationId())));
            } finally {
                fixture.db().update("UPDATE campaign_runtime SET state='OPEN' WHERE campaign_id=?", fixture.campaignId());
                FileBackedMessageChannel.deleteTree(qFenceDir);
            }

            // 3. Unknown JDBC batch update count (-2 / BatchUpdateCountException) -> NOT poison, verifies individually and commits!
            Path qUnknownDir = Files.createTempDirectory("f05-unknown-count-");
            try {
                FileBackedMessageChannel.seed(qUnknownDir, List.of(seeds.get(1), seeds.get(2)));
                var threwOnce = new AtomicInteger();
                var flakyCountTx = new TransactionTemplate(fixture.tx().getTransactionManager()) {
                    { setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW); }
                    @Override public <T> T execute(TransactionCallback<T> action) {
                        if (threwOnce.incrementAndGet() == 1) {
                            throw new LocalEvents.BatchUpdateCountException("Simulated -2 SUCCESS_NO_INFO");
                        }
                        return super.execute(action);
                    }
                };
                var flakyConfirm = createConfirmation(fixture, meters, exceptions, CampaignConfirmation.Config.defaults(1, 200), flakyCountTx);
                try (var ch = new FileBackedMessageChannel(qUnknownDir, 10_000);
                     var runner = flakyConfirm.startRunner(ch, 1)) {
                    waitUntil(() -> {
                        try { return ch.snapshot().ackedCount() == 2; } catch (Exception e) { return false; }
                    }, 10_000, "unknown count recovered via single verification");
                }
                assertEquals("CONFIRMED", fixture.db().queryForObject(
                        "SELECT state FROM campaign_intent WHERE reservation_id=?", String.class, id(orders.get(1).reservationId())));
                assertEquals("CONFIRMED", fixture.db().queryForObject(
                        "SELECT state FROM campaign_intent WHERE reservation_id=?", String.class, id(orders.get(2).reservationId())));
                assertEquals(0, fixture.db().queryForObject(
                        "SELECT COUNT(*) FROM campaign_confirmation_exception WHERE verified_event_id IN (?,?)",
                        Integer.class, seeds.get(1).eventId(), seeds.get(2).eventId()),
                        "Unknown batch update count must NOT quarantine valid events as poison");
            } finally {
                FileBackedMessageChannel.deleteTree(qUnknownDir);
            }

            // 4. Consumed-but-QUEUED anomaly -> MUST alert & isolate, NEVER treat as success!
            Path qAnomalyDir = Files.createTempDirectory("f05-anomaly-");
            try {
                fixture.db().update("INSERT INTO consumed_event(consumer_group,event_id) VALUES (?,?)",
                        CampaignConfirmation.GROUP, seeds.get(3).eventId());
                FileBackedMessageChannel.seed(qAnomalyDir, List.of(seeds.get(3)));
                try (var ch = new FileBackedMessageChannel(qAnomalyDir, 5_000);
                     var runner = confirm.startRunner(ch, 1)) {
                    waitUntil(() -> {
                        try { return ch.snapshot().ackedCount() == 1; } catch (Exception e) { return false; }
                    }, 10_000, "consumed-but-queued quarantined");
                }
                assertTrue(meters.get("ai.campaign.confirm.anomaly").tag("reason", "consumed_but_queued").counter().count() >= 1.0);
                assertEquals("CONSUMED_BUT_QUEUED", fixture.db().queryForObject(
                        "SELECT error_code FROM campaign_confirmation_exception WHERE identity_key=?",
                        String.class, "event:" + seeds.get(3).eventId()));
            } finally {
                FileBackedMessageChannel.deleteTree(qAnomalyDir);
            }

            // 5. Full B05 quarantine -> auto-replay skip -> expiry not blocked -> in-flight skip -> manual replay -> RESOLVED!
            var badOrder = orders.get(4);
            var badSeed = seeds.get(4);
            var expiredIsolatedOrder = orders.get(5);
            var expiredIsolatedSeed = seeds.get(5);
            String origSnapshot4 = fixture.db().queryForObject(
                    "SELECT snapshot FROM purchase_request WHERE purchase_no=?", String.class, id(badOrder.purchaseNo()));
            fixture.db().update("UPDATE purchase_request SET snapshot=JSON_SET(snapshot,'$.campaignId','999999999') WHERE purchase_no IN (?,?)",
                    id(badOrder.purchaseNo()), id(expiredIsolatedOrder.purchaseNo()));
            fixture.db().update("UPDATE outbox_event SET state='SENT', attempts=1 WHERE event_id IN (?,?)",
                    badSeed.eventId(), expiredIsolatedSeed.eventId());

            Path qQuarantineDir = Files.createTempDirectory("f05-b05-");
            try {
                // Step 5a: Both hit INVALID_SNAPSHOT -> ISOLATED.
                FileBackedMessageChannel.seed(qQuarantineDir, List.of(badSeed, expiredIsolatedSeed));
                try (var ch = new FileBackedMessageChannel(qQuarantineDir, 5_000);
                     var runner = confirm.startRunner(ch, 1)) {
                    waitUntil(() -> {
                        try { return ch.snapshot().ackedCount() == 2; } catch (Exception e) { return false; }
                    }, 10_000, "both bad items isolated");
                }
                assertEquals("ISOLATED", exceptions.activeEventStatus(CampaignConfirmation.GROUP, badSeed.eventId()));

                // Step 5b: Maintenance scan MUST skip auto-replay for unexpired ISOLATED badOrder,
                //          while STILL rejecting expiredIsolatedOrder as QUEUE_EXPIRED!
                fixture.db().update("UPDATE campaign_intent SET next_check_at='2000-01-01' WHERE reservation_id=?",
                        id(badOrder.reservationId()));
                fixture.db().update("UPDATE campaign_intent SET accepted_at=UTC_TIMESTAMP(3)-INTERVAL 35 SECOND, confirm_by=UTC_TIMESTAMP(3)-INTERVAL 1 SECOND, next_check_at='2000-01-01' WHERE reservation_id=?",
                        id(expiredIsolatedOrder.reservationId()));
                var maintenance = new CampaignQueueMaintenance(fixture.db(), fixture.tx(), fixture.json(),
                        fixture.runtime(), fixture.redis(), fixture.tasks(), fixture.budget(),
                        new SimpleObjectProvider<>(meters), new SimpleObjectProvider<>(exceptions), 64, 8);
                maintenance.scan();
                assertEquals("SENT", fixture.db().queryForObject(
                        "SELECT state FROM outbox_event WHERE event_id=?", String.class, badSeed.eventId()),
                        "Isolated event must NOT be auto-replayed to PENDING");
                assertTrue(meters.get("ai.campaign.confirm.replay").tag("outcome", "isolated").counter().count() >= 1.0);
                assertEquals("REJECTED", fixture.db().queryForObject(
                        "SELECT state FROM campaign_intent WHERE reservation_id=?", String.class, id(expiredIsolatedOrder.reservationId())),
                        "Expiry settlement must NOT be blocked by isolation");
                assertEquals("QUEUE_EXPIRED", fixture.db().queryForObject(
                        "SELECT reason FROM campaign_intent WHERE reservation_id=?", String.class, id(expiredIsolatedOrder.reservationId())));

                // Step 5c: In-flight copy of ISOLATED badSeed arrives -> skipped & ACKed without running business logic.
                Path qInflightDir = Files.createTempDirectory("f05-inflight-");
                try {
                    FileBackedMessageChannel.seed(qInflightDir, List.of(badSeed));
                    try (var ch = new FileBackedMessageChannel(qInflightDir, 5_000);
                         var runner = confirm.startRunner(ch, 1)) {
                        waitUntil(() -> {
                            try { return ch.snapshot().ackedCount() == 1; } catch (Exception e) { return false; }
                        }, 8_000, "in-flight isolated copy skipped and acked");
                    }
                    assertTrue(meters.get("ai.campaign.confirm.quarantine").tag("action", "inflight_skip").tag("outcome", "isolated").counter().count() >= 1.0);
                } finally {
                    FileBackedMessageChannel.deleteTree(qInflightDir);
                }

                // Step 5d: Fix root cause (restore snapshot) -> prepareManualReplay -> REPLAY_PENDING -> maintenance skips -> consumer resolves to RESOLVED!
                fixture.db().update("UPDATE purchase_request SET snapshot=? WHERE purchase_no=?",
                        origSnapshot4, id(badOrder.purchaseNo()));
                assertTrue(exceptions.prepareManualReplay(CampaignConfirmation.GROUP, badSeed.eventId(), "ops-alice", "ticket-v92-b05"));
                assertEquals("REPLAY_PENDING", exceptions.activeEventStatus(CampaignConfirmation.GROUP, badSeed.eventId()));
                assertEquals("PENDING", fixture.db().queryForObject(
                        "SELECT state FROM outbox_event WHERE event_id=?", String.class, badSeed.eventId()));
                // Second manual replay while REPLAY_PENDING must be refused!
                assertFalse(exceptions.prepareManualReplay(CampaignConfirmation.GROUP, badSeed.eventId(), "ops-bob", "dup-replay"));
                // Maintenance scan must skip REPLAY_PENDING too (no double scheduling)!
                fixture.db().update("UPDATE outbox_event SET state='SENT' WHERE event_id=?", badSeed.eventId());
                fixture.db().update("UPDATE campaign_intent SET next_check_at='2000-01-01' WHERE reservation_id=?",
                        id(badOrder.reservationId()));
                maintenance.scan();
                assertEquals("SENT", fixture.db().queryForObject(
                        "SELECT state FROM outbox_event WHERE event_id=?", String.class, badSeed.eventId()));
                assertTrue(meters.get("ai.campaign.confirm.replay").tag("outcome", "replay_pending").counter().count() >= 1.0);

                // Deliver replayed event (marked ai.delivery.source=replay) -> confirms & marks exception RESOLVED!
                Path qReplayDir = Files.createTempDirectory("f05-replay-");
                try {
                    var replaySeed = fixture.loadConfirmEvent(badOrder, 0, Map.of(CampaignConfirmation.DELIVERY_SOURCE_PROPERTY, "replay"));
                    FileBackedMessageChannel.seed(qReplayDir, List.of(replaySeed));
                    try (var ch = new FileBackedMessageChannel(qReplayDir, 5_000);
                         var runner = confirm.startRunner(ch, 1)) {
                        waitUntil(() -> {
                            try { return ch.snapshot().ackedCount() == 1; } catch (Exception e) { return false; }
                        }, 10_000, "replayed event confirmed and resolved");
                    }
                } finally {
                    FileBackedMessageChannel.deleteTree(qReplayDir);
                }
                assertEquals("CONFIRMED", fixture.db().queryForObject(
                        "SELECT state FROM campaign_intent WHERE reservation_id=?", String.class, id(badOrder.reservationId())));
                var resolvedRow = fixture.db().queryForMap(
                        "SELECT status, handled_at FROM campaign_confirmation_exception WHERE identity_key=?",
                        "event:" + badSeed.eventId());
                assertEquals("RESOLVED", resolvedRow.get("status"));
                assertNotNull(resolvedRow.get("handled_at"));
            } finally {
                FileBackedMessageChannel.deleteTree(qQuarantineDir);
            }

            // 6. Duplicate user in the SAME pull batch -> splits cleanly and produces exact single-item refusal (ALREADY_RESERVED)!
            var dupOrderA = orders.get(6);
            var dupOrderB = orders.get(7);
            // Force both queued intents (and their purchase_requests) to belong to the SAME user_id to simulate duplicate-user batch!
            fixture.db().update("UPDATE campaign_intent SET user_id=? WHERE reservation_id=?",
                    dupOrderA.userId(), id(dupOrderB.reservationId()));
            fixture.db().update("UPDATE purchase_request SET user_id=? WHERE purchase_no=?",
                    dupOrderA.userId(), id(dupOrderB.purchaseNo()));
            Path qDupUserDir = Files.createTempDirectory("f05-dup-user-");
            try {
                FileBackedMessageChannel.seed(qDupUserDir, List.of(seeds.get(6), seeds.get(7)));
                try (var ch = new FileBackedMessageChannel(qDupUserDir, 5_000);
                     var runner = confirm.startRunner(ch, 1)) {
                    waitUntil(() -> {
                        try { return ch.snapshot().ackedCount() == 2; } catch (Exception e) { return false; }
                    }, 10_000, "duplicate user pair settled");
                }
                var states = fixture.db().queryForList(
                        "SELECT CONCAT(state,':',COALESCE(reason,'')) FROM campaign_intent WHERE reservation_id IN (?,?) ORDER BY state",
                        String.class, id(dupOrderA.reservationId()), id(dupOrderB.reservationId()));
                assertEquals(List.of("CONFIRMED:", "REJECTED:ALREADY_RESERVED"), states);
            } finally {
                FileBackedMessageChannel.deleteTree(qDupUserDir);
            }
        } finally {
            FileBackedMessageChannel.deleteTree(qDir);
            meters.close();
        }
    }

    @Test
    void patch05_perHandleInvisibleWindowRenewalDoesNotMarkUnrenewedSiblingHalfAsRenewed() throws Exception {
        Path queueDir = Files.createTempDirectory("patch05-renew-scope-");
        var meters = new SimpleMeterRegistry();
        try (var fixture = ThirtyOrderFixture.create(mysqlPort(), mysqlPassword(), redisPort(), 8, 8)) {
            // Corrupt index 0 so L0 batch [0..7] fails and splits into left [0..3] and right [4..7].
            fixture.db().update("UPDATE purchase_request SET snapshot=JSON_SET(snapshot,'$.campaignId','999999999') WHERE purchase_no=?",
                    id(fixture.orders().get(0).purchaseNo()));
            var seeds = fixture.loadConfirmEvents();
            Set<String> leftIds = Set.of(seeds.get(0).eventId(), seeds.get(1).eventId(), seeds.get(2).eventId(), seeds.get(3).eventId());
            Set<String> rightIds = Set.of(seeds.get(4).eventId(), seeds.get(5).eventId(), seeds.get(6).eventId(), seeds.get(7).eventId());
            FileBackedMessageChannel.seed(queueDir, seeds);

            // Delay ONLY attempt 1 (600ms) so after L0 fails, remaining invisible time (~1400ms) < safetyBufferMs (1500ms)!
            var attempt = new AtomicInteger();
            var slowFirstTx = new TransactionTemplate(fixture.tx().getTransactionManager()) {
                { setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW); }
                @Override public <T> T execute(TransactionCallback<T> action) {
                    if (attempt.incrementAndGet() == 1) {
                        try { Thread.sleep(600); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                    }
                    return super.execute(action);
                }
            };

            var renewedMessageIds = new CopyOnWriteArrayList<String>();
            var exceptions = new CampaignConfirmationExceptions(fixture.db(), fixture.tx(), fixture.json(), meters, "campaign-ops-quarantine");
            // invisibleSeconds=2, safetyBufferMs=1500 -> renewal triggers once elapsed > 500ms!
            var cfg = new CampaignConfirmation.Config(1, 200, 32, 32, 4, 12, 5, 2, 1_500L);
            var confirm = createConfirmation(fixture, meters, exceptions, cfg, slowFirstTx);

            try (var backing = new FileBackedMessageChannel(queueDir, 5_000)) {
                CampaignConfirmation.MessageChannel spyChannel = new CampaignConfirmation.MessageChannel() {
                    @Override public List<MessageView> receive(int max, Duration inv) { return backing.receive(max, inv); }
                    @Override public CompletableFuture<Void> ackAsync(MessageView view) { return backing.ackAsync(view); }
                    @Override public CompletableFuture<Void> changeInvisibleDurationAsync(MessageView view, Duration inv) {
                        renewedMessageIds.add(view.getMessageId().toString());
                        return backing.changeInvisibleDurationAsync(view, inv);
                    }
                    @Override public void close() { backing.close(); }
                };
                try (var runner = confirm.startRunner(spyChannel, 1)) {
                    waitUntil(() -> {
                        try { return backing.snapshot().ackedCount() == 8; } catch (Exception e) { return false; }
                    }, 15_000, "all 8 items settled with per-handle renewals");
                }
            }

            // BOTH left half [0..3] AND right half [4..7] must have had their own handles renewed independently!
            assertTrue(renewedMessageIds.containsAll(leftIds), "Left half handles must be renewed: " + renewedMessageIds);
            assertTrue(renewedMessageIds.containsAll(rightIds),
                    "Right half handles MUST ALSO be renewed (left renewal must NOT mark right half as renewed): " + renewedMessageIds);
            assertTrue(meters.get("ai.campaign.confirm.window.renew").tag("outcome", "ok").counter().count() >= 2.0,
                    "Expected separate renewal calls for left half and right half");
            assertEquals(7, fixture.captureLedgerSnapshot().confirmedIntents());
            assertEquals(1, fixture.captureLedgerSnapshot().queuedIntents());
        } finally {
            FileBackedMessageChannel.deleteTree(queueDir);
            meters.close();
        }
    }

    @Test
    void patch06_manualReplayFailureLifecycleDeterministicTempExhaustedAndExpired() throws Exception {
        var meters = new SimpleMeterRegistry();
        try (var fixture = ThirtyOrderFixture.create(mysqlPort(), mysqlPassword(), redisPort(), 6, 6)) {
            var orders = fixture.orders();
            var seeds = fixture.loadConfirmEvents();
            var exceptions = new CampaignConfirmationExceptions(fixture.db(), fixture.tx(), fixture.json(), meters, "campaign-ops-quarantine");
            var confirm = createConfirmation(fixture, meters, exceptions, CampaignConfirmation.Config.defaults(1, 200), null);

            // Prepare 4 bad orders (index 0: deterministic failure -> re-replay -> RESOLVED;
            // index 1: temporary failure bounded retries -> ISOLATED;
            // index 2: expired while REPLAY_PENDING settled by maintenance;
            // index 3: expired while REPLAY_PENDING settled inline by consumer).
            String origSnap0 = fixture.db().queryForObject("SELECT snapshot FROM purchase_request WHERE purchase_no=?",
                    String.class, id(orders.get(0).purchaseNo()));
            String origSnap1 = fixture.db().queryForObject("SELECT snapshot FROM purchase_request WHERE purchase_no=?",
                    String.class, id(orders.get(1).purchaseNo()));
            for (int i = 0; i < 4; i++) {
                fixture.db().update("UPDATE purchase_request SET snapshot=JSON_SET(snapshot,'$.campaignId','999999999') WHERE purchase_no=?",
                        id(orders.get(i).purchaseNo()));
                fixture.db().update("UPDATE outbox_event SET state='SENT', attempts=1 WHERE event_id=?", seeds.get(i).eventId());
            }

            // Isolate all 4 initially.
            Path qInit = Files.createTempDirectory("patch06-init-");
            try {
                FileBackedMessageChannel.seed(qInit, seeds.subList(0, 4));
                try (var ch = new FileBackedMessageChannel(qInit, 5_000);
                     var runner = confirm.startRunner(ch, 1)) {
                    waitUntil(() -> {
                        try { return ch.snapshot().ackedCount() == 4; } catch (Exception e) { return false; }
                    }, 10_000, "initial 4 isolated");
                }
            } finally {
                FileBackedMessageChannel.deleteTree(qInit);
            }

            // 1. Deterministic failure during manual replay -> REPLAY_PENDING returns to ISOLATED with full audit!
            assertTrue(exceptions.prepareManualReplay(CampaignConfirmation.GROUP, seeds.get(0).eventId(), "ops-alice", "ticket-det-1"));
            Path qDet = Files.createTempDirectory("patch06-det-");
            try {
                var replaySeed0 = fixture.loadConfirmEvent(orders.get(0), 0, Map.of(CampaignConfirmation.DELIVERY_SOURCE_PROPERTY, "replay"));
                FileBackedMessageChannel.seed(qDet, List.of(replaySeed0));
                try (var ch = new FileBackedMessageChannel(qDet, 5_000);
                     var runner = confirm.startRunner(ch, 1)) {
                    waitUntil(() -> {
                        try { return ch.snapshot().ackedCount() == 1; } catch (Exception e) { return false; }
                    }, 10_000, "deterministic replay failure returned to ISOLATED and ACKed");
                }
            } finally {
                FileBackedMessageChannel.deleteTree(qDet);
            }
            var detRow = fixture.db().queryForMap("""
                    SELECT status, replay_attempts, last_replay_error, last_operator, last_operated_at, disposition
                      FROM campaign_confirmation_exception WHERE identity_key=?
                    """, "event:" + seeds.get(0).eventId());
            assertEquals("ISOLATED", detRow.get("status"));
            assertEquals(1, ((Number) detRow.get("replay_attempts")).intValue());
            assertEquals("INVALID_SNAPSHOT", detRow.get("last_replay_error"));
            assertEquals("ops-alice", detRow.get("last_operator"));
            assertNotNull(detRow.get("last_operated_at"));
            assertEquals("REPLAY_DETERMINISTIC_FAILURE", detRow.get("disposition"));

            // Now fix root cause and re-replay -> MUST succeed (replay_attempts=2, status=RESOLVED)!
            fixture.db().update("UPDATE purchase_request SET snapshot=? WHERE purchase_no=?", origSnap0, id(orders.get(0).purchaseNo()));
            fixture.db().update("UPDATE outbox_event SET state='SENT' WHERE event_id=?", seeds.get(0).eventId());
            assertTrue(exceptions.prepareManualReplay(CampaignConfirmation.GROUP, seeds.get(0).eventId(), "ops-bob", "ticket-det-2"));
            Path qDetFix = Files.createTempDirectory("patch06-det-fix-");
            try {
                var replaySeed0b = fixture.loadConfirmEvent(orders.get(0), 0, Map.of(CampaignConfirmation.DELIVERY_SOURCE_PROPERTY, "replay"));
                FileBackedMessageChannel.seed(qDetFix, List.of(replaySeed0b));
                try (var ch = new FileBackedMessageChannel(qDetFix, 5_000);
                     var runner = confirm.startRunner(ch, 1)) {
                    waitUntil(() -> {
                        try { return ch.snapshot().ackedCount() == 1; } catch (Exception e) { return false; }
                    }, 10_000, "second manual replay succeeded");
                }
            } finally {
                FileBackedMessageChannel.deleteTree(qDetFix);
            }
            var resolvedRow0 = fixture.db().queryForMap("""
                    SELECT status, replay_attempts, last_operator, disposition, handled_at
                      FROM campaign_confirmation_exception WHERE identity_key=?
                    """, "event:" + seeds.get(0).eventId());
            assertEquals("RESOLVED", resolvedRow0.get("status"));
            assertEquals(2, ((Number) resolvedRow0.get("replay_attempts")).intValue());
            assertEquals("ops-bob", resolvedRow0.get("last_operator"));
            assertEquals("REPLAY_SUCCEEDED", resolvedRow0.get("disposition"));
            assertNotNull(resolvedRow0.get("handled_at"));

            // 2. Temporary failure during manual replay -> bounded retries (MAX_TEMP_REPLAY_FAILURES=3) then returns to ISOLATED!
            fixture.db().update("UPDATE purchase_request SET snapshot=? WHERE purchase_no=?", origSnap1, id(orders.get(1).purchaseNo()));
            assertTrue(exceptions.prepareManualReplay(CampaignConfirmation.GROUP, seeds.get(1).eventId(), "ops-carol", "ticket-tmp-1"));
            // Fence runtime as REBUILDING so confirmation hits temporary FENCED_OR_BUSY on each redelivery.
            fixture.db().update("UPDATE campaign_runtime SET state='REBUILDING' WHERE campaign_id=?", fixture.campaignId());
            Path qTemp = Files.createTempDirectory("patch06-tmp-");
            try {
                var replaySeed1 = fixture.loadConfirmEvent(orders.get(1), 0, Map.of(CampaignConfirmation.DELIVERY_SOURCE_PROPERTY, "replay"));
                FileBackedMessageChannel.seed(qTemp, List.of(replaySeed1));
                // Short 150ms invisible window so redeliveries cycle through 3 bounded temporary failures rapidly.
                try (var ch = new FileBackedMessageChannel(qTemp, 150);
                     var runner = confirm.startRunner(ch, 1)) {
                    waitUntil(() -> {
                        try { return ch.snapshot().ackedCount() == 1; } catch (Exception e) { return false; }
                    }, 10_000, "temporary replay failure exhausted bounded retries and re-isolated");
                }
            } finally {
                fixture.db().update("UPDATE campaign_runtime SET state='OPEN' WHERE campaign_id=?", fixture.campaignId());
                FileBackedMessageChannel.deleteTree(qTemp);
            }
            var tmpRow = fixture.db().queryForMap("""
                    SELECT status, replay_attempts, replay_temp_failures, last_replay_error, disposition
                      FROM campaign_confirmation_exception WHERE identity_key=?
                    """, "event:" + seeds.get(1).eventId());
            assertEquals("ISOLATED", tmpRow.get("status"));
            assertEquals(1, ((Number) tmpRow.get("replay_attempts")).intValue());
            assertEquals(CampaignConfirmationExceptions.MAX_TEMP_REPLAY_FAILURES, ((Number) tmpRow.get("replay_temp_failures")).intValue());
            assertEquals("REPLAY_TEMP_RETRY_EXHAUSTED", tmpRow.get("disposition"));
            assertNotNull(tmpRow.get("last_replay_error"));

            // 3a. Business deadline expires while REPLAY_PENDING -> maintenance records EXPIRED disposition!
            assertTrue(exceptions.prepareManualReplay(CampaignConfirmation.GROUP, seeds.get(2).eventId(), "ops-dave", "ticket-exp-maint"));
            fixture.db().update("UPDATE campaign_intent SET accepted_at=UTC_TIMESTAMP(3)-INTERVAL 35 SECOND, confirm_by=UTC_TIMESTAMP(3)-INTERVAL 1 SECOND, next_check_at='2000-01-01' WHERE reservation_id=?",
                    id(orders.get(2).reservationId()));
            var maintenance = new CampaignQueueMaintenance(fixture.db(), fixture.tx(), fixture.json(),
                    fixture.runtime(), fixture.redis(), fixture.tasks(), fixture.budget(),
                    new SimpleObjectProvider<>(meters), new SimpleObjectProvider<>(exceptions), 64, 8);
            maintenance.scan();
            var expMaintRow = fixture.db().queryForMap("""
                    SELECT status, disposition, last_replay_error, handled_at
                      FROM campaign_confirmation_exception WHERE identity_key=?
                    """, "event:" + seeds.get(2).eventId());
            assertEquals("EXPIRED", expMaintRow.get("status"));
            assertEquals("CONFIRM_DEADLINE_EXPIRED", expMaintRow.get("disposition"));
            assertEquals("QUEUE_EXPIRED", expMaintRow.get("last_replay_error"));
            assertNotNull(expMaintRow.get("handled_at"));

            // 3b. Business deadline expires while REPLAY_PENDING -> consumer inline rejection ALSO records EXPIRED disposition!
            assertTrue(exceptions.prepareManualReplay(CampaignConfirmation.GROUP, seeds.get(3).eventId(), "ops-eve", "ticket-exp-inline"));
            fixture.db().update("UPDATE campaign_intent SET accepted_at=UTC_TIMESTAMP(3)-INTERVAL 35 SECOND, confirm_by=UTC_TIMESTAMP(3)-INTERVAL 1 SECOND WHERE reservation_id=?",
                    id(orders.get(3).reservationId()));
            Path qExpInline = Files.createTempDirectory("patch06-exp-inline-");
            try {
                var replaySeed3 = fixture.loadConfirmEvent(orders.get(3), 0, Map.of(CampaignConfirmation.DELIVERY_SOURCE_PROPERTY, "replay"));
                FileBackedMessageChannel.seed(qExpInline, List.of(replaySeed3));
                try (var ch = new FileBackedMessageChannel(qExpInline, 5_000);
                     var runner = confirm.startRunner(ch, 1)) {
                    waitUntil(() -> {
                        try { return ch.snapshot().ackedCount() == 1; } catch (Exception e) { return false; }
                    }, 10_000, "expired replay settled inline");
                }
            } finally {
                FileBackedMessageChannel.deleteTree(qExpInline);
            }
            var expInlineRow = fixture.db().queryForMap("""
                    SELECT status, disposition, last_replay_error, handled_at
                      FROM campaign_confirmation_exception WHERE identity_key=?
                    """, "event:" + seeds.get(3).eventId());
            assertEquals("EXPIRED", expInlineRow.get("status"));
            assertEquals("CONFIRM_DEADLINE_EXPIRED", expInlineRow.get("disposition"));
            assertEquals("QUEUE_EXPIRED", expInlineRow.get("last_replay_error"));
            assertNotNull(expInlineRow.get("handled_at"));
        } finally {
            meters.close();
        }
    }

    @Test
    void patch08_mergedConsumedAndQuarantineQueryUsesIndexesAndSkipsIsolatedInsideBatch() throws Exception {
        Path queueDir = Files.createTempDirectory("patch08-merged-");
        var meters = new SimpleMeterRegistry();
        try (var fixture = ThirtyOrderFixture.create(mysqlPort(), mysqlPassword(), redisPort(), 6, 6)) {
            var orders = fixture.orders();
            var seeds = fixture.loadConfirmEvents();
            var exceptions = new CampaignConfirmationExceptions(fixture.db(), fixture.tx(), fixture.json(), meters, "campaign-ops-quarantine");
            var confirm = createConfirmation(fixture, meters, exceptions, CampaignConfirmation.Config.defaults(1, 200), null);

            // Pre-isolate order[2] via recordAndIsolate.
            var bad = orders.get(2);
            var badSeed = seeds.get(2);
            var qr = exceptions.recordAndIsolate(CampaignConfirmation.GROUP, badSeed.eventId(), badSeed.eventId(),
                    CampaignConfirmationExceptions.safeUtf8(badSeed.payload()),
                    fixture.campaignId(), id(bad.purchaseNo()), id(bad.reservationId()), fixture.epoch(),
                    "INVALID_SNAPSHOT", "pre-isolated", true);
            assertTrue(qr.canAck());

            // 1. Verify EXPLAIN plan for merged UNION ALL query uses PRIMARY & uk_confirm_exc_identity (no ALL full table scan!).
            fixture.db().execute("ANALYZE TABLE consumed_event");
            fixture.db().execute("ANALYZE TABLE campaign_confirmation_exception");
            var plans = fixture.db().queryForList("""
                    EXPLAIN
                    SELECT 'CONSUMED' AS src, event_id AS ev, 'CONSUMED' AS st
                      FROM consumed_event
                     WHERE consumer_group=? AND event_id IN (?,?)
                    UNION ALL
                    SELECT 'EXCEPTION' AS src, verified_event_id AS ev, status AS st
                      FROM campaign_confirmation_exception
                     WHERE consumer_group=? AND identity_key IN (?,?)
                       AND status IN ('ISOLATED','REPLAY_PENDING')
                    """, CampaignConfirmation.GROUP, seeds.get(0).eventId(), badSeed.eventId(),
                    CampaignConfirmation.GROUP, "event:" + seeds.get(0).eventId(), "event:" + badSeed.eventId());
            var consumedPlan = plans.stream().filter(r -> "consumed_event".equals(r.get("table"))).findFirst().orElseThrow();
            var excPlan = plans.stream().filter(r -> "campaign_confirmation_exception".equals(r.get("table"))).findFirst().orElseThrow();
            assertEquals("PRIMARY", consumedPlan.get("key"), "consumed_event branch must use PRIMARY index: " + consumedPlan);
            assertEquals("uk_confirm_exc_identity", excPlan.get("key"), "exception branch must use uk_confirm_exc_identity: " + excPlan);
            assertNotEquals("ALL", consumedPlan.get("type"));
            assertNotEquals("ALL", excPlan.get("type"));

            // 2. Deliver all 6 events together: order[2] is skipped & ACKed as quarantine INSIDE the single batch tx,
            //    while all 5 healthy neighbors commit cleanly with ZERO rollbacks and ZERO splits!
            FileBackedMessageChannel.seed(queueDir, seeds);
            try (var ch = new FileBackedMessageChannel(queueDir, 5_000);
                 var runner = confirm.startRunner(ch, 1)) {
                waitUntil(() -> {
                    try { return ch.snapshot().ackedCount() == 6; } catch (Exception e) { return false; }
                }, 10_000, "all 6 settled in single merged batch tx");
            }
            assertEquals(1.0, meters.get("ai.campaign.confirm.tx.attempts").tag("path", "batch").tag("retry", "false").counter().count());
            assertNull(meters.find("ai.campaign.confirm.split").counter());
            assertNull(meters.find("ai.campaign.confirm.tx.rollback").counter());
            assertEquals(1.0, meters.get("ai.campaign.confirm.quarantine").tag("action", "inflight_skip").tag("outcome", "isolated").counter().count());
            assertEquals(5, fixture.captureLedgerSnapshot().confirmedIntents());
            assertEquals(1, fixture.captureLedgerSnapshot().queuedIntents());
        } finally {
            FileBackedMessageChannel.deleteTree(queueDir);
            meters.close();
        }
    }

    private static final class SimpleObjectProvider<T> implements org.springframework.beans.factory.ObjectProvider<T> {
        private final T instance;

        SimpleObjectProvider(T instance) { this.instance = instance; }

        @Override public T getObject(Object... args) { return instance; }
        @Override public T getIfAvailable() { return instance; }
        @Override public T getIfUnique() { return instance; }
        @Override public T getObject() { return instance; }
    }
}
