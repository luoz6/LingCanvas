package com.lingcanvas.ai.campaign;

import com.lingcanvas.ai.outbox.LocalEvents;
import com.lingcanvas.ai.trade.TradeMessages;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DeadlockLoserDataAccessException;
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
            assertTrue(meters.get("ai.campaign.confirm.rollback.impact").tag("path", "batch").tag("cause", "isolatable_data").counter().count() >= 30.0);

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

    @Test
    void f01_singleRowSqlIntegrityErrorAt17IsolatesOnly17AndConfirmsOther29() throws Exception {
        Path queueDir = Files.createTempDirectory("f01-sql17-");
        var meters = new SimpleMeterRegistry();
        try (var fixture = ThirtyOrderFixture.create(mysqlPort(), mysqlPassword(), redisPort())) {
            var bad = fixture.orders().get(16); // #17
            // Pre-insert a conflicting stock_flow row for #17 so MySQL raises real DuplicateKeyException (1062) on uk_stock_operation!
            fixture.db().update("""
                    INSERT INTO campaign_stock_flow(flow_id,campaign_id,reservation_id,operation,delta)
                    VALUES (?,?,?,'RESERVE',-1)
                    """, id(newId()), fixture.campaignId(), id(bad.reservationId()));

            var seeds = fixture.loadConfirmEvents();
            String badEventId = seeds.get(16).eventId();
            FileBackedMessageChannel.seed(queueDir, seeds);
            var exceptions = new CampaignConfirmationExceptions(fixture.db(), fixture.tx(), fixture.json(), meters, "campaign-ops-quarantine");
            var confirmation = createConfirmation(fixture, meters, exceptions, CampaignConfirmation.Config.defaults(1, 200), null);

            try (var channel = new FileBackedMessageChannel(queueDir, 5_000);
                 var runner = confirmation.startRunner(channel, 1)) {
                waitUntil(() -> {
                    try { return channel.snapshot().ackedCount() == 30; } catch (Exception e) { return false; }
                }, 15_000, "all 30 settled after SQL 1062 isolation");
            }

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

    private static final class SimpleObjectProvider<T> implements org.springframework.beans.factory.ObjectProvider<T> {
        private final T instance;

        SimpleObjectProvider(T instance) { this.instance = instance; }

        @Override public T getObject(Object... args) { return instance; }
        @Override public T getIfAvailable() { return instance; }
        @Override public T getIfUnique() { return instance; }
        @Override public T getObject() { return instance; }
    }
}
