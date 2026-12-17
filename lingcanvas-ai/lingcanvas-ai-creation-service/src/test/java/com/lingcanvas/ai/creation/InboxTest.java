package com.lingcanvas.ai.creation;

import com.lingcanvas.ai.creation.api.ApiException;
import com.lingcanvas.ai.outbox.LocalEvents;
import com.lingcanvas.ai.trade.Trade;
import com.lingcanvas.ai.trade.TradeMessages;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import static com.lingcanvas.ai.trade.Trade.id;
import static com.lingcanvas.ai.trade.Trade.newId;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@EnabledIfEnvironmentVariable(named="AI_CREATION_TEST_PORT",matches="[0-9]+")
class InboxTest {
    private final DriverManagerDataSource source = new DriverManagerDataSource(
            "jdbc:mysql://127.0.0.1:"+System.getenv("AI_CREATION_TEST_PORT")
                    +"/ai_creation_db?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&allowPublicKeyRetrieval=true&useSSL=false",
            "task_test",System.getenv("AI_CREATION_TEST_PASSWORD"));
    private final JdbcTemplate db = new JdbcTemplate(source);
    private final TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(source));
    private final InboxController inbox = new InboxController(db,new CreationHistory(db,"fixture-key"),tx,mock(InboxStreams.class));
    private final TaskCredits credits = new TaskCredits(db);
    private final long owner = id(newId());
    private final long other = id(newId());

    @AfterEach
    void clean() {
        db.update("DELETE FROM creation_batch_item WHERE batch_id IN (SELECT batch_id FROM creation_batch WHERE user_id=?)",owner);
        db.update("DELETE FROM creation_batch WHERE user_id=?",owner);
        db.update("DELETE FROM user_message WHERE user_id IN (?,?)",owner,other);
        db.update("DELETE FROM credit_ledger WHERE user_id=?",owner);
        db.update("DELETE FROM credit_account WHERE user_id=?",owner);
        db.update("DELETE FROM creation_task WHERE user_id=?",owner);
    }

    @Test
    void onlyTheOwnerCanReadAndTheSameTimestampSurvivesRetriesAndFilterChanges() {
        for (int i=1; i<=3; i++) {
            InboxNotice.insert(db,owner,InboxNotice.Kind.TASK_RESULT,Integer.toString(i),i);
        }
        InboxNotice.insert(db,other,InboxNotice.Kind.ASSET_REVIEW,"79:3",79);
        var first = inbox.list(owner,null,1,false).getBody();
        var rest = inbox.list(owner,first.nextCursor(),2,false).getBody();
        assertEquals(3,first.unreadCount());
        assertEquals(2,rest.items().size());
        assertNotEquals(first.items().get(0),rest.items().get(0));
        assertThrows(ApiException.class,() -> inbox.list(other,first.nextCursor(),1,false));
        assertThrows(ApiException.class,() -> inbox.list(owner,first.nextCursor(),1,true));
        String messageId = first.items().get(0).messageId();
        assertEquals(404,assertThrows(ApiException.class,() -> inbox.read(other,messageId)).status().value());
        var read = inbox.read(owner,messageId).getBody();
        assertEquals(read,inbox.read(owner,messageId).getBody());
        var unread = inbox.list(owner,null,20,true).getBody();
        assertEquals(2,unread.unreadCount());
        assertTrue(unread.items().stream().allMatch(message -> message.readAt() == null));
        assertEquals("ASSET",inbox.list(other,null,20,false).getBody().items().get(0).target().type());
    }

    @Test
    void completesOneBatchNoticeAcrossConcurrentSettlementsAndScannerRestarts() throws Exception {
        long batch = id(newId());
        db.update("INSERT INTO credit_account(user_id,available,frozen,granted) VALUES (?,0,30,30)",owner);
        db.update("""
                INSERT INTO creation_batch(batch_id,user_id,request_id,payload_hash,template_id,template_version,
                                           model_id,pricing_version,fields_json,item_count,total_credits)
                VALUES (?,?,'inbox-test',REPEAT('0',32),1001,1,301,1,JSON_OBJECT(),3,30)
                """,batch,owner);
        var tasks = new ArrayList<Long>();
        for (int i=0; i<3; i++) {
            long task = task("batch-inbox-"+i);
            tasks.add(task);
            db.update("INSERT INTO creation_batch_item(batch_id,item_index,task_id,style_key) VALUES (?,?,?,'warm')",batch,i,task);
        }
        // A scanner started while just one task was settled must defer the notification.
        tx.executeWithoutResult(status -> InboxNotice.onTaskSettled(db,owner,tasks.get(0)));
        new BatchNotices(db,tx).scan();
        assertEquals(0,InboxController.unread(db,owner));
        assertTrue(db.queryForObject("SELECT next_check_at>UTC_TIMESTAMP(3) FROM batch_notice_pending WHERE batch_id=?",Boolean.class,batch));
        var start = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(3);
        try {
            List<Future<?>> settlements = new ArrayList<>();
            for (long task : tasks) settlements.add(pool.submit(() -> {
                start.await();
                credits.cancelQueued(tx,owner,task);
                return null;
            }));
            start.countDown();
            for (var settlement : settlements) settlement.get(15,TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        assertEquals(0,InboxController.unread(db,owner));
        db.update("UPDATE batch_notice_pending SET next_check_at=UTC_TIMESTAMP(3)-INTERVAL 1 SECOND WHERE batch_id=?",batch);
        new BatchNotices(db,tx).scan();
        new BatchNotices(db,tx).scan();
        var result = inbox.list(owner,null,20,false).getBody().items();
        assertEquals(1,result.size());
        assertEquals(InboxNotice.Kind.BATCH_RESULT,result.get(0).kind());
        assertEquals(new InboxController.Target("BATCH",Long.toString(batch)),result.get(0).target());
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM batch_notice_pending WHERE batch_id=?",Long.class,batch));
    }

    @Test
    void singleTaskNotificationRollsBackWithSettlementAndGrantReplaysDoNotDuplicate() {
        db.update("INSERT INTO credit_account(user_id,available,frozen,granted) VALUES (?,0,10,10)",owner);
        long task = task("single-inbox");
        tx.executeWithoutResult(status -> {
            credits.cancelQueued(tx,owner,task);
            status.setRollbackOnly();
        });
        assertEquals(0,InboxController.unread(db,owner));
        assertEquals("QUEUED",db.queryForObject("SELECT status FROM creation_task WHERE task_id=?",String.class,task));
        credits.cancelQueued(tx,owner,task);
        credits.cancelQueued(tx,owner,task);

        var messages = mock(TradeMessages.class);
        when(messages.events()).thenReturn(mock(LocalEvents.class));
        var account = new CreditAccount(db,messages,mock(GrantReceipts.class));
        var paid = new Trade.Paid(newId(),Long.toString(owner),null,20);
        tx.executeWithoutResult(status -> account.grant(paid,"test"));
        tx.executeWithoutResult(status -> account.grant(paid,"test"));
        assertEquals(30,account.balance(owner).available());
        var result = inbox.list(owner,null,20,false).getBody().items();
        assertEquals(2,result.size());
        assertEquals(1,result.stream().filter(message -> message.kind() == InboxNotice.Kind.TASK_RESULT).count());
        assertEquals(1,result.stream().filter(message -> message.kind() == InboxNotice.Kind.CREDIT_GRANTED).count());
    }

    private long task(String request) {
        long task = id(newId());
        db.update("""
                INSERT INTO creation_task(task_id,user_id,request_id,payload_hash,model_id,pricing_version,params,cost_credits,status)
                VALUES (?,?,?,REPEAT('0',32),301,1,JSON_OBJECT(),10,'QUEUED')
                """,task,owner,request);
        return task;
    }
}
