package com.lingcanvas.ai.outbox;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/**
 * Stage B02 real-MySQL & project-JDBC-driver verification of LocalEvents.claimBatch() and strict update-count checks.
 * Covers all-new, all-duplicate, mixed, concurrent reverse-order overlapping batches, and anomalous JDBC update counts
 * (length mismatch, Statement.SUCCESS_NO_INFO=-2, EXECUTE_FAILED=-3, and unproven zero rows).
 */
@EnabledIfEnvironmentVariable(named = "AI_CREATION_TEST_PORT", matches = "[0-9]+")
class LocalEventsBatchClaimTest {
    private final String group = "b02-test-" + UUID.randomUUID().toString().substring(0, 8);
    private HikariDataSource source;
    private JdbcTemplate db;
    private TransactionTemplate tx;
    private LocalEvents events;

    @BeforeEach
    void setUp() {
        var cfg = new HikariConfig();
        cfg.setJdbcUrl("jdbc:mysql://127.0.0.1:" + System.getenv("AI_CREATION_TEST_PORT")
                + "/ai_campaign_db?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&allowPublicKeyRetrieval=true&useSSL=false");
        cfg.setUsername("task_test");
        cfg.setPassword(System.getenv("AI_CREATION_TEST_PASSWORD"));
        cfg.setMaximumPoolSize(8);
        source = new HikariDataSource(cfg);
        db = new JdbcTemplate(source);
        tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        events = new LocalEvents(db, new ObjectMapper().findAndRegisterModules(), mock(OutboxRelay.class), tx);
    }

    @AfterEach
    void tearDown() {
        try {
            if (db != null) {
                db.update("DELETE FROM consumed_event WHERE consumer_group=?", group);
            }
        } finally {
            if (source != null) source.close();
        }
    }

    @Test
    void allNewAllDuplicateAndMixedBatchesReportExactEventMappingsOnRealMySqlDriver() {
        var first16 = new ArrayList<String>();
        for (int i = 0; i < 16; i++) first16.add(UUID.randomUUID().toString());

        // 1. All new.
        var allNew = tx.execute(s -> events.claimBatch(group, first16));
        assertNotNull(allNew);
        assertEquals(new HashSet<>(first16), allNew.claimed());
        assertTrue(allNew.alreadyConsumed().isEmpty());

        // 2. All duplicate.
        var allDup = tx.execute(s -> events.claimBatch(group, first16));
        assertNotNull(allDup);
        assertTrue(allDup.claimed().isEmpty());
        assertEquals(new HashSet<>(first16), allDup.alreadyConsumed());

        // 3. Mixed: 8 already consumed + 8 brand new, passed in shuffled order.
        var fresh8 = new ArrayList<String>();
        for (int i = 0; i < 8; i++) fresh8.add(UUID.randomUUID().toString());
        var mixedInput = new ArrayList<String>();
        mixedInput.addAll(first16.subList(0, 8));
        mixedInput.addAll(fresh8);
        Collections.reverse(mixedInput);

        var mixed = tx.execute(s -> events.claimBatch(group, mixedInput));
        assertNotNull(mixed);
        assertEquals(new HashSet<>(fresh8), mixed.claimed());
        assertEquals(new HashSet<>(first16.subList(0, 8)), mixed.alreadyConsumed());
    }

    @Test
    void concurrentReverseOrderOverlappingBatchesClaimEachEventExactlyOnceWithoutDeadlock() throws Exception {
        var forward = new ArrayList<String>();
        for (int i = 0; i < 20; i++) forward.add(UUID.randomUUID().toString());
        var reverse = new ArrayList<>(forward);
        Collections.reverse(reverse);

        var barrier = new CyclicBarrier(2);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var f1 = pool.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                return tx.execute(s -> events.claimBatch(group, forward));
            });
            var f2 = pool.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                return tx.execute(s -> events.claimBatch(group, reverse));
            });
            var r1 = f1.get(15, TimeUnit.SECONDS);
            var r2 = f2.get(15, TimeUnit.SECONDS);
            assertNotNull(r1);
            assertNotNull(r2);

            // Disjoint claimed sets whose union is the entire 20-event set.
            var intersection = new HashSet<>(r1.claimed());
            intersection.retainAll(r2.claimed());
            assertTrue(intersection.isEmpty(), "No event may be claimed by both overlapping transactions");

            var union = new HashSet<>(r1.claimed());
            union.addAll(r2.claimed());
            assertEquals(new HashSet<>(forward), union, "Every event must be claimed exactly once");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void rejectsLengthMismatchUnknownDriverCountsAndUnprovenZeroRows() {
        String id1 = UUID.randomUUID().toString();
        String id2 = UUID.randomUUID().toString();
        var sorted = List.of(id1, id2).stream().sorted().toList();

        // 1. Array length mismatch.
        assertThrows(LocalEvents.BatchUpdateCountException.class,
                () -> LocalEvents.interpretClaimBatch(db, group, sorted, new int[]{1}));

        // 2. Statement.SUCCESS_NO_INFO (-2).
        assertThrows(LocalEvents.BatchUpdateCountException.class,
                () -> LocalEvents.interpretClaimBatch(db, group, sorted, new int[]{1, Statement.SUCCESS_NO_INFO}));

        // 3. Statement.EXECUTE_FAILED (-3).
        assertThrows(LocalEvents.BatchUpdateCountException.class,
                () -> LocalEvents.interpretClaimBatch(db, group, sorted, new int[]{Statement.EXECUTE_FAILED, 1}));

        // 4. Zero count that is NOT proven present in consumed_event.
        assertThrows(LocalEvents.BatchUpdateCountException.class,
                () -> LocalEvents.interpretClaimBatch(db, group, sorted, new int[]{1, 0}));

        // 5. Once proven present in consumed_event, zero count is accepted as alreadyConsumed.
        db.update("INSERT INTO consumed_event(consumer_group,event_id) VALUES (?,?)", group, sorted.get(1));
        var proven = LocalEvents.interpretClaimBatch(db, group, sorted, new int[]{1, 0});
        assertEquals(java.util.Set.of(sorted.get(0)), proven.claimed());
        assertEquals(java.util.Set.of(sorted.get(1)), proven.alreadyConsumed());
    }
}
