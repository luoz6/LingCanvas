package com.lingcanvas.ai.outbox;

import com.lingcanvas.ai.mq.RocketTransport;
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
    private final OutboxRelay a = new OutboxRelay(db,tx,transport);
    private final OutboxRelay b = new OutboxRelay(db,tx,transport);

    @AfterEach
    void close() throws Exception {
        a.close();
        b.close();
        db.update("DELETE FROM outbox_event WHERE topic='relay-test'");
    }

    private String insert() {
        String id=UUID.randomUUID().toString();
        db.update("INSERT INTO outbox_event(event_id,topic,biz_id,payload) VALUES (?,'relay-test','42',JSON_OBJECT('eventId',?))",id,id);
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
        var first=CompletableFuture.supplyAsync(a::claim);
        var second=b.claim();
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
        var old=a.claim().get(0);
        assertTrue(b.claim().isEmpty());
        doAnswer(call -> {
            expire(id);
            var replacement=b.claim().get(0);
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
        var old=a.claim().get(0);
        expire(id);
        a.send(old);
        verifyNoInteractions(transport);
        assertEquals("SENDING/1/0",state(id));
        doAnswer(call -> { expire(id); return null; }).when(transport).publish(any(),any(),any(),any());
        b.send(b.claim().get(0));
        assertEquals("SENDING/2/1",state(id));
    }

    @Test
    void crashAfterPublishIsRecoveredWithSameId() throws Exception {
        String id=insert();
        var event=a.claim().get(0);
        // An Error simulates losing the process before it can record an acknowledgement.
        doThrow(new AssertionError("crash")).doNothing().when(transport).publish(any(),any(),any(),any());
        assertThrows(AssertionError.class,()->a.send(event));
        assertTrue(b.claim().isEmpty());
        expire(id);
        var retry=b.claim().get(0);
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
            relay.send(relay.claim().get(0));
        }
        assertTrue(a.claim().isEmpty());
        assertTrue(b.claim().isEmpty());
        assertEquals("FAILED/10/10",state(id));
        assertEquals(1,db.queryForObject("""
                SELECT COUNT(*) FROM outbox_event WHERE event_id=? AND owner IS NULL AND lease_until IS NULL
                   AND last_error='LEASE_EXPIRED_OUTCOME_UNKNOWN' AND next_send_at>UTC_TIMESTAMP(3)
                """,Integer.class,id));
        verify(transport,times(10)).publish(any(),any(),any(),any());
        db.update("UPDATE outbox_event SET state='PENDING',next_send_at=UTC_TIMESTAMP(3) WHERE event_id=?",id);
        doNothing().when(transport).publish(any(),any(),any(),any());
        b.send(b.claim().get(0));
        assertEquals("SENT/11/11",state(id));
    }

    @ParameterizedTest
    @ValueSource(strings={"before","success","failure"})
    void lockWaitCrossingDeadlineCannotExtendLeaseOrRecordOutcome(String phase) throws Exception {
        var id=insert();
        var event=a.claim().get(0);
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
        assertEquals(2,b.claim().get(0).version());
    }

    @Test
    void shutdownReleasesOnlyUnstartedEventsWhilePublishIsStillRunning() throws Exception {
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
                assertTrue(System.nanoTime()<until,"Unstarted leases were not released");
                Thread.sleep(50);
            }
            var reclaimed=b.claim();
            assertEquals(7,reclaimed.size());
            assertTrue(reclaimed.stream().allMatch(e->e.attempt()==1 && e.version()==2));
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
        a.send(a.claim().get(0));
        assertEquals("PENDING/1/1",state(id));
        assertTrue(b.claim().isEmpty());
        db.update("UPDATE outbox_event SET attempts=9,next_send_at=UTC_TIMESTAMP(3) WHERE event_id=?",id);
        b.send(b.claim().get(0));
        assertEquals("FAILED/2/10",state(id));
        assertTrue(a.claim().isEmpty());
    }
}
