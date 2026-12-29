package com.lingcanvas.ai.campaign;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lingcanvas.ai.catalog.CatalogCache;
import com.lingcanvas.ai.outbox.CampaignOutboxFixture;
import com.lingcanvas.ai.trade.TradeMessages;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.ArrayList;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import static com.lingcanvas.ai.trade.Trade.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@EnabledIfEnvironmentVariable(named="AI_CREATION_TEST_PORT",matches="[0-9]+")
class CampaignReservationsTest {
    private final long campaign=id(newId());
    private final long product=id(newId());
    private final long user=id(newId());
    private final CampaignAdmission admission=mock(CampaignAdmission.class);
    private final CampaignOrders orders=mock(CampaignOrders.class);
    private HikariDataSource dataSource;
    private JdbcTemplate db;
    private TransactionTemplate tx;
    private PurchaseController purchases;
    private SimpleMeterRegistry meters;
    private CampaignDbBudget budget;
    private ReservationEvents outcomes;
    private ReservationRecovery recovery;
    private PurchaseController.Purchase quote;
    private java.util.concurrent.ExecutorService lookups;

    @BeforeEach
    void setUp() {
        var pool=new HikariConfig();
        pool.setJdbcUrl("jdbc:mysql://127.0.0.1:"+System.getenv("AI_CREATION_TEST_PORT")
                +"/ai_campaign_db?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&allowPublicKeyRetrieval=true&useSSL=false");
        pool.setUsername("task_test");
        pool.setPassword(System.getenv("AI_CREATION_TEST_PASSWORD"));
        pool.setMaximumPoolSize(32);
        pool.setMinimumIdle(2);
        dataSource=new HikariDataSource(pool);
        db=new JdbcTemplate(dataSource);
        tx=new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        meters=new SimpleMeterRegistry();
        budget=new CampaignDbBudget(meters,16,2,2,5_000);
        var json=new ObjectMapper().findAndRegisterModules();
        var outbox=CampaignOutboxFixture.create(db,json,tx);
        var messages=new TradeMessages(null,outbox,json);
        purchases=new PurchaseController(db,tx,outbox,json,orders,new CampaignReservations(db),admission,
                new PurchaseReplay(db,meters,32,100,300,1),meters,budget,new CampaignRuntime(db),mock(CampaignQueue.class));
        outcomes=new ReservationEvents(db,messages,budget,new CampaignRuntime(db),new CampaignReservations(db),null);
        lookups=new RecoveryScheduling().reservationLookups();
        recovery=new ReservationRecovery(db,tx,messages,orders,outcomes,lookups,meters,budget,new CampaignRuntime(db));
        quote=new PurchaseController.Purchase("SECKILL",Long.toString(product),Long.toString(campaign),1L,45L);
        db.update("INSERT INTO credit_package(package_id,price_fen,credits,status) VALUES (?,100,20,'ACTIVE')",product);
        db.update("""
                INSERT INTO campaign(initial_mode,campaign_id,package_id,package_version,start_at,end_at,status,price_fen,total,available)
                VALUES ('MYSQL',?,?,1,UTC_TIMESTAMP(3)-INTERVAL 1 MINUTE,UTC_TIMESTAMP(3)+INTERVAL 20 MINUTE,'ACTIVE',45,1,1)
                """,campaign,product);
    }

    @AfterEach
    void clear() {
        if (lookups!=null) lookups.shutdownNow();
        if (dataSource==null) return;
        try {
            db.update("DELETE e FROM outbox_event e JOIN purchase_request p ON e.biz_id=CAST(p.purchase_no AS CHAR) WHERE p.package_id=?",product);
            db.update("DELETE e FROM reservation_exception e JOIN campaign_reservation r USING(reservation_id) WHERE r.campaign_id=?",campaign);
            db.update("DELETE FROM campaign_stock_flow WHERE campaign_id=?",campaign);
            db.update("DELETE FROM campaign_reservation WHERE campaign_id=?",campaign);
            db.update("DELETE FROM campaign_user_quota WHERE campaign_id=?",campaign);
            db.update("DELETE FROM purchase_request WHERE package_id=?",product);
            db.update("DELETE FROM campaign WHERE package_id=?",product);
            db.update("DELETE FROM credit_package WHERE package_id=?",product);
        } finally {
            meters.close();
            dataSource.close();
        }
    }

    private String reserve(String key) {
        return purchases.submit(user,key,quote).purchaseNo();
    }

    private String reservation(String purchase) {
        return db.queryForObject("SELECT reservation_id FROM purchase_request WHERE purchase_no=?",String.class,id(purchase));
    }

    private long available() {
        return db.queryForObject("SELECT available FROM campaign WHERE campaign_id=?",Long.class,campaign);
    }

    private void observe(String purchase,String reservation,String order,String status) {
        when(orders.lookup(purchase,user)).thenReturn(new OrderView(order,status,"NONE",null,45,20,reservation));
        db.update("UPDATE campaign_reservation SET next_check_at='2000-01-01' WHERE reservation_id=?",id(reservation));
        recovery.scan();
    }

    @Test
    void unboundTerminalEvidenceGetsCapacityWithoutDisplacingOrdinaryRecovery() {
        // Under-page (24 < 64): returns all 24 distinct due rows (16 ordinary + 8 urgent).
        db.update("UPDATE campaign SET total=64,available=64 WHERE campaign_id=?",campaign);
        for (int i=0;i<24;i++) {
            var accepted=purchases.submit(1000+i,"priority-"+i,quote);
            db.update("""
                    UPDATE campaign_reservation SET next_check_at=IF(?<16,'2000-01-01','2001-01-01'),
                           unverified_order_no=IF(?<16,NULL,?) WHERE purchase_no=?
                    """,i,i,5000+i,id(accepted.purchaseNo()));
        }
        var underPage=recovery.candidates();
        assertEquals(24,underPage.size());
        assertEquals(24,underPage.stream().distinct().count());
        var urgentUnder=db.queryForList("""
                SELECT reservation_id FROM campaign_reservation WHERE campaign_id=? AND unverified_order_no IS NOT NULL
                """,Long.class,campaign);
        assertEquals(8,underPage.stream().filter(c -> urgentUnder.contains(c.reservation())).count());

        // Exact full page (64 == 64): add 32 ordinary + 8 urgent -> all 64 returned (48 ordinary + 16 urgent).
        for (int i=24;i<64;i++) {
            boolean isOrdinary = i < 56;
            var accepted=purchases.submit(1000+i,"priority-"+i,quote);
            db.update("""
                    UPDATE campaign_reservation SET next_check_at=IF(?,'2000-01-02','2001-01-02'),
                           unverified_order_no=IF(?,NULL,?) WHERE purchase_no=?
                    """,isOrdinary,isOrdinary,5000+i,id(accepted.purchaseNo()));
        }
        var fullPage=recovery.candidates();
        assertEquals(64,fullPage.size());
        assertEquals(64,fullPage.stream().distinct().count());
        var urgentFull=db.queryForList("""
                SELECT reservation_id FROM campaign_reservation WHERE campaign_id=? AND unverified_order_no IS NOT NULL
                """,Long.class,campaign);
        assertEquals(16,fullPage.stream().filter(c -> urgentFull.contains(c.reservation())).count());

        // Frozen campaign hides all candidates.
        db.update("UPDATE campaign_runtime SET freeze_t3=TRUE WHERE campaign_id=?",campaign);
        assertTrue(recovery.candidates().isEmpty());
    }

    @Test
    void overPageRecoveryEnforcesQuarterPriorityQuotaDeduplicationAndOrdinaryFairness() {
        // Over-page (90 > 64):
        // - 4 overlap rows: oldest timestamps (1999-12-31) AND have unverified_order_no (match BOTH urgent & ordinary queries)
        // - 56 ordinary-only rows (2000-01-01 + i sec, unverified_order_no IS NULL)
        // - 30 later urgent-only rows (2001-01-01 + i sec, unverified_order_no IS NOT NULL)
        db.update("UPDATE campaign SET total=90,available=90 WHERE campaign_id=?",campaign);
        var overlapIds = new ArrayList<Long>();
        var ordinaryIds = new ArrayList<Long>();
        var laterUrgentIds = new ArrayList<Long>();
        for (int i=0;i<4;i++) {
            var accepted=purchases.submit(2000+i,"overlap-"+i,quote);
            long resId=id(reservation(accepted.purchaseNo()));
            overlapIds.add(resId);
            db.update("""
                    UPDATE campaign_reservation
                       SET next_check_at=TIMESTAMPADD(SECOND,?,'1999-12-31 23:59:50'),
                           unverified_order_no=?
                     WHERE reservation_id=?
                    """,i,6000+i,resId);
        }
        for (int i=0;i<56;i++) {
            var accepted=purchases.submit(3000+i,"ord-"+i,quote);
            long resId=id(reservation(accepted.purchaseNo()));
            ordinaryIds.add(resId);
            db.update("""
                    UPDATE campaign_reservation
                       SET next_check_at=TIMESTAMPADD(SECOND,?,'2000-01-01 00:00:00'),
                           unverified_order_no=NULL
                     WHERE reservation_id=?
                    """,i,resId);
        }
        for (int i=0;i<30;i++) {
            var accepted=purchases.submit(4000+i,"urg-"+i,quote);
            long resId=id(reservation(accepted.purchaseNo()));
            laterUrgentIds.add(resId);
            db.update("""
                    UPDATE campaign_reservation
                       SET next_check_at=TIMESTAMPADD(SECOND,?,'2001-01-01 00:00:00'),
                           unverified_order_no=?
                     WHERE reservation_id=?
                    """,i,7000+i,resId);
        }

        var candidates=recovery.candidates();
        assertEquals(RecoveryScheduling.BATCH_SIZE,candidates.size());
        assertEquals(RecoveryScheduling.BATCH_SIZE,candidates.stream().distinct().count());
        var selectedIds=candidates.stream().map(ReservationRecovery.Locator::reservation).toList();

        // Priority quota: 64 / 4 = 16 urgent rows (4 overlap + oldest 12 later urgent), zero duplicates.
        assertTrue(selectedIds.containsAll(overlapIds));
        assertEquals(12,laterUrgentIds.subList(0,12).stream().filter(selectedIds::contains).count());
        assertEquals(0,laterUrgentIds.subList(12,30).stream().filter(selectedIds::contains).count());

        // Ordinary fairness: remaining 48 slots go to the 48 oldest ordinary rows without displacing them.
        assertEquals(48,ordinaryIds.subList(0,48).stream().filter(selectedIds::contains).count());
        assertEquals(0,ordinaryIds.subList(48,56).stream().filter(selectedIds::contains).count());

        db.update("UPDATE campaign_runtime SET freeze_t3=TRUE WHERE campaign_id=?",campaign);
        assertTrue(recovery.candidates().isEmpty());
    }

    @Test
    void multiPageRecoveryUsesBatchLookupAndAppliesTerminalAndBindOutcomes() {
        // Multi-page (140 > 2 * 64): 20 urgent PAID + 110 ordinary PENDING_PAYMENT + 10 ordinary CLOSED -> 3 batches (64, 64, 12).
        int total=140;
        db.update("UPDATE campaign SET total=?,available=? WHERE campaign_id=?",total,total,campaign);
        var expectedItems=new java.util.HashMap<String,BatchOrderItem>();
        var paidRes=new ArrayList<Long>();
        var pendingRes=new ArrayList<Long>();
        var closedRes=new ArrayList<Long>();
        for (int i=0;i<total;i++) {
            long uid=5000L+i;
            var accepted=purchases.submit(uid,"multi-"+i,quote);
            String purchaseNo=accepted.purchaseNo();
            String resStr=reservation(purchaseNo);
            long resId=id(resStr);
            String orderNo=newId();
            if (i<20) {
                paidRes.add(resId);
                expectedItems.put(purchaseNo,new BatchOrderItem(purchaseNo,Long.toString(uid),BatchOrderItem.FOUND,
                        new OrderView(orderNo,"PAID","GRANTED",null,45,20,resStr)));
                db.update("""
                        UPDATE campaign_reservation
                           SET next_check_at=TIMESTAMPADD(SECOND,?,'2000-01-01 00:00:00'),
                               unverified_order_no=?
                         WHERE reservation_id=?
                        """,i,id(orderNo),resId);
            } else if (i<130) {
                pendingRes.add(resId);
                expectedItems.put(purchaseNo,new BatchOrderItem(purchaseNo,Long.toString(uid),BatchOrderItem.FOUND,
                        new OrderView(orderNo,"PENDING_PAYMENT","NONE",null,45,20,resStr)));
                db.update("""
                        UPDATE campaign_reservation
                           SET next_check_at=TIMESTAMPADD(SECOND,?,'2000-01-01 00:01:00')
                         WHERE reservation_id=?
                        """,i-20,resId);
            } else {
                closedRes.add(resId);
                expectedItems.put(purchaseNo,new BatchOrderItem(purchaseNo,Long.toString(uid),BatchOrderItem.FOUND,
                        new OrderView(orderNo,"CLOSED","NONE",null,45,20,resStr)));
                db.update("""
                        UPDATE campaign_reservation
                           SET next_check_at=TIMESTAMPADD(SECOND,?,'2000-01-01 00:05:00')
                         WHERE reservation_id=?
                        """,i-130,resId);
            }
        }
        var batchSizes=new ArrayList<Integer>();
        when(orders.lookupBatchV2(anyList())).thenAnswer(invocation -> {
            @SuppressWarnings("unchecked")
            var requested=(java.util.List<String>) invocation.getArgument(0);
            batchSizes.add(requested.size());
            var page=new java.util.LinkedHashMap<String,BatchOrderItem>(requested.size()*2);
            for (String p : requested) {
                page.put(p,expectedItems.getOrDefault(p,new BatchOrderItem(p,null,BatchOrderItem.NOT_FOUND,null)));
            }
            return new CampaignOrders.BatchOrdersV2(page);
        });

        recovery.scan();

        // Explicit batch lookup v2 path verification: 64 + 64 + 12 = 140, zero fallback to single lookup().
        assertEquals(java.util.List.of(64,64,12),batchSizes);
        verify(orders,never()).lookup(anyString(),anyLong());

        assertEquals(20,db.queryForObject(
                "SELECT COUNT(*) FROM campaign_reservation WHERE campaign_id=? AND status='SOLD' AND order_no IS NOT NULL AND unverified_order_no IS NULL",
                Integer.class,campaign));
        assertEquals(110,db.queryForObject(
                "SELECT COUNT(*) FROM campaign_reservation WHERE campaign_id=? AND status='RESERVED' AND order_no IS NOT NULL AND unverified_order_no IS NULL",
                Integer.class,campaign));
        assertEquals(10,db.queryForObject(
                "SELECT COUNT(*) FROM campaign_reservation WHERE campaign_id=? AND status='RELEASED' AND order_no IS NOT NULL",
                Integer.class,campaign));
        assertEquals(10,available());
        assertEquals(3.0,meters.get("lingcanvas.campaign.recovery.rpc").tag("path","batch_v2").tag("outcome","ok").counter().count());
    }

    @Test
    void idempotentRetryBypassesLimiterButDuplicateEligibilityDoesNotConsumeStock() {
        String purchase=reserve("first");
        verify(admission).take(campaign);
        doThrow(new ResponseStatusException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,
                "CAMPAIGN_ADMISSION_UNAVAILABLE")).when(admission).take(campaign);
        assertEquals(purchase,reserve("first"));
        verify(admission,times(1)).take(campaign);
        assertEquals(0,available());
        assertEquals(45,db.queryForObject("""
                SELECT snapshot->>'$.amountFen' FROM purchase_request WHERE purchase_no=?
                """,Long.class,id(purchase)));
        assertEquals("CAMPAIGN_ADMISSION_UNAVAILABLE",
                assertThrows(ResponseStatusException.class,()->reserve("new")).getReason());
        reset(admission);
        assertEquals("ALREADY_RESERVED",assertThrows(ResponseStatusException.class,()->reserve("new")).getReason());
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM purchase_request WHERE package_id=?",Integer.class,product));
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM outbox_event WHERE topic=? AND biz_id=?",Integer.class,CREATE,purchase));
    }

    @Test
    void campaignPriceChangeRequiresFreshQuoteAndPreservesExistingAcceptedSnapshot() {
        String existing=reserve("before-price-change");
        db.update("UPDATE campaign SET price_fen=57,available=1,total=2 WHERE campaign_id=?",campaign);
        assertEquals(existing,reserve("before-price-change"));
        assertEquals("PRICE_CHANGED",assertThrows(ResponseStatusException.class,
                ()->purchases.submit(id(newId()),"new-price",quote)).getReason());
        assertEquals(1,available());
        var current=new PurchaseController.Purchase("SECKILL",quote.packageId(),quote.campaignId(),1L,57L);
        String purchase=purchases.submit(id(newId()),"new-price",current).purchaseNo();
        assertEquals(57,db.queryForObject("SELECT snapshot->>'$.amountFen' FROM purchase_request WHERE purchase_no=?",
                Long.class,id(purchase)));
        assertEquals(0,available());
    }

    @Test
    void activityLimitAndSelloutDoNotVerifyAgain() {
        doThrow(new ResponseStatusException(org.springframework.http.HttpStatus.TOO_MANY_REQUESTS, "CAMPAIGN_BUSY"))
                .when(admission).take(campaign);
        assertEquals("CAMPAIGN_BUSY", assertThrows(ResponseStatusException.class, () -> reserve("limited")).getReason());
        assertEquals(1, meters.get("ai.campaign.replay.query").tag("phase", "cold").timer().count());
        assertNull(meters.find("ai.campaign.purchase.transaction").timer());
        assertNull(meters.find("ai.campaign.replay.query").tag("phase", "verify").timer());
        reset(admission);
        reserve("winner");
        assertEquals("CAMPAIGN_SOLD_OUT", assertThrows(ResponseStatusException.class,
                () -> purchases.submit(user+1,"sold-out",quote)).getReason());
        assertEquals(3, meters.get("ai.campaign.replay.query").tag("phase", "cold").timer().count());
        assertNull(meters.find("ai.campaign.replay.query").tag("phase", "verify").timer());
    }

    @Test
    void exhaustedAdmissionLeavesDatabaseCapacityForDetailsAndTerminalWork() throws Exception {
        var baseline = new CampaignDbBudget(meters,5,1,1,25);
        var started = new java.util.concurrent.CountDownLatch(1);
        var complete = new java.util.concurrent.CountDownLatch(1);
        var worker = Executors.newSingleThreadExecutor();
        try {
            var admission = worker.submit(() -> baseline.call(CampaignDbBudget.Work.ADMISSION,
                    () -> tx.execute(status -> {
                        started.countDown();
                        try { assertTrue(complete.await(5,TimeUnit.SECONDS)); }
                        catch (InterruptedException interrupted) { throw new AssertionError(interrupted); }
                        return true;
                    })));
            assertTrue(started.await(5,TimeUnit.SECONDS));
            assertEquals(1,dataSource.getHikariPoolMXBean().getActiveConnections());
            assertEquals("CAMPAIGN_BUSY",assertThrows(ResponseStatusException.class,() ->
                    baseline.call(CampaignDbBudget.Work.ADMISSION,() -> fail("Busy work entered the database"))).getReason());
            assertEquals(1,baseline.call(CampaignDbBudget.Work.DETAIL,this::available));
            baseline.terminal(() -> tx.executeWithoutResult(status -> db.update(
                    "UPDATE campaign SET available=0 WHERE campaign_id=?",campaign)));
            assertEquals(0,available());
            complete.countDown();
            assertTrue(admission.get(5,TimeUnit.SECONDS));
        } finally {
            complete.countDown();
            worker.shutdownNow();
        }
    }

    @Test
    void recoveryWithNoTerminalPermitRemainsVisibleAndRetriesSoon() throws Exception {
        String purchase = reserve("deferred-recovery");
        String reservation = reservation(purchase);
        String order = newId();
        db.update("""
                UPDATE campaign_reservation SET create_by=UTC_TIMESTAMP(3)-INTERVAL 1 SECOND,
                    next_check_at=UTC_TIMESTAMP(3)-INTERVAL 1 SECOND WHERE reservation_id=?
                """,id(reservation));
        var limited = new CampaignDbBudget(meters,5,1,1,25);
        var worker = Executors.newSingleThreadExecutor();
        var held = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var holdingTask = new java.util.concurrent.atomic.AtomicReference<Future<?>>();
        var recoveryMeters = new SimpleMeterRegistry();
        try {
            when(orders.lookup(purchase,user)).thenAnswer(call -> {
                holdingTask.set(worker.submit(() -> limited.terminal(() -> {
                    held.countDown();
                    try { assertTrue(release.await(5,TimeUnit.SECONDS)); }
                    catch (InterruptedException interrupted) { throw new AssertionError(interrupted); }
                })));
                assertTrue(held.await(5,TimeUnit.SECONDS));
                return new OrderView(order,"CLOSED","NONE",null,45,20,reservation);
            }).thenReturn(new OrderView(order,"CLOSED","NONE",null,45,20,reservation));
            var json = new ObjectMapper().findAndRegisterModules();
            var messages = new TradeMessages(null,CampaignOutboxFixture.create(db,json,tx),json);
            var testRecovery = new ReservationRecovery(db,tx,messages,orders,outcomes,lookups,recoveryMeters,limited,new CampaignRuntime(db));
            testRecovery.scan();
            assertEquals(0,available());
            assertEquals(1,recoveryMeters.get("lingcanvas.campaign.recovery.deferred").gauge().value());
            assertTrue(recoveryMeters.get("lingcanvas.campaign.recovery.budget.rejected").counter().count() >= 1);
            release.countDown();
            holdingTask.get().get(5,TimeUnit.SECONDS);
            testRecovery.scan();
            assertTrue(db.queryForObject("""
                    SELECT next_check_at<=UTC_TIMESTAMP(3)+INTERVAL 3 SECOND
                      FROM campaign_reservation WHERE reservation_id=?
                    """,Boolean.class,id(reservation)));
            assertEquals(0,recoveryMeters.get("lingcanvas.campaign.recovery.deferred").gauge().value());
            db.update("UPDATE campaign_reservation SET next_check_at=UTC_TIMESTAMP(3) WHERE reservation_id=?",id(reservation));
            testRecovery.scan();
            assertEquals(1,available());
            assertEquals(1,recoveryMeters.get("lingcanvas.campaign.recovery.success").counter().count());
        } finally {
            release.countDown();
            worker.shutdownNow();
            recoveryMeters.close();
        }
    }

    @Test
    void purchaseDetailsCarryNoStoreOnSuccessAndFailure() throws Exception {
        reserve("private-detail");
        var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(purchases)
                .addFilters(new CampaignApplication().purchaseNoStore().getFilter()).build();
        for (String key : java.util.List.of("private-detail","missing-detail")) {
            var response = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                    .get("/api/purchases/{requestId}",key).header(USER,Long.toString(user))).andReturn().getResponse();
            assertEquals(key.equals("private-detail") ? 200 : 404,response.getStatus());
            assertEquals("no-store",response.getHeader("Cache-Control"));
        }
    }

    @Test
    void resolvesMissingCommitAcknowledgementFromThePrimary() {
        var uncertain = new TransactionTemplate(tx.getTransactionManager()) {
            @Override public <T> T execute(TransactionCallback<T> action) {
                super.execute(action);
                throw new TransactionSystemException("lost commit acknowledgement");
            }
        };
        var json = new ObjectMapper().findAndRegisterModules();
        var controller = new PurchaseController(db, uncertain, CampaignOutboxFixture.create(db,json,tx), json,
                orders, new CampaignReservations(db), admission, new PurchaseReplay(db,meters,1,100,300,1), meters,budget,new CampaignRuntime(db),mock(CampaignQueue.class));
        String number = controller.submit(user,"lost-ack",quote).purchaseNo();
        assertEquals(number,controller.submit(user,"lost-ack",quote).purchaseNo());
        assertEquals(1,meters.get("ai.campaign.replay.query").tag("phase", "verify").timer().count());
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM outbox_event WHERE biz_id=?",Integer.class,number));
        assertEquals(0,available());
    }

    @Test
    void oldCloseReplaysAfterRepurchaseAndConflictingResultCannotUndoSale() {
        String oldPurchase=reserve("first"), old=reservation(oldPurchase), oldOrder=newId();
        observe(oldPurchase,old,oldOrder,"PENDING_PAYMENT");
        var release=new OrderClosed(oldOrder,oldPurchase,old);
        tx.executeWithoutResult(s->outcomes.closed(release));
        assertEquals(1,available());
        String currentPurchase=reserve("second"), current=reservation(currentPurchase), currentOrder=newId();
        observe(currentPurchase,current,currentOrder,"PENDING_PAYMENT");
        assertNotEquals(old,current);
        tx.executeWithoutResult(s->outcomes.closed(release));
        assertEquals(0,available());
        assertEquals(current,db.queryForObject("""
                SELECT reservation_id FROM campaign_user_quota WHERE campaign_id=? AND user_id=? AND status='RESERVED'
                """,String.class,campaign,user));
        var paid=new Paid(currentOrder,Long.toString(user),current,20,currentPurchase);
        tx.executeWithoutResult(s->outcomes.paid(paid));
        tx.executeWithoutResult(s->outcomes.paid(paid));
        tx.executeWithoutResult(s->outcomes.closed(new OrderClosed(currentOrder,currentPurchase,current)));
        assertEquals(0,available());
        assertEquals("SOLD",db.queryForObject("SELECT status FROM campaign_reservation WHERE reservation_id=?",String.class,id(current)));
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM reservation_exception WHERE reservation_id=?",Integer.class,id(current)));
        assertEquals("ALREADY_PURCHASED",assertThrows(ResponseStatusException.class,()->reserve("third")).getReason());
    }

    @Test
    void absentOrderOnlyEnqueuesTerminationAndVerifiedClosureReleasesStock() {
        String purchase=reserve("no-order"), reservation=reservation(purchase);
        db.update("""
                UPDATE campaign_reservation SET create_by=UTC_TIMESTAMP(3)-INTERVAL 1 SECOND,
                       next_check_at=UTC_TIMESTAMP(3)-INTERVAL 1 SECOND WHERE reservation_id=?
                """,id(reservation));
        recovery.scan();
        assertEquals(0,available());
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM outbox_event WHERE topic=? AND biz_id=?",Integer.class,TERMINATE,purchase));
        when(orders.lookup(purchase,user)).thenReturn(new OrderView(newId(),"CLOSED","NONE",null,45,20,reservation));
        db.update("UPDATE campaign_reservation SET next_check_at=UTC_TIMESTAMP(3)-INTERVAL 1 SECOND WHERE reservation_id=?",
                id(reservation));
        recovery.scan();
        assertEquals(1,available());
    }

    @Test
    void aConflictingCloseCannotReleaseEvenWhenItArrivesBeforeOrderBinding() {
        String purchase=reserve("conflict"), reservation=reservation(purchase), real=newId(), wrong=newId();
        var closing=new OrderClosed(wrong,purchase,reservation);
        tx.executeWithoutResult(s->outcomes.closed(closing));
        assertEquals(0,available());
        assertNull(db.queryForObject("SELECT order_no FROM campaign_reservation WHERE reservation_id=?",String.class,id(reservation)));
        observe(purchase,reservation,real,"PENDING_PAYMENT");
        assertEquals(real,db.queryForObject("SELECT order_no FROM campaign_reservation WHERE reservation_id=?",String.class,id(reservation)));
        assertEquals("ORDER_NUMBER_MISMATCH",db.queryForObject("SELECT reason FROM reservation_exception WHERE reservation_id=?",
                String.class,id(reservation)));
        tx.executeWithoutResult(s->outcomes.closed(closing));
        assertEquals(0,available());
        assertEquals("ORDER_NUMBER_MISMATCH",db.queryForObject("SELECT reason FROM reservation_exception WHERE reservation_id=?",
                String.class,id(reservation)));
        tx.executeWithoutResult(s->outcomes.paid(new Paid(real,Long.toString(user),reservation,20,purchase)));
        assertEquals("SOLD",db.queryForObject("SELECT status FROM campaign_reservation WHERE reservation_id=?",String.class,id(reservation)));
        assertEquals(0,available());
    }

    @Test
    void replaysOriginalEventOnlyAfterDefinitiveMissAndBeforeDeadline() {
        String purchase=reserve("recover"), reservation=reservation(purchase);
        var before=db.queryForMap("SELECT event_id,payload FROM outbox_event WHERE biz_id=?",purchase);
        db.update("UPDATE outbox_event SET state='SENT',attempts=1,next_send_at='2000-01-01' WHERE biz_id=?",purchase);
        db.update("UPDATE campaign_reservation SET next_check_at='2000-01-01' WHERE reservation_id=?",id(reservation));
        when(orders.lookup(purchase,user)).thenThrow(new IllegalStateException("test timeout"));
        recovery.scan();
        assertEquals("SENT",db.queryForObject("SELECT state FROM outbox_event WHERE biz_id=?",String.class,purchase));
        doReturn(null).when(orders).lookup(purchase,user);
        for (int i=0;i<4;i++) {
            db.update("UPDATE campaign_reservation SET next_check_at='2000-01-01' WHERE reservation_id=?",id(reservation));
            recovery.scan();
            assertEquals(i<3 ? "PENDING" : "SENT",
                    db.queryForObject("SELECT state FROM outbox_event WHERE biz_id=?",String.class,purchase));
            db.update("UPDATE outbox_event SET state='SENT' WHERE biz_id=?",purchase);
        }
        assertEquals(before,db.queryForMap("SELECT event_id,payload FROM outbox_event WHERE biz_id=?",purchase));
        assertEquals(3,db.queryForObject("SELECT create_replay_count FROM campaign_reservation WHERE reservation_id=?",
                Integer.class,id(reservation)));
        assertEquals(1,db.queryForObject("SELECT attempts FROM outbox_event WHERE biz_id=?",Integer.class,purchase));
        assertEquals(0,available());
    }

    @Test
    void catalogCursorIncludesSameTimestampAndAvailableOnlySkipsSoldOut() {
        db.update("UPDATE campaign SET start_at='2000-01-01', available=0 WHERE campaign_id=?",campaign);
        long second=campaign==Long.MAX_VALUE-1 ? campaign-1 : campaign+1;
        db.update("""
                INSERT INTO campaign(initial_mode,campaign_id,package_id,package_version,start_at,end_at,status,price_fen,total,available)
                VALUES ('MYSQL',?,?,1,'2000-01-01',UTC_TIMESTAMP(3)+INTERVAL 20 MINUTE,'ACTIVE',45,1,1)
                """,second,product);
        var catalog=new CatalogController(db, CatalogCache.disabled(), meters, budget,new CampaignRuntime(db),null, 0, 1);
        var page=catalog.campaigns(1,null,null,false);
        var next=catalog.campaigns(1,page.getHeaders().getFirst("X-Next-Campaign-Start"),
                page.getHeaders().getFirst("X-Next-Campaign-Id"),false);
        assertEquals(Long.toString(Math.max(campaign,second)),next.getBody().get(0).campaignId());
        assertEquals(Long.toString(second),catalog.campaigns(1,null,null,true).getBody().get(0).campaignId());
    }

    @Test
    void cachedCampaignHomePageKeepsItsCursorAndExpiresAtFirstEnd() throws InterruptedException {
        db.update("UPDATE campaign SET start_at='2000-01-01',end_at=UTC_TIMESTAMP(3)+INTERVAL 2 SECOND WHERE campaign_id=?",campaign);
        long firstExtra = campaign - 101;
        for (int i=0; i<100; i++) {
            db.update("""
                    INSERT INTO campaign(initial_mode,campaign_id,package_id,package_version,start_at,end_at,status,price_fen,total,available)
                    VALUES ('MYSQL',?,?,1,'2001-01-01',UTC_TIMESTAMP(3)+INTERVAL 20 MINUTE,'ACTIVE',45,1,1)
                    """, firstExtra+i,product);
        }
        // Refresh the near end just before the cache load so fixture insertion time cannot consume its TTL.
        db.update("UPDATE campaign SET end_at=UTC_TIMESTAMP(3)+INTERVAL 2 SECOND WHERE campaign_id=?",campaign);
        var catalog=new CatalogController(db,CatalogCache.disabled(),meters,budget,new CampaignRuntime(db),null,60_000,1);
        var first=catalog.campaigns(100,null,null,false);
        assertEquals(Long.toString(campaign),first.getBody().get(0).campaignId());
        String start=first.getHeaders().getFirst("X-Next-Campaign-Start");
        String number=first.getHeaders().getFirst("X-Next-Campaign-Id");
        assertEquals(Long.toString(firstExtra+98),number);

        db.update("UPDATE campaign SET available=0 WHERE campaign_id=?",campaign);
        assertEquals(first,catalog.campaigns(100,null,null,false));
        assertEquals(1,meters.get("ai.campaign.catalog.query").timer().count());
        assertEquals(Long.toString(firstExtra+99),catalog.campaigns(100,start,number,false).getBody().get(0).campaignId());
        assertEquals(Long.toString(firstExtra),catalog.campaigns(100,null,null,true).getBody().get(0).campaignId());

        Thread.sleep(2_050);
        var refreshed=catalog.campaigns(100,null,null,false);
        assertEquals(Long.toString(firstExtra),refreshed.getBody().get(0).campaignId());
        assertNull(refreshed.getHeaders().getFirst("X-Next-Campaign-Id"));
    }

    @Test
    void oneScanDrainsMoreThanOneBatchAndBoundsConcurrentLookups() {
        // 70 > BATCH_SIZE (64), so one scan drains two waves (64 + 6) while bounding single-lookup fallback concurrency <= 8.
        db.update("UPDATE campaign SET total=70,available=70 WHERE campaign_id=?",campaign);
        for (int i=0;i<70;i++) purchases.submit(id(newId()),"backlog-"+i,quote);
        db.update("UPDATE campaign_reservation SET next_check_at='2000-01-01' WHERE campaign_id=?",campaign);
        var active=new java.util.concurrent.atomic.AtomicInteger();
        var peak=new java.util.concurrent.atomic.AtomicInteger();
        when(orders.lookup(anyString(),anyLong())).thenAnswer(call->{
            peak.accumulateAndGet(active.incrementAndGet(),Math::max);
            try {
                Thread.sleep(35);
                return null;
            } finally {
                active.decrementAndGet();
            }
        });
        recovery.scan();
        verify(orders,times(70)).lookup(anyString(),anyLong());
        assertTrue(peak.get()>1 && peak.get()<=8);
        assertEquals(0,available());
    }

    @Test
    void mysqlStockArbitratesConcurrentUniqueUsers() throws Exception {
        race(64,12);
    }

    @Test
    @EnabledIfEnvironmentVariable(named="AI_CAMPAIGN_LOAD_TEST",matches="true")
    void tenThousandUsersCompeteForOneThousandUnits() throws Exception {
        race(10_000,1_000);
    }

    private void race(int requests,int inventory) throws Exception {
        db.update("UPDATE campaign SET total=?,available=? WHERE campaign_id=?",inventory,inventory,campaign);
        var workers=Executors.newFixedThreadPool(Math.min(32,requests));
        var timings=new ConcurrentLinkedQueue<Long>();
        long initialLockTime=lockTime();
        long started=System.nanoTime();
        try {
            var results=new ArrayList<Future<Boolean>>();
            for (int i=0;i<requests;i++) {
                String key="race-"+i;
                results.add(workers.submit(()->{
                    long begin=System.nanoTime();
                    try {
                        purchases.submit(id(newId()),key,quote);
                        timings.add(System.nanoTime()-begin);
                        return true;
                    } catch (ResponseStatusException refused) {
                        assertEquals("CAMPAIGN_SOLD_OUT",refused.getReason());
                        return false;
                    }
                }));
            }
            int accepted=0;
            for (var result:results) if (result.get(60,TimeUnit.SECONDS)) accepted++;
            assertEquals(inventory,accepted);
            assertEquals(0,available());
            assertEquals(inventory,db.queryForObject("SELECT COUNT(*) FROM campaign_reservation WHERE campaign_id=? AND status='RESERVED'",
                    Integer.class,campaign));
            assertEquals(inventory,db.queryForObject("SELECT COUNT(*) FROM campaign_user_quota WHERE campaign_id=? AND status='RESERVED'",
                    Integer.class,campaign));
            assertEquals(inventory,db.queryForObject("""
                    SELECT COUNT(*) FROM purchase_request p JOIN outbox_event e ON e.biz_id=CAST(p.purchase_no AS CHAR)
                     WHERE p.package_id=? AND e.topic=?
                    """,Integer.class,product,CREATE));
            var sorted=timings.stream().mapToLong(Long::longValue).sorted().toArray();
            long p99=TimeUnit.NANOSECONDS.toMillis(sorted[(int)Math.ceil(sorted.length*0.99)-1]);
            System.out.printf("CAMPAIGN race requests=%d accepted=%d soldOut=%d elapsedMs=%d acceptedP99Ms=%d rowLockWaitMs=%d%n",
                    requests,accepted,requests-accepted,TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-started),
                    p99,lockTime()-initialLockTime);
        } finally {
            workers.shutdownNow();
        }
    }

    private long lockTime() {
        return db.queryForObject("SHOW GLOBAL STATUS LIKE 'Innodb_row_lock_time'",(r,i)->r.getLong(2));
    }
}
