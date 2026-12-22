package com.lingcanvas.ai.outbox;

import com.lingcanvas.ai.mq.RocketTransport;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Collections;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@EnabledIfEnvironmentVariable(named="AI_CREATION_TEST_PORT", matches="[0-9]+")
class OutboxRelayTest {
    private final DriverManagerDataSource source = new DriverManagerDataSource(
            "jdbc:mysql://127.0.0.1:"+System.getenv("AI_CREATION_TEST_PORT")
                    +"/ai_campaign_db?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&allowPublicKeyRetrieval=true&useSSL=false",
            "task_test",System.getenv("AI_CREATION_TEST_PASSWORD"));
    private final JdbcTemplate db = new JdbcTemplate(source);
    private final TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(source));
    private final RocketTransport transport = mock(RocketTransport.class);
    private final OutboxRelay a = relay(1,keys -> java.util.Map.of());
    private final OutboxRelay b = relay(1,keys -> java.util.Map.of());

    private OutboxRelay relay(int senders, OutboxDeadlines deadlines) {
        return new OutboxRelay(db,tx,transport,deadlines,new SimpleMeterRegistry(),senders,1);
    }

    private static java.util.List<OutboxRelay.Event> claim(OutboxRelay relay) {
        return relay.claim(8,false,true).events();
    }

    @AfterEach
    void close() throws Exception {
        a.close();
        b.close();
        db.update("DELETE FROM outbox_event WHERE biz_id='42' AND topic IN ('relay-test','ai-order-create','ai-campaign-confirm','relay-priority')");
    }

    @Test
    void singleBatchWorkerDrainsCoreEvenWithNoPurchases() throws Exception {
        var first=insert("relay-priority");
        var second=insert("relay-priority");
        var done=new CountDownLatch(2);
        doAnswer(call -> { done.countDown(); return null; })
                .when(transport).publish(eq("relay-priority"),any(),any(),any());
        try (var relay=new OutboxRelay(db,tx,transport,keys -> java.util.Map.of(),new SimpleMeterRegistry(),1,1,8)) {
            relay.wake();
            assertTrue(done.await(5,TimeUnit.SECONDS));
        }
        assertEquals("SENT/1/1",state(first));
        assertEquals("SENT/1/1",state(second));
    }

    @Test
    void batchDispatchDoesNotWaitForFirstAckAndFencesLateSuccess() throws Exception {
        String slow=insert("ai-order-create"), fast=insert("ai-order-create"), failed=insert("ai-order-create");
        var waiting=new CompletableFuture<Void>();
        var sent=new CountDownLatch(3);
        doAnswer(call -> {
            String body=new String(call.getArgument(2,byte[].class),java.nio.charset.StandardCharsets.UTF_8);
            sent.countDown();
            if (body.contains(slow)) return waiting;
            if (body.contains(failed)) return CompletableFuture.failedFuture(new java.io.IOException());
            return CompletableFuture.completedFuture(null);
        }).when(transport).publishAsync(anyString(),anyString(),any(),any(),any());
        try (var relay=new OutboxRelay(db,tx,transport,keys -> java.util.Map.of(),new SimpleMeterRegistry(),1,1,8)) {
            relay.wake();
            try {
                assertTrue(sent.await(5,TimeUnit.SECONDS));
                long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(2);
                while ((!state(fast).startsWith("SENT") || !state(failed).startsWith("PENDING")) && System.nanoTime()<until) {
                    Thread.sleep(10);
                }
                assertEquals("SENT/1/1",state(fast));
                assertEquals("PENDING/1/1",state(failed));
                assertEquals("SENDING/1/1",state(slow));
                expire(slow);
                assertEquals(slow,b.claim(1,false,true).events().get(0).id());
            } finally {
                waiting.complete(null);
            }
        }
        assertEquals("SENDING/2/1",state(slow));
    }

    @Test
    void expiredDeadlineBetweenBatchClaimAndStartDoesNotSend() throws Exception {
        var id=insert("ai-campaign-confirm");
        try (var relay=relay(1,keys -> java.util.Map.of(keys.get(0),
                new OutboxDeadlines.Resolution(LocalDateTime.now().plusDays(1),false)))) {
            var batch=relay.claim(8,false,false,true);
            var expired=batch.events().get(0).withDeadline(LocalDateTime.of(2000,1,1,0,0));
            relay.sendBatch(new OutboxRelay.ClaimBatch(java.util.List.of(expired),true,batch.sampledAt(),batch.now()));
            assertEquals("FAILED/1/0",state(id));
            verifyNoInteractions(transport);
        }
    }

    private String insert() {
        return insert("relay-test");
    }

    private String insert(String topic) {
        String id=UUID.randomUUID().toString();
        db.update("""
                INSERT INTO outbox_event(event_id,topic,biz_id,payload)
                VALUES (?,?,'42',JSON_OBJECT('eventId',?,'bizId','42','traceId',?,
                    'schemaVersion',1,'payload',JSON_OBJECT('purchaseNo','42')))
                """,id,topic,id,id);
        return id;
    }

    private void expire(String id) {
        db.update("UPDATE outbox_event SET lease_until=UTC_TIMESTAMP(3)-INTERVAL 1 SECOND WHERE event_id=?",id);
    }

    private String state(String id) {
        return db.queryForObject("SELECT CONCAT(state,'/',lease_version,'/',attempts) FROM outbox_event WHERE event_id=?",String.class,id);
    }

    @Test
    void simultaneousClaimsShareBothQueues() throws Exception {
        for (int i=0;i<24;i++) {
            var id=insert();
            if (i<12) db.update("""
                    UPDATE outbox_event SET state='SENDING',lease_until=UTC_TIMESTAMP(3)-INTERVAL 1 MINUTE,
                           owner='gone',lease_version=1 WHERE event_id=?
                    """,id);
        }
        var first=CompletableFuture.supplyAsync(() -> claim(a));
        var second=claim(b);
        var batch=first.get(5,TimeUnit.SECONDS);
        assertEquals(8,batch.size());
        assertEquals(8,second.size());
        assertTrue(Collections.disjoint(batch.stream().map(OutboxRelay.Event::id).toList(),
                second.stream().map(OutboxRelay.Event::id).toList()));
        assertEquals(4,batch.stream().filter(e->e.version()==2).count());
        assertEquals(4,second.stream().filter(e->e.version()==2).count());
        assertEquals(2,db.queryForObject("SELECT COUNT(DISTINCT owner) FROM outbox_event WHERE lease_until>UTC_TIMESTAMP(3)",Integer.class));
    }

    @ParameterizedTest
    @ValueSource(booleans={true,false})
    void lateSuccessOrFailureCannotOverwriteNewOwner(boolean fail) throws Exception {
        String id=insert();
        var old=claim(a).get(0);
        assertTrue(claim(b).isEmpty());
        doAnswer(call -> {
            expire(id);
            var replacement=claim(b).get(0);
            assertEquals(old.json(),replacement.json());
            assertEquals("SENDING/2/1",state(id));
            b.send(replacement);
            if (fail) throw new IllegalStateException("lost response");
            return null;
        }).doNothing().when(transport).publish(any(),any(),any(),any());
        a.send(old);
        assertEquals("SENT/2/2",state(id));
        verify(transport,times(2)).publish(any(),any(),any(),any());
    }

    @Test
    void expiredBatchEntryCannotBeSentOrCountedAndExpiredAckCannotCommit() throws Exception {
        var id=insert();
        var old=claim(a).get(0);
        expire(id);
        a.send(old);
        verifyNoInteractions(transport);
        assertEquals("SENDING/1/0",state(id));
        doAnswer(call -> { expire(id); return null; }).when(transport).publish(any(),any(),any(),any());
        b.send(claim(b).get(0));
        assertEquals("SENDING/2/1",state(id));
    }

    @Test
    void crashAfterPublishIsRecoveredWithSameId() throws Exception {
        String id=insert();
        var event=claim(a).get(0);
        // An Error simulates losing the process before it can record an acknowledgement.
        doThrow(new AssertionError("crash")).doNothing().when(transport).publish(any(),any(),any(),any());
        assertThrows(AssertionError.class,()->a.send(event));
        assertTrue(claim(b).isEmpty());
        expire(id);
        var retry=claim(b).get(0);
        assertEquals(event.id(),retry.id());
        assertEquals(event.json(),retry.json());
        b.send(retry);
        assertEquals("SENT/2/2",state(id));
    }

    @Test
    void expiredAttemptsStopAtTenButExplicitReplayIsAllowed() throws Exception {
        var id=insert();
        doAnswer(call -> {
            expire(id);
            throw new IllegalStateException("timeout");
        }).when(transport).publish(any(),any(),any(),any());
        for (int i=0;i<10;i++) {
            var relay=i%2==0?a:b;
            relay.send(claim(relay).get(0));
        }
        assertTrue(claim(a).isEmpty());
        assertTrue(claim(b).isEmpty());
        assertEquals("FAILED/10/10",state(id));
        assertEquals(1,db.queryForObject("""
                SELECT COUNT(*) FROM outbox_event WHERE event_id=? AND owner IS NULL AND lease_until IS NULL
                   AND last_error='LEASE_EXPIRED_OUTCOME_UNKNOWN' AND next_send_at>UTC_TIMESTAMP(3)
                """,Integer.class,id));
        verify(transport,times(10)).publish(any(),any(),any(),any());
        db.update("UPDATE outbox_event SET state='PENDING',next_send_at=UTC_TIMESTAMP(3) WHERE event_id=?",id);
        doNothing().when(transport).publish(any(),any(),any(),any());
        b.send(claim(b).get(0));
        assertEquals("SENT/11/11",state(id));
    }

    @ParameterizedTest
    @ValueSource(strings={"before","success","failure"})
    void lockWaitCrossingDeadlineCannotExtendLeaseOrRecordOutcome(String phase) throws Exception {
        var id=insert();
        var event=claim(a).get(0);
        boolean before="before".equals(phase);
        var reached=new CountDownLatch(1);
        var resume=new CountDownLatch(1);
        doAnswer(call -> {
            reached.countDown();
            assertTrue(resume.await(10,TimeUnit.SECONDS));
            if ("failure".equals(phase)) throw new IllegalStateException("late failure");
            return null;
        }).when(transport).publish(any(),any(),any(),any());
        var send=CompletableFuture.runAsync(()-> {
            if (before) {
                reached.countDown();
                try { assertTrue(resume.await(10,TimeUnit.SECONDS)); }
                catch (InterruptedException ex) { throw new AssertionError(ex); }
            }
            a.send(event);
        });
        assertTrue(reached.await(5,TimeUnit.SECONDS));
        tx.executeWithoutResult(status -> {
            db.update("UPDATE outbox_event SET lease_until=UTC_TIMESTAMP(3)+INTERVAL 2 SECOND WHERE event_id=?",id);
            resume.countDown();
            assertFalse(send.isDone());
            db.queryForObject("SELECT SLEEP(2.2)",Integer.class);
            assertTrue(db.queryForObject("SELECT lease_until<=UTC_TIMESTAMP(3) FROM outbox_event WHERE event_id=?",Boolean.class,id));
            assertFalse(send.isDone());
        });
        send.get(5,TimeUnit.SECONDS);
        assertEquals(before?"SENDING/1/0":"SENDING/1/1",state(id));
        verify(transport,times(before?0:1)).publish(any(),any(),any(),any());
        assertEquals(2,claim(b).get(0).version());
    }

    @Test
    void shutdownLeavesWaitingEventsUnclaimedWhilePublishIsStillRunning() throws Exception {
        for (int i=0;i<8;i++) insert();
        var entered=new CountDownLatch(1);
        var release=new CountDownLatch(1);
        doAnswer(call -> {
            entered.countDown();
            assertTrue(release.await(15,TimeUnit.SECONDS));
            return null;
        }).when(transport).publish(any(),any(),any(),any());
        a.wake();
        assertTrue(entered.await(5,TimeUnit.SECONDS));
        var closing=CompletableFuture.runAsync(()->{
            try { a.close(); } catch (InterruptedException e) { throw new AssertionError(e); }
        });
        try {
            long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(6);
            while (db.queryForObject("SELECT COUNT(*) FROM outbox_event WHERE state='PENDING'",Integer.class)!=7) {
                assertTrue(System.nanoTime()<until,"Waiting events should remain PENDING");
                Thread.sleep(50);
            }
            var reclaimed=claim(b);
            assertEquals(7,reclaimed.size());
            assertTrue(reclaimed.stream().allMatch(e->e.attempt()==1 && e.version()==1));
            assertFalse(closing.isDone());
        } finally {
            release.countDown();
            closing.get(5,TimeUnit.SECONDS);
        }
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM outbox_event WHERE state='SENT'",Integer.class));
        assertEquals(7,db.queryForObject("SELECT COUNT(*) FROM outbox_event WHERE state='SENDING' AND attempts=0",Integer.class));
    }

    @Test
    void failedPublishBacksOffAndStopsAtTen() throws Exception {
        var id=insert();
        doThrow(new IllegalStateException("test failure")).when(transport).publish(any(),any(),any(),any());
        a.send(claim(a).get(0));
        assertEquals("PENDING/1/1",state(id));
        assertTrue(claim(b).isEmpty());
        db.update("UPDATE outbox_event SET attempts=9,next_send_at=UTC_TIMESTAMP(3) WHERE event_id=?",id);
        b.send(claim(b).get(0));
        assertEquals("FAILED/2/10",state(id));
        assertTrue(claim(a).isEmpty());
    }

    @Test
    void busyCreateSlotsLeaveAWorkerForOtherTopics() throws Exception {
        for (int i=0;i<5;i++) insert("ai-order-create");
        var sending = new CountDownLatch(3);
        var resume = new CountDownLatch(1);
        var priority = new CountDownLatch(1);
        doAnswer(call -> {
            sending.countDown();
            assertTrue(resume.await(10,TimeUnit.SECONDS));
            return null;
        }).when(transport).publishWithin(eq("ai-order-create"),any(),any(),any(),any());
        doAnswer(call -> { priority.countDown(); return null; })
                .when(transport).publish(eq("relay-priority"),any(),any(),any());
        try (var relay = relay(4,keys -> java.util.Map.of())) {
            try {
                relay.wake();
                assertTrue(sending.await(5,TimeUnit.SECONDS));
                assertEquals(2, db.queryForObject("SELECT COUNT(*) FROM outbox_event WHERE state='PENDING'",Integer.class));
                insert("relay-priority");
                relay.wake();
                assertTrue(priority.await(5,TimeUnit.SECONDS));
            } finally {
                resume.countDown();
            }
        }
    }

    @Test
    void claimUsesTopicLeaseAndAuthoritativeDeadlineAcrossRecovery() throws Exception {
        var old = insert("ai-order-create");
        var confirmation = insert("ai-campaign-confirm");
        var now = db.queryForObject("SELECT UTC_TIMESTAMP(3)",LocalDateTime.class);
        OutboxDeadlines deadlines = keys -> java.util.Map.of(
                new OutboxDeadlines.Key("ai-order-create","42"),new OutboxDeadlines.Resolution(now.minusSeconds(1),false),
                new OutboxDeadlines.Key("ai-campaign-confirm","42"),new OutboxDeadlines.Resolution(now.plusSeconds(30),false));
        try (var first = relay(1,deadlines); var second = relay(1,deadlines)) {
            var event = claim(first).get(0);
            assertEquals(confirmation,event.id());
            assertEquals("FAILED/0/0",state(old));
            assertEquals("DEADLINE_EXPIRED",db.queryForObject("SELECT last_error FROM outbox_event WHERE event_id=?",String.class,old));
            long lease = db.queryForObject("SELECT TIMESTAMPDIFF(SECOND,UTC_TIMESTAMP(3),lease_until) FROM outbox_event WHERE event_id=?",
                    Long.class,confirmation);
            assertTrue(lease >= 6 && lease <= 8);
            expire(confirmation);
            var replacement = claim(second).get(0);
            assertEquals(event.id(),replacement.id());
            first.send(event);
            verifyNoInteractions(transport);
            second.send(replacement);
            verify(transport).publishWithin(eq("ai-campaign-confirm"),any(),any(),any(),eq(Duration.ofSeconds(3)));
            assertEquals("SENT/2/1",state(confirmation));
        }
    }

    @Test
    void classifiedIndexesSkipOneHundredThousandPurchaseRowsForBothClaims() {
        db.update("""
                INSERT INTO outbox_event(event_id,topic,biz_id,payload)
                WITH RECURSIVE digits(n) AS (SELECT 0 UNION ALL SELECT n+1 FROM digits WHERE n<9)
                SELECT UUID(),'ai-order-create','42',JSON_OBJECT()
                  FROM digits a CROSS JOIN digits b CROSS JOIN digits c CROSS JOIN digits d CROSS JOIN digits e
                """);
        String priority = insert("relay-priority");
        var plan = db.queryForObject("""
                EXPLAIN ANALYZE SELECT event_id,payload FROM outbox_event FORCE INDEX(ix_class_ready)
                 WHERE dispatch_class='CORE' AND state='PENDING' AND next_send_at<=UTC_TIMESTAMP(3)
                 ORDER BY next_send_at,event_id LIMIT 1
                """,String.class);
        assertTrue(plan.contains("ix_class_ready"),plan);
        assertTrue(plan.contains("rows=1 loops=1"),plan);
        assertEquals(priority,a.claim(1,true,false).events().get(0).id());
        expire(priority);
        assertEquals(priority,b.claim(1,true,true).events().get(0).id());
    }

    @Test
    void invalidKeyAndEnvelopeDoNotBlockTheNextPurchaseOrReachTheDeadlineLookup() throws Exception {
        String malformedKey = insert("ai-order-create");
        db.update("UPDATE outbox_event SET biz_id='9223372036854775808',next_send_at=UTC_TIMESTAMP(3)-INTERVAL 3 SECOND WHERE event_id=?",
                malformedKey);
        String malformedEnvelope = insert("ai-order-create");
        db.update("UPDATE outbox_event SET payload=JSON_OBJECT(),next_send_at=UTC_TIMESTAMP(3)-INTERVAL 2 SECOND WHERE event_id=?",
                malformedEnvelope);
        String valid = insert("ai-order-create");
        db.update("UPDATE outbox_event SET next_send_at=UTC_TIMESTAMP(3)-INTERVAL 1 SECOND WHERE event_id=?",valid);
        var cutoff = db.queryForObject("SELECT UTC_TIMESTAMP(3)+INTERVAL 1 MINUTE",LocalDateTime.class);
        try (var relay = relay(1,keys -> {
            assertEquals(java.util.List.of(new OutboxDeadlines.Key("ai-order-create","42")),keys);
            return java.util.Map.of(keys.get(0),new OutboxDeadlines.Resolution(cutoff,false));
        })) {
            var row = claim(relay).get(0);
            assertEquals(valid,row.id());
            relay.send(row);
        } finally {
            try {
                assertEquals("INVALID_BUSINESS_ID",db.queryForObject(
                        "SELECT last_error FROM outbox_event WHERE event_id=?",String.class,malformedKey));
            } finally {
                db.update("DELETE FROM outbox_event WHERE event_id=?",malformedKey);
            }
        }
        assertEquals("INVALID_PAYLOAD",db.queryForObject(
                "SELECT last_error FROM outbox_event WHERE event_id=?",String.class,malformedEnvelope));
        assertEquals("SENT/1/1",state(valid));
    }

    @Test
    void databaseClockCanBeFifteenSecondsBehindTheApplication() throws Exception {
        String purchase = insert("ai-order-create");
        long shiftedEpoch = Instant.now().minusSeconds(15).getEpochSecond();
        var shiftedSource = new DriverManagerDataSource(source.getUrl()+"&sessionVariables=timestamp="+shiftedEpoch,
                source.getUsername(),source.getPassword());
        var shiftedDb = new JdbcTemplate(shiftedSource);
        var shiftedTx = new TransactionTemplate(new DataSourceTransactionManager(shiftedSource));
        var cutoff = shiftedDb.queryForObject("SELECT UTC_TIMESTAMP(3)+INTERVAL 10 SECOND",LocalDateTime.class);
        assertTrue(cutoff.toInstant(java.time.ZoneOffset.UTC).isBefore(Instant.now()));
        shiftedDb.update("UPDATE outbox_event SET next_send_at=UTC_TIMESTAMP(3) WHERE event_id=?",purchase);
        try (var relay = new OutboxRelay(shiftedDb,shiftedTx,transport,keys -> java.util.Map.of(
                keys.get(0),new OutboxDeadlines.Resolution(cutoff,false)),new SimpleMeterRegistry(),1,1)) {
            var event = claim(relay).get(0);
            assertEquals(purchase,event.id());
            relay.send(event);
        }
        verify(transport).publishWithin(eq("ai-order-create"),any(),any(),any(),eq(Duration.ofSeconds(5)));
        assertEquals("SENT/1/1",state(purchase));
    }
}
