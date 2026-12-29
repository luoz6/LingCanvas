package com.lingcanvas.ai.campaign;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lingcanvas.ai.outbox.CampaignOutboxFixture;
import com.lingcanvas.ai.outbox.LocalEvents;
import com.lingcanvas.ai.trade.TradeMessages;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import static com.lingcanvas.ai.trade.Trade.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@EnabledIfEnvironmentVariable(named="AI_CREATION_TEST_PORT",matches="[0-9]+")
@EnabledIfEnvironmentVariable(named="AI_CAMPAIGN_TEST_REDIS_PORT",matches="[0-9]+")
class CampaignQueueTest {
    private final long campaign = id(newId());
    private final long product = id(newId());
    private final long user = id(newId());
    private final String environment = "test-"+UUID.randomUUID().toString().replace("-","");
    private final String namespace = "lc:"+environment+":flash:v1:{"+campaign+"}:";
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private HikariDataSource source;
    private LettuceConnectionFactory connection;
    private JdbcTemplate db;
    private TransactionTemplate tx;
    private StringRedisTemplate template;
    private CampaignRuntime runtime;
    private CampaignQueueRedis redis;
    private CampaignQueueTasks tasks;
    private CampaignQueueWarmup warmup;
    private CampaignQueueMaintenance maintenance;
    private PurchaseController purchases;
    private PurchaseController.Purchase quote;
    private CampaignOrders orders;
    private CampaignAdmission mysqlAdmission;
    private CampaignRuntime.Route route;
    private CampaignConfirmation confirmation;
    private ReservationEvents outcomes;
    private LocalEvents events;
    private CampaignDbBudget budget;
    private ObjectMapper json;
    private CampaignStockAudit stockAudit;
    private CampaignPressure pressure;

    @BeforeEach
    void configure() {
        var pool = new HikariConfig();
        pool.setJdbcUrl("jdbc:mysql://127.0.0.1:"+System.getenv("AI_CREATION_TEST_PORT")
                +"/ai_campaign_db?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&allowPublicKeyRetrieval=true&useSSL=false");
        pool.setUsername("task_test");
        pool.setPassword(System.getenv("AI_CREATION_TEST_PASSWORD"));
        pool.setMaximumPoolSize(16);
        source = new HikariDataSource(pool);
        db = new JdbcTemplate(source);
        tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        connection = new LettuceConnectionFactory("127.0.0.1",Integer.parseInt(System.getenv("AI_CAMPAIGN_TEST_REDIS_PORT")));
        connection.afterPropertiesSet();
        template = new StringRedisTemplate(connection);
        json = new ObjectMapper().findAndRegisterModules();
        budget = new CampaignDbBudget(meters,16,2,2,500);
        pressure = new CampaignPressure(db,budget,meters,tx,2_000,1);
        runtime = new CampaignRuntime(db,meters,500,30,pressure);
        redis = new CampaignQueueRedis(template,meters,environment,100_000,2_000,2_000);
        tasks = new CampaignQueueTasks(db,tx,budget,redis,runtime,meters,mock(org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler.class),2,32,8);
        var queue = new CampaignQueue(db,redis,tasks,"local",true);
        warmup = new CampaignQueueWarmup(db,tx,budget,runtime,queue,redis,"test-ops");
        maintenance = new CampaignQueueMaintenance(db,tx,json,runtime,redis,tasks,budget,64,8);
        orders = mock(CampaignOrders.class);
        stockAudit = new CampaignStockAudit(db,budget,tx);
        mysqlAdmission = mock(CampaignAdmission.class);
        events = CampaignOutboxFixture.create(db,json,tx);
        var messages = new TradeMessages(null,events,json);
        var reservations = new CampaignReservations(db);
        confirmation = new CampaignConfirmation(db,tx,messages,runtime,reservations,tasks,budget,meters,1,200);
        outcomes = new ReservationEvents(db,messages,budget,runtime,reservations,tasks);
        purchases = new PurchaseController(db,tx,events,json,orders,
                reservations,mysqlAdmission,new PurchaseReplay(db,meters,budget,500,300,1),meters,
                budget,runtime,queue);
        quote = new PurchaseController.Purchase("SECKILL",Long.toString(product),Long.toString(campaign),1L,45L);
        db.update("INSERT INTO credit_package(package_id,price_fen,credits,status) VALUES (?,100,20,'ACTIVE')",product);
        db.update("""
                INSERT INTO campaign(initial_mode,campaign_id,package_id,package_version,start_at,end_at,status,price_fen,total,available)
                VALUES ('MYSQL',?,?,1,UTC_TIMESTAMP(3)+INTERVAL 4 SECOND,UTC_TIMESTAMP(3)+INTERVAL 5 MINUTE,'ACTIVE',45,1,1)
                """,campaign,product);
    }

    @AfterEach
    void cleanup() {
        try {
            if (db != null) {
                db.update("DELETE e FROM outbox_event e JOIN purchase_request p ON e.biz_id=CAST(p.purchase_no AS CHAR) WHERE p.package_id=?",product);
                db.update("DELETE FROM campaign_projection_task WHERE campaign_id=?",campaign);
                db.update("DELETE FROM campaign_rebuild_attempt WHERE campaign_id=?",campaign);
                db.update("DELETE FROM campaign_rebuild WHERE campaign_id=?",campaign);
                db.update("DELETE FROM campaign_queue_bucket WHERE campaign_id=?",campaign);
                db.update("DELETE FROM campaign_admission_control WHERE campaign_id=?",campaign);
                db.update("DELETE FROM campaign_queue_count_audit WHERE campaign_id=?",campaign);
                db.update("DELETE FROM campaign_hold_guard WHERE campaign_id=?",campaign);
                db.update("DELETE FROM campaign_intent WHERE campaign_id=?",campaign);
                db.update("DELETE FROM campaign_stock_flow WHERE campaign_id=?",campaign);
                db.update("DELETE e FROM reservation_exception e JOIN campaign_reservation r USING(reservation_id) WHERE r.campaign_id=?",campaign);
                db.update("DELETE FROM campaign_reservation WHERE campaign_id=?",campaign);
                db.update("DELETE FROM campaign_user_quota WHERE campaign_id=?",campaign);
                db.update("DELETE FROM purchase_request WHERE package_id=?",product);
                db.update("DELETE FROM campaign WHERE campaign_id=?",campaign);
                db.update("DELETE FROM campaign_runtime WHERE campaign_id=?",campaign);
                db.update("DELETE FROM credit_package WHERE package_id=?",product);
            }
        } finally {
            if (source != null) source.close();
            if (template != null) {
                var keys = template.keys(namespace+"*");
                if (keys!=null && !keys.isEmpty()) template.delete(keys);
            }
            if (connection != null) connection.destroy();
            meters.close();
        }
    }

    @Test
    void defaultRedisCampaignOpensWithoutTestEndpointAndNeverRefills() {
        db.update("DELETE FROM campaign WHERE campaign_id=?",campaign);
        db.update("""
                INSERT INTO campaign(campaign_id,package_id,package_version,start_at,end_at,status,price_fen,total,available)
                VALUES (?,?,1,UTC_TIMESTAMP(3)-INTERVAL 1 MINUTE,UTC_TIMESTAMP(3)+INTERVAL 5 MINUTE,'ACTIVE',45,1,1)
                """,campaign,product);
        route=runtime.read(campaign);
        assertEquals(CampaignRuntime.Mode.REDIS_MQ,route.mode());
        assertEquals("PREPARING",route.state());
        var productionQueue=new CampaignQueue(db,redis,tasks,"prod",false);
        var initializer=new CampaignQueueWarmup(db,tx,budget,runtime,productionQueue,redis,"");
        assertEquals(403,assertThrows(ResponseStatusException.class,() -> initializer.initialize(Long.toString(campaign),""))
                .getStatusCode().value());
        var failed=spy(redis);
        doThrow(new org.springframework.dao.DataAccessResourceFailureException("offline")).when(failed).enable(any());
        new CampaignQueueWarmup(db,tx,budget,runtime,productionQueue,failed,"").warmDefaults();
        assertEquals("PREPARING",runtime.read(campaign).state());
        initializer.warmDefaults();
        route=runtime.read(campaign);
        assertTrue(route.open());
        assertEquals("1",stock());
        var controller=new PurchaseController(db,tx,events,json,orders,new CampaignReservations(db),mysqlAdmission,
                new PurchaseReplay(db,meters,budget,500,300,1),meters,budget,runtime,productionQueue);
        var accepted=controller.submit(user,"auto",quote);
        assertEquals("QUEUED",controller.lookup(user,"auto").orderStatus());
        assertEquals("0",stock());
        assertEquals(1,available());
        initializer.warmDefaults();
        assertEquals("0",stock());
        consume(UUID.randomUUID().toString(),command(accepted));
        assertEquals(0,available());
        verifyNoInteractions(mysqlAdmission);
    }

    private void open() throws InterruptedException {
        assertEquals(CampaignRuntime.Mode.MYSQL,runtime.read(campaign).mode());
        assertEquals("OPEN",warmup.initialize(Long.toString(campaign),"test-ops").state());
        route = runtime.read(campaign);
        assertEquals("CAMPAIGN_NOT_FRESH",assertThrows(ResponseStatusException.class,
                () -> warmup.initialize(Long.toString(campaign),"test-ops")).getReason());
        long end = System.nanoTime()+TimeUnit.SECONDS.toNanos(6);
        while (Boolean.FALSE.equals(db.queryForObject("SELECT start_at<=UTC_TIMESTAMP(3) FROM campaign WHERE campaign_id=?",
                Boolean.class,campaign))) {
            assertTrue(System.nanoTime()<end,"Activity did not open");
            Thread.sleep(50);
        }
    }

    private String redisKey(String suffix) { return namespace+"e:"+route.epoch()+":"+suffix; }
    private String stock() { return template.opsForValue().get(redisKey("stock")); }
    private int available() { return db.queryForObject("SELECT available FROM campaign WHERE campaign_id=?",Integer.class,campaign); }

    private CampaignRebuild rebuild(CampaignQueueRedis backend) {
        return new CampaignRebuild(db,tx,budget,runtime,backend,stockAudit,orders,meters,30,8);
    }

    private void requestRebuild(CampaignRebuild coordinator) {
        var state=coordinator.status(campaign);
        coordinator.request(campaign,route.epoch(),Long.parseLong(state.version()),"integration-test","Recover isolated Redis",true);
    }

    @ParameterizedTest
    @ValueSource(booleans={true,false})
    void missingAcceptedIntentPreventsRebuild(boolean retainGuard) throws Exception {
        open();
        var receipt=command(purchases.submit(user,"accepted-without-intent",quote));
        db.update("DELETE FROM campaign_intent WHERE purchase_no=?",id(receipt.purchaseNo()));
        if (!retainGuard) db.update("DELETE FROM campaign_hold_guard WHERE reservation_id=?",id(receipt.reservationId()));
        var coordinator=rebuild(redis);
        requestRebuild(coordinator);
        coordinator.scan();
        var state=coordinator.status(campaign);
        assertEquals("PAUSED",state.state());
        assertEquals("ABORTED",state.phase());
        assertEquals("MISSING_INTENT",state.lastError());
        assertEquals(Long.toString(route.epoch()),state.epoch());
    }

    @ParameterizedTest
    @ValueSource(strings={"zero","high","missing"})
    void wrongQueueCountIsAuditedAndCannotStrandAnAcceptedPurchase(String fault) throws Exception {
        open();
        var accepted=command(purchases.submit(user,"counter-recovery",quote));
        if ("missing".equals(fault)) {
            db.update("DELETE FROM campaign_admission_control WHERE campaign_id=?",campaign);
        } else {
            db.update("UPDATE campaign_admission_control SET queued=? WHERE campaign_id=?",
                    "zero".equals(fault) ? 0 : 2_000,campaign);
        }
        var coordinator=rebuild(redis);
        if ("high".equals(fault)) {
            var before=coordinator.status(campaign);
            coordinator.reconcileQueueCount(campaign,route.epoch(),Long.parseLong(before.version()),"integration-test","Repair high count");
        } else if ("missing".equals(fault)) {
            var expired=id(accepted.reservationId());
            expireIntent(expired,40);
            maintenance.scan();
            maintenance.scan();
            assertEquals("REJECTED",db.queryForObject("SELECT state FROM campaign_intent WHERE reservation_id=?",String.class,expired));
        } else {
            var eventId=UUID.randomUUID().toString();
            assertThrows(CampaignPressure.QueueCountMismatch.class,
                    () -> confirmation.withBudget(accepted,() -> consume(eventId,accepted)));
            assertEquals(0,count("campaign_reservation"));
            assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM outbox_event WHERE topic=? AND biz_id=?",
                    Integer.class,CREATE,accepted.purchaseNo()));
            assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM consumed_event WHERE consumer_group=? AND event_id=?",
                    Integer.class,CampaignConfirmation.GROUP,eventId));
            assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM campaign_projection_task WHERE reservation_id=? AND target='CONFIRMED'",
                    Integer.class,id(accepted.reservationId())));
            confirmation.withBudget(accepted,() -> consume(eventId,accepted));
        }
        if ("high".equals(fault)) consume(UUID.randomUUID().toString(),accepted);
        assertEquals(0,db.queryForObject("SELECT queued FROM campaign_admission_control WHERE campaign_id=?",Integer.class,campaign));
        assertEquals(1,db.queryForObject("SELECT actual_count FROM campaign_queue_count_audit WHERE campaign_id=?",Integer.class,campaign));
        assertEquals("PAUSED",coordinator.status(campaign).state());
    }

    @Test
    void finalQueueSlotRefusalRollsBackIntentAndConfirmEvent() throws Exception {
        open();
        var unavailable=spy(runtime);
        doThrow(new ResponseStatusException(org.springframework.http.HttpStatus.TOO_MANY_REQUESTS,"CAMPAIGN_BUSY"))
                .when(unavailable).reserveQueueSlot(any(),org.mockito.ArgumentMatchers.anyLong());
        var admission=new PurchaseController(db,tx,events,json,orders,new CampaignReservations(db),mysqlAdmission,
                new PurchaseReplay(db,meters,budget,500,300,1),meters,budget,unavailable,
                new CampaignQueue(db,redis,tasks,"local",true));
        int confirmEvents=db.queryForObject("SELECT COUNT(*) FROM outbox_event WHERE topic=?",Integer.class,CAMPAIGN_CONFIRM);
        assertEquals("CAMPAIGN_BUSY",assertThrows(ResponseStatusException.class,
                () -> admission.submit(user,"final-slot-refusal",quote)).getReason());
        assertEquals(0,count("campaign_intent"));
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM purchase_request WHERE user_id=?",Integer.class,user));
        assertEquals(confirmEvents,db.queryForObject("SELECT COUNT(*) FROM outbox_event WHERE topic=?",Integer.class,CAMPAIGN_CONFIRM));
        assertEquals("1",stock());
        assertEquals(1,available());
    }

    @ParameterizedTest
    @ValueSource(booleans={true,false})
    void countRepairFencesOldOperatorRequests(boolean alreadyPaused) throws Exception {
        open();
        var coordinator=rebuild(redis);
        if (alreadyPaused) {
            long openVersion=Long.parseLong(coordinator.status(campaign).version());
            tx.executeWithoutResult(status -> runtime.pause(route));
            assertEquals(openVersion+1,Long.parseLong(coordinator.status(campaign).version()));
        }
        var before=coordinator.status(campaign);
        db.update("UPDATE campaign_admission_control SET queued=2000 WHERE campaign_id=?",campaign);
        var ops=new CampaignRebuildOps(coordinator,"ops-key");
        var old=new CampaignRebuildOps.Operation(before.epoch(),before.version(),"operator","Check queue count");
        var repaired=ops.reconcileQueueCount(Long.toString(campaign),old,"ops-key");
        assertEquals("PAUSED",repaired.state());
        assertEquals(Long.parseLong(before.version())+1,Long.parseLong(repaired.version()));
        var conflict=assertThrows(ResponseStatusException.class,() -> ops.rebuild(Long.toString(campaign),old,"ops-key"));
        assertEquals(409,conflict.getStatusCode().value());
        assertEquals("CAMPAIGN_REBUILD_VERSION_CONFLICT",conflict.getReason());
    }

    @Test
    void scheduledCountCheckRepairsFullCounterButPreservesMatchingCount() throws Exception {
        open();
        var coordinator=rebuild(redis);
        var before=coordinator.status(campaign);
        tasks.scanQueueCounts();
        assertEquals(before,coordinator.status(campaign));
        db.update("UPDATE campaign_admission_control SET queued=2000 WHERE campaign_id=?",campaign);
        assertTrue(runtime.read(campaign).queueFull());
        tasks.scanQueueCounts();
        tasks.scanQueueCounts();
        assertEquals("PAUSED",coordinator.status(campaign).state());
        assertEquals(Long.parseLong(before.version())+1,Long.parseLong(coordinator.status(campaign).version()));
        assertFalse(runtime.read(campaign).queueFull());
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM campaign_queue_count_audit WHERE campaign_id=?",
                Integer.class,campaign));
        assertEquals(0,db.queryForObject("SELECT actual_count FROM campaign_queue_count_audit WHERE campaign_id=?",
                Integer.class,campaign));
    }

    @Test
    void countRepairsDuringDrainDoNotConsumeRebuildAttempts() throws Exception {
        open();
        var coordinator=rebuild(redis);
        requestRebuild(coordinator);
        for (int i=0;i<3;i++) {
            db.update("UPDATE campaign_admission_control SET queued=1 WHERE campaign_id=?",campaign);
            var before=coordinator.status(campaign);
            coordinator.reconcileQueueCount(campaign,route.epoch(),Long.parseLong(before.version()),"operator","Recheck count");
        }
        assertNotNull(coordinator.claim(campaign));
        assertEquals("STAGING",coordinator.status(campaign).phase());
        assertEquals(1,count("campaign_rebuild_attempt"));
    }

    private void expireIntent(long reservation,int age) {
        db.update("""
                UPDATE campaign_intent SET accepted_at=TIMESTAMPADD(SECOND,-?,UTC_TIMESTAMP(3)),
                        confirm_by=TIMESTAMPADD(SECOND,30-?,UTC_TIMESTAMP(3)),
                        next_check_at=TIMESTAMPADD(SECOND,30-?,UTC_TIMESTAMP(3))
                 WHERE reservation_id=?
                """,age,age,age,reservation);
    }

    @Test
    void brokenIntentBatchesBackOffWhileOtherIntentsExpire() throws Exception {
        db.update("UPDATE campaign SET total=2,available=2 WHERE campaign_id=?",campaign);
        open();
        var broken=command(purchases.submit(user,"broken-expiry",quote));
        var healthy=command(purchases.submit(user+1,"healthy-expiry",quote));
        expireIntent(id(broken.reservationId()),50);
        expireIntent(id(healthy.reservationId()),40);
        var faulty=spy(tasks);
        doThrow(new IllegalStateException("injected")).when(faulty).reject(any(),eq(id(broken.reservationId())),eq("QUEUE_EXPIRED"));
        var scanner=new CampaignQueueMaintenance(db,tx,json,runtime,redis,faulty,budget,1,8);
        scanner.scan();
        assertEquals("REJECTED",db.queryForObject("SELECT state FROM campaign_intent WHERE reservation_id=?",
                String.class,id(healthy.reservationId())));
        assertTrue(db.queryForObject("SELECT next_check_at>UTC_TIMESTAMP(3) FROM campaign_intent WHERE reservation_id=?",
                Boolean.class,id(broken.reservationId())));
    }

    @Test
    void exhaustedRebuildFencesRedisBeforeReleasingTheBarrier() throws Exception {
        open();
        var backend=spy(redis);
        var coordinator=rebuild(backend);
        requestRebuild(coordinator);
        var first=coordinator.claim(campaign);
        assertNotNull(first);
        assertEquals(CampaignQueueRedis.Result.OK,redis.rebuild("fence",first));
        var stock=stockAudit.read(campaign,redis.maxHolds());
        coordinator.freeze(first);
        for (int attempt=0;attempt<2;attempt++) {
            expireRebuildLease();
            assertNotNull(coordinator.claim(campaign));
        }
        expireRebuildLease();
        var abort=coordinator.claim(campaign);
        assertEquals("ABORTING",coordinator.status(campaign).phase());
        doReturn(CampaignQueueRedis.Result.NOT_READY).doCallRealMethod().when(backend).rebuild(eq("block"),any());
        coordinator.execute(abort);
        assertTrue(coordinator.status(campaign).frozen());
        assertThrows(RejectedExecutionException.class,() -> tx.execute(status -> runtime.terminal(campaign)));
        expireRebuildLease();
        var retry=coordinator.claim(campaign);
        assertEquals(abort.target(),retry.target());
        assertTrue(retry.version()>abort.version());
        coordinator.execute(retry);
        var state=coordinator.status(campaign);
        assertEquals("ABORTED",state.phase());
        assertEquals("PAUSED",state.state());
        assertFalse(state.frozen());
        assertEquals("REBUILD_BUDGET_EXHAUSTED",state.lastError());
        assertEquals(3,count("campaign_rebuild_attempt"));
        assertNotEquals(CampaignQueueRedis.Result.OK,redis.publish(first,stock));
        assertDoesNotThrow(() -> tx.execute(status -> runtime.terminal(campaign)));
    }

    @Test
    void pressureSamplesOneThousandOpenActivitiesWithoutTakingForegroundPermits() throws Exception {
        long last=campaign+1_001;
        var sampling=Executors.newSingleThreadExecutor();
        var batchEntered=new CountDownLatch(1);
        var releaseBatch=new CountDownLatch(1);
        try {
            db.update("""
                    INSERT INTO campaign(initial_mode,campaign_id,package_id,package_version,start_at,end_at,status,price_fen,total,available)
                    WITH RECURSIVE numbers(n) AS (SELECT 1 UNION ALL SELECT n+1 FROM numbers WHERE n<1001)
                    SELECT /*+ SET_VAR(cte_max_recursion_depth=1100) */ 'MYSQL',?+n,?,1,UTC_TIMESTAMP(3)-INTERVAL 2 MINUTE,
                           TIMESTAMPADD(SECOND,IF(n=1001,-1,120),UTC_TIMESTAMP(3)),'ACTIVE',45,1,1 FROM numbers
                    """,campaign,product);
            db.update("UPDATE campaign_runtime SET mode='REDIS_MQ',epoch=1 WHERE campaign_id>? AND campaign_id<=?",campaign,last);
            db.update("""
                    INSERT INTO campaign_admission_control(campaign_id,epoch,sampled_at)
                    SELECT campaign_id,epoch,UTC_TIMESTAMP(3)-INTERVAL 45 SECOND
                    FROM campaign_runtime WHERE campaign_id>? AND campaign_id<=?
                    """,campaign,last);
            source.setMaximumPoolSize(5);
            var baseline=new CampaignDbBudget(meters,5,1,1,100);
            var samplingDb=spy(db);
            doAnswer(invocation -> {
                batchEntered.countDown();
                assertTrue(releaseBatch.await(5,TimeUnit.SECONDS));
                return invocation.callRealMethod();
            }).when(samplingDb).batchUpdate(anyString(),anyList());
            var scanner=new CampaignPressure(samplingDb,baseline,meters,tx,2_000,1);
            var poll=sampling.submit(scanner::scan);
            assertTrue(batchEntered.await(5,TimeUnit.SECONDS));
            assertEquals(1,baseline.call(CampaignDbBudget.Work.ADMISSION,this::available));
            assertEquals(1,baseline.call(CampaignDbBudget.Work.DETAIL,this::available));
            assertEquals(1,baseline.call(CampaignDbBudget.Work.TERMINAL,this::available));
            var replay=new PurchaseReplay(db,meters,baseline,100,300,1);
            assertTrue(replay.find(new PurchaseReplay.Key(user,"absent")).isEmpty());
            releaseBatch.countDown();
            poll.get(15,TimeUnit.SECONDS);
            assertEquals(1_000,db.queryForObject("""
                    SELECT COUNT(*) FROM campaign_admission_control WHERE campaign_id>? AND campaign_id<?
                     AND sampled_at>UTC_TIMESTAMP(3)-INTERVAL 10 SECOND
                    """,Integer.class,campaign,last));
            assertTrue(db.queryForObject("SELECT sampled_at<UTC_TIMESTAMP(3)-INTERVAL 40 SECOND FROM campaign_admission_control WHERE campaign_id=?",
                    Boolean.class,last));
        } finally {
            releaseBatch.countDown();
            sampling.shutdownNow();
            assertTrue(sampling.awaitTermination(5,TimeUnit.SECONDS));
            db.update("DELETE FROM campaign_admission_control WHERE campaign_id>? AND campaign_id<=?",campaign,last);
            db.update("DELETE FROM campaign_runtime WHERE campaign_id>? AND campaign_id<=?",campaign,last);
            db.update("DELETE FROM campaign WHERE campaign_id>? AND campaign_id<=?",campaign,last);
        }
    }

    @Test
    void sentCreateWithinBindingWindowAllowsAdmissionToRecover() throws Exception {
        open();
        var accepted=command(purchases.submit(user,"pressure-recovery",quote));
        consume(UUID.randomUUID().toString(),accepted);
        db.update("UPDATE campaign_reservation SET created_at=UTC_TIMESTAMP(3)-INTERVAL 10 SECOND WHERE reservation_id=?",
                id(accepted.reservationId()));
        db.update("UPDATE outbox_event SET state='SENT' WHERE topic=? AND biz_id=?",CREATE,accepted.purchaseNo());
        db.update("UPDATE campaign_admission_control SET divisor=0 WHERE campaign_id=?",campaign);
        for (int i=0;i<9;i++) {
            db.update("UPDATE campaign_admission_control SET sampled_at=UTC_TIMESTAMP(3)-INTERVAL 11 SECOND WHERE campaign_id=?",campaign);
            pressure.scan();
        }
        assertEquals(1,db.queryForObject("SELECT divisor FROM campaign_admission_control WHERE campaign_id=?",Integer.class,campaign));
        db.update("UPDATE outbox_event SET state='PENDING',created_at=UTC_TIMESTAMP(3)-INTERVAL 31 SECOND WHERE topic=? AND biz_id=?",
                CREATE,accepted.purchaseNo());
        db.update("UPDATE campaign_admission_control SET sampled_at=UTC_TIMESTAMP(3)-INTERVAL 11 SECOND WHERE campaign_id=?",campaign);
        pressure.scan();
        assertEquals(0,db.queryForObject("SELECT divisor FROM campaign_admission_control WHERE campaign_id=?",Integer.class,campaign));
    }

    @Test
    void rebuildAfterRedisLossDrainsAcceptedIntentsAndFencesOldProjections() throws Exception {
        db.update("UPDATE campaign SET total=3,available=3 WHERE campaign_id=?",campaign);
        open();
        var sold=command(purchases.submit(user,"sold-before-loss",quote));
        consume(UUID.randomUUID().toString(),sold);
        tx.executeWithoutResult(status -> outcomes.observe(new ReservationEvents.Evidence(id(sold.reservationId()),id(newId()),
                id(sold.purchaseNo()),user,20L,45L,true)));
        long second=id(newId());
        var accepted=purchases.submit(second,"durable-while-queued",quote);
        var queued=command(accepted);
        template.delete(java.util.Objects.requireNonNull(template.keys(namespace+"*")));
        maintenance.findOrphans();
        assertEquals("PAUSED",runtime.read(campaign).state());
        var coordinator=rebuild(redis);
        requestRebuild(coordinator);
        assertNull(coordinator.claim(campaign));
        assertEquals(accepted,purchases.submit(second,"durable-while-queued",quote));
        assertThrows(ResponseStatusException.class,() -> purchases.submit(id(newId()),"closed-during-drain",quote));
        consume(UUID.randomUUID().toString(),queued);
        long oldEpoch=route.epoch();
        coordinator.scan();
        assertEquals("COMMITTED",coordinator.status(campaign).phase());
        var current=runtime.read(campaign);
        assertTrue(current.epoch()>oldEpoch);
        assertEquals(CampaignQueueRedis.Result.NOT_READY,redis.apply(route,
                new CampaignQueueRedis.Projection(id(queued.reservationId()),"RELEASED",id(queued.purchaseNo()),second)));
        route=current;
        assertEquals("1",stock());
        assertEquals(1,available());
        assertEquals(sold.reservationId(),template.opsForHash().get(redisKey("users"),Long.toString(user)));
        assertEquals(queued.reservationId(),template.opsForHash().get(redisKey("users"),Long.toString(second)));
        assertEquals(0,db.queryForObject("""
                SELECT COUNT(*) FROM campaign_projection_task WHERE campaign_id=? AND epoch=?
                  AND (state<>'SUPERSEDED' OR covered_by_rebuild_id IS NULL)
                """,Integer.class,campaign,oldEpoch));
        assertThrows(ResponseStatusException.class,() -> purchases.submit(user,"sold-stays-limited",quote));
        tx.executeWithoutResult(status -> outcomes.observe(new ReservationEvents.Evidence(id(queued.reservationId()),
                id(newId()),id(queued.purchaseNo()),second,20L,45L,false)));
        tasks.drain();
        assertEquals("2",stock());
        assertEquals(2,available());
        assertNull(template.opsForHash().get(redisKey("users"),Long.toString(second)));
    }

    @Test
    void expiredCoordinatorsCannotPublishOrSwitchAfterTakeover() throws Exception {
        open();
        var accepted=command(purchases.submit(user,"freeze-terminal",quote));
        consume(UUID.randomUUID().toString(),accepted);
        long reservation=id(accepted.reservationId()),purchase=id(accepted.purchaseNo()),order=id(newId());
        tx.executeWithoutResult(status -> outcomes.observe(new ReservationEvents.Evidence(reservation,order,purchase,user,20L,45L,null)));
        var first=rebuild(redis);
        var second=rebuild(redis);
        var third=rebuild(redis);
        requestRebuild(first);
        var abandoned=first.claim(campaign);
        assertNull(second.claim(campaign));
        var snapshot=stockAudit.read(campaign,10);
        assertEquals(CampaignQueueRedis.Result.OK,redis.rebuild("fence",abandoned));
        assertEquals(CampaignQueueRedis.Result.OK,redis.writeSnapshot("put",abandoned,java.util.List.copyOf(snapshot.holds().values())));
        first.freeze(abandoned);
        assertEquals(CampaignQueueRedis.Result.NOT_READY,redis.publish(abandoned.withDeadline(1),snapshot));
        expireRebuildLease();
        var published=second.claim(campaign);
        assertTrue(second.status(campaign).frozen());
        assertTrue(published.target()>abandoned.target());
        assertEquals(CampaignQueueRedis.Result.OK,redis.rebuild("fence",published));
        assertEquals(CampaignQueueRedis.Result.NOT_READY,redis.publish(abandoned,snapshot));
        assertEquals(CampaignQueueRedis.Result.NOT_READY,redis.writeSnapshot("verify",abandoned,java.util.List.copyOf(snapshot.holds().values())));
        assertEquals(CampaignQueueRedis.Result.OK,redis.writeSnapshot("put",published,java.util.List.copyOf(snapshot.holds().values())));
        assertEquals(CampaignQueueRedis.Result.OK,redis.publish(published,snapshot));
        assertEquals(Long.toString(route.epoch()),second.status(campaign).epoch());
        expireRebuildLease();
        String closeEvent=UUID.randomUUID().toString();
        var close=new OrderClosed(Long.toString(order),accepted.purchaseNo(),accepted.reservationId());
        assertThrows(RejectedExecutionException.class,
                () -> events.consumeOnce("campaign-release",closeEvent,() -> outcomes.closed(close)));
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM consumed_event WHERE event_id=?",Integer.class,closeEvent));
        assertEquals(0,available());
        var replacement=third.claim(campaign);
        assertTrue(replacement.target()>published.target());
        third.execute(replacement);
        assertThrows(RuntimeException.class,() -> second.complete(published,snapshot));
        assertEquals(CampaignQueueRedis.Result.NOT_READY,redis.publish(published,snapshot));
        assertEquals("COMMITTED",third.status(campaign).phase());
        assertFalse(third.status(campaign).frozen());
        events.consumeOnce("campaign-release",closeEvent,() -> outcomes.closed(close));
        tasks.drain();
        route=runtime.read(campaign);
        assertEquals("1",stock());
        assertEquals(1,available());
        third.cleanOne();
        assertEquals(3,db.queryForObject("""
                SELECT COUNT(*) FROM campaign_rebuild_attempt WHERE campaign_id=? AND cleaned_at IS NOT NULL
                """,Integer.class,campaign));
    }

    @Test
    void finalSnapshotIncludesTerminalChangesDuringStaging() throws Exception {
        open();
        var accepted=command(purchases.submit(user,"close-during-staging",quote));
        consume(UUID.randomUUID().toString(),accepted);
        var backend=spy(redis);
        doAnswer(invocation -> {
            var result=invocation.callRealMethod();
            tx.executeWithoutResult(status -> outcomes.observe(new ReservationEvents.Evidence(id(accepted.reservationId()),
                    id(newId()),id(accepted.purchaseNo()),user,20L,45L,false)));
            return result;
        }).when(backend).writeSnapshot(eq("put"),any(),anyList());
        var coordinator=rebuild(backend);
        requestRebuild(coordinator);
        coordinator.scan();
        assertEquals("COMMITTED",coordinator.status(campaign).phase());
        route=runtime.read(campaign);
        assertEquals("1",stock());
        assertEquals(1,available());
        assertNull(template.opsForHash().get(redisKey("users"),Long.toString(user)));
    }

    @Test
    void inconsistentLedgerStaysPausedAndCanBeRebuiltAfterRepair() throws Exception {
        open();
        var accepted=command(purchases.submit(user,"missing-ledger",quote));
        consume(UUID.randomUUID().toString(),accepted);
        long reservation=id(accepted.reservationId());
        db.update("DELETE FROM campaign_stock_flow WHERE reservation_id=?",reservation);
        var coordinator=rebuild(redis);
        requestRebuild(coordinator);
        coordinator.scan();
        assertEquals("ABORTED",coordinator.status(campaign).phase());
        assertEquals("STOCK_FLOW_MISMATCH",coordinator.status(campaign).lastError());
        assertEquals("PAUSED",runtime.read(campaign).state());
        assertEquals(route.epoch(),runtime.read(campaign).epoch());
        assertFalse(coordinator.status(campaign).frozen());
        new CampaignReservations(db).recordStock(campaign,reservation,"RESERVE",-1);
        requestRebuild(coordinator);
        coordinator.scan();
        assertEquals("COMMITTED",coordinator.status(campaign).phase());
        assertEquals(0,available());
    }

    @Test
    void anOrderForARejectedPurchaseBlocksRebuild() throws Exception {
        open();
        var accepted=command(purchases.submit(user,"rejected-with-order",quote));
        db.update("""
                UPDATE campaign_intent SET accepted_at=UTC_TIMESTAMP(3)-INTERVAL 2 SECOND,
                       confirm_by=UTC_TIMESTAMP(3)-INTERVAL 1 SECOND WHERE reservation_id=?
                """,id(accepted.reservationId()));
        consume(UUID.randomUUID().toString(),accepted);
        when(orders.hasOrderForAnyPurchase(java.util.List.of(accepted.purchaseNo()))).thenReturn(true);
        var coordinator=rebuild(redis);
        requestRebuild(coordinator);
        coordinator.scan();
        var state=coordinator.status(campaign);
        assertEquals("ABORTED",state.phase());
        assertEquals("REJECTED_HAS_ORDER",state.lastError());
        assertEquals("PAUSED",state.state());
        assertEquals(1,available());
    }

    private void expireRebuildLease() {
        db.update("UPDATE campaign_runtime SET lease_until=UTC_TIMESTAMP(3)-INTERVAL 1 SECOND WHERE campaign_id=?",campaign);
    }

    @Test
    void queueBucketsShareExactCapacityAndReleaseTheRecordedFallback() throws Exception {
        open();
        var counters=new CampaignPressure(db,budget,meters,tx,3,2);
        var gates=new CampaignRuntime(db,meters,0,30,counters);
        tx.executeWithoutResult(status -> counters.reset(campaign,route.epoch()));
        db.update("UPDATE campaign_admission_control SET divisor=0 WHERE campaign_id=?",campaign);
        assertEquals(503,assertThrows(ResponseStatusException.class,() -> tx.executeWithoutResult(status ->
                counters.reserve(campaign,route.epoch(),2,3))).getStatusCode().value());
        db.update("UPDATE campaign_admission_control SET divisor=1 WHERE campaign_id=?",campaign);
        var accepted=command(purchases.submit(user,"buckets",quote));
        long reservation=id(accepted.reservationId());
        int preferred=Math.floorMod(reservation,2);
        assertEquals(2,gates.read(campaign).buckets());
        // Saturate whichever bucket the request chose, then force it to borrow the other one.
        tx.executeWithoutResult(status -> {
            counters.release(campaign,route.epoch(),preferred);
            counters.reserve(campaign,route.epoch(),2,3);
            counters.reserve(campaign,route.epoch(),2,4);
            if (preferred==0) {
                counters.release(campaign,route.epoch(),1);
                counters.reserve(campaign,route.epoch(),2,6);
            }
            counters.reserve(campaign,route.epoch(),2,reservation);
        });
        assertEquals(1-preferred,db.queryForObject("SELECT queue_bucket FROM campaign_intent WHERE reservation_id=?",
                Integer.class,reservation));
        assertTrue(gates.read(campaign).queueFull());
        assertEquals(429,assertThrows(ResponseStatusException.class,() -> tx.executeWithoutResult(status ->
                counters.reserve(campaign,route.epoch(),2,reservation))).getStatusCode().value());
        consume(UUID.randomUUID().toString(),accepted);
        assertFalse(gates.read(campaign).queueFull());
        assertEquals(preferred==0 ? 0 : 1,db.queryForObject("""
                SELECT queued FROM campaign_queue_bucket WHERE campaign_id=? AND bucket_no=?
                """,Integer.class,campaign,1-preferred));
        tx.executeWithoutResult(status -> {
            counters.reserve(campaign,route.epoch(),2,1-preferred+8);
            status.setRollbackOnly();
        });
        assertFalse(gates.read(campaign).queueFull());
    }

    @Test
    void lostBucketRepairsUnderPauseAndQueuedCacheDoesNotHideRejection() throws Exception {
        open();
        var counters=new CampaignPressure(db,budget,meters,tx,2000,16);
        tx.executeWithoutResult(status -> counters.reset(campaign,route.epoch()));
        var accepted=command(purchases.submit(user,"cache",quote));
        assertEquals("QUEUED",purchases.lookup(user,"cache").orderStatus());
        assertEquals("QUEUED",purchases.lookup(user,"cache").orderStatus());
        assertEquals(1,meters.get("ai.campaign.lookup.queued.hits").counter().count());
        assertEquals(404,assertThrows(ResponseStatusException.class,() -> purchases.lookup(user+1,"cache")).getStatusCode().value());
        db.update("DELETE FROM campaign_queue_bucket WHERE campaign_id=? AND bucket_no=?",campaign,
                Math.floorMod(id(accepted.reservationId()),16));
        tasks.scanQueueCounts();
        assertEquals("PAUSED",runtime.read(campaign).state());
        assertEquals(1,runtime.read(campaign).buckets());
        assertEquals(1,db.queryForObject("SELECT actual_count FROM campaign_queue_count_audit WHERE campaign_id=?",Integer.class,campaign));
        rejectForTest(accepted);
        assertEquals("REJECTED",purchases.lookup(user,"cache").orderStatus());
        assertEquals(0,db.queryForObject("SELECT queued FROM campaign_admission_control WHERE campaign_id=?",Integer.class,campaign));
    }

    @Test
    void liveCatalogKeepsPageSnapshotAndReflectsRedisAndAdmissionChanges() throws Exception {
        open();
        var pressure=new CampaignPressure(db,budget,meters,tx,2,1);
        var gates=new CampaignRuntime(db,meters,500,30,pressure);
        gates.resetPressure(campaign,route.epoch());
        var catalog=new CatalogController(db,com.lingcanvas.ai.catalog.CatalogCache.disabled(),meters,budget,gates,redis,60_000,1);
        var page=catalog.campaigns(100,null,null,false);
        assertTrue(page.getBody().get(0).admissionAvailable());
        command(purchases.submit(user,"catalog-reserve",quote));
        var updated=catalog.campaigns(100,null,null,true).getBody().get(0);
        assertEquals(0,updated.available());
        assertTrue(updated.admissionAvailable());
        pressure.reserve(campaign,route.epoch());
        assertEquals(429,assertThrows(ResponseStatusException.class,() -> pressure.reserve(campaign,route.epoch())).getStatusCode().value());
        assertFalse(catalog.campaigns(100,null,null,false).getBody().get(0).admissionAvailable());
        pressure.release(campaign,route.epoch());
        db.update("""
                UPDATE campaign_intent SET accepted_at=UTC_TIMESTAMP(3)-INTERVAL 16 SECOND WHERE campaign_id=?
                """,campaign);
        db.update("UPDATE campaign_admission_control SET sampled_at=UTC_TIMESTAMP(3)-INTERVAL 10 SECOND WHERE campaign_id=?",campaign);
        pressure.scan();
        assertFalse(gates.read(campaign).open());
        assertEquals(503,assertThrows(ResponseStatusException.class,
                () -> tx.executeWithoutResult(status -> gates.requireOpen(route))).getStatusCode().value());
        assertEquals(1,meters.get("ai.campaign.admission.pressure").tag("level","0").counter().count());
        var held=catalog.campaigns(100,null,null,false).getBody().get(0);
        assertFalse(held.admissionAvailable());
        assertEquals(1,held.available());
        db.update("UPDATE campaign_admission_control SET divisor=1 WHERE campaign_id=?",campaign);
        template.delete(namespace+"meta");
        assertFalse(catalog.campaigns(100,null,null,false).getBody().get(0).admissionAvailable());
    }

    @Test
    void admissionRecoversOnlyAfterThreeConsecutiveHealthyWindows() {
        assertEquals(new CampaignPressure.Level(2,0),CampaignPressure.nextLevel(1,0,5,0));
        assertEquals(new CampaignPressure.Level(0,0),CampaignPressure.nextLevel(2,2,15,0));
        assertEquals(new CampaignPressure.Level(0,0),CampaignPressure.nextLevel(1,0,0,30));
        assertEquals(new CampaignPressure.Level(0,1),CampaignPressure.nextLevel(0,0,0,0));
        assertEquals(new CampaignPressure.Level(0,2),CampaignPressure.nextLevel(0,1,1,4));
        assertEquals(new CampaignPressure.Level(0,0),CampaignPressure.nextLevel(0,2,2,0));
        assertEquals(new CampaignPressure.Level(4,0),CampaignPressure.nextLevel(0,2,0,0));
        assertEquals(new CampaignPressure.Level(2,0),CampaignPressure.nextLevel(4,2,0,0));
        assertEquals(new CampaignPressure.Level(1,0),CampaignPressure.nextLevel(2,2,0,0));
    }

    @Test
    void malformedStockAndIncompleteReleaseNeverAdvanceTheProjection() throws Exception {
        db.update("UPDATE campaign SET total=2,available=2 WHERE campaign_id=?",campaign);
        open();
        var receipt=command(purchases.submit(user,"corrupt-release",quote));
        long reservation=id(receipt.reservationId());
        var projection=new CampaignQueueRedis.Projection(reservation,"RELEASED",id(receipt.purchaseNo()),user);
        String holds=redisKey("holds");
        var raw=(String) template.opsForHash().get(holds,receipt.reservationId());
        template.opsForValue().set(redisKey("stock"),"01");
        assertEquals(CampaignQueueRedis.Result.NOT_READY,redis.reserve(route,new PurchaseReplay.Key(user+1,"reserve"),
                new byte[32],new CampaignQueueRedis.Hold(newId(),newId()),quote));
        assertEquals(CampaignQueueRedis.Result.NOT_READY,redis.apply(route,projection));
        assertEquals(raw,template.opsForHash().get(holds,receipt.reservationId()));
        assertEquals("01",stock());
        template.opsForValue().set(redisKey("stock"),"1");
        var incomplete=(com.fasterxml.jackson.databind.node.ObjectNode) json.readTree(raw);
        incomplete.put("state","RELEASED");
        template.opsForHash().put(holds,receipt.reservationId(),incomplete.toString());
        assertEquals(CampaignQueueRedis.Result.INCOMPLETE_WRITE,redis.apply(route,projection));
        assertEquals(receipt.reservationId(),template.opsForHash().get(redisKey("users"),Long.toString(user)));
        assertNotNull(template.opsForZSet().score(redisKey("pending"),receipt.reservationId()));
        incomplete.put("state","RELEASING");
        template.opsForHash().put(holds,receipt.reservationId(),incomplete.toString());
        template.opsForValue().set(redisKey("stock"),"2");
        assertEquals(CampaignQueueRedis.Result.INCOMPLETE_WRITE,redis.apply(route,projection));
        assertEquals("2",stock());
    }

    private long rejectForTest(CampaignConfirm receipt) {
        long reservation=id(receipt.reservationId());
        tx.executeWithoutResult(status -> tasks.reject(route,reservation,"QUEUE_EXPIRED"));
        return db.queryForObject("SELECT task_id FROM campaign_projection_task WHERE reservation_id=? AND target='RELEASED'",
                Long.class,reservation);
    }

    @Test
    void mutuallyConsistentRedisBindingsCannotOverrideTheDatabaseOwner() throws Exception {
        open();
        var receipt=command(purchases.submit(user,"wrong-owner",quote));
        long task=rejectForTest(receipt);
        String holds=redisKey("holds");
        var hold=(com.fasterxml.jackson.databind.node.ObjectNode) json.readTree((String)
                template.opsForHash().get(holds,receipt.reservationId()));
        hold.put("user",Long.toString(user+1));
        template.opsForHash().put(holds,receipt.reservationId(),hold.toString());
        template.opsForHash().delete(redisKey("users"),Long.toString(user));
        template.opsForHash().delete(redisKey("requests"),user+":wrong-owner");
        template.opsForHash().put(redisKey("users"),Long.toString(user+1),receipt.reservationId());
        template.opsForHash().put(redisKey("requests"),(user+1)+":wrong-owner",receipt.reservationId());
        assertTrue(tasks.process(task));
        assertEquals("OWNER_MISMATCH",db.queryForObject(
                "SELECT last_error FROM campaign_projection_task WHERE task_id=?",String.class,task));
        assertEquals("PAUSED",runtime.read(campaign).state());
        assertEquals("0",stock());
    }

    @Test
    void temporaryDatabaseBudgetFailureAfterClaimLeavesTheActivityOpen() throws Exception {
        open();
        var receipt=command(purchases.submit(user,"budget",quote));
        long task=rejectForTest(receipt);
        var redisSpy=spy(redis);
        var tightBudget=new CampaignDbBudget(meters,5,1,1,50);
        var worker=Executors.newSingleThreadExecutor();
        var occupied=new CountDownLatch(1);
        var release=new CountDownLatch(1);
        try {
            doAnswer(call -> {
                worker.submit(() -> tightBudget.runWithPermit(CampaignDbBudget.Work.QUEUE,() -> {
                    occupied.countDown();
                    try { assertTrue(release.await(5,TimeUnit.SECONDS)); }
                    catch (InterruptedException interrupted) { throw new AssertionError(interrupted); }
                    return null;
                }));
                assertTrue(occupied.await(5,TimeUnit.SECONDS));
                return call.callRealMethod();
            }).when(redisSpy).applyBatch(anyList());
            var projectionTasks=new CampaignQueueTasks(db,tx,tightBudget,redisSpy,runtime,meters,
                    mock(org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler.class),1,32,8);
            assertThrows(RejectedExecutionException.class,() -> projectionTasks.process(task));
            assertEquals("OPEN",runtime.read(campaign).state());
            assertEquals("1",stock());
            release.countDown();
            worker.shutdown();
            assertTrue(worker.awaitTermination(5,TimeUnit.SECONDS));
            db.update("UPDATE campaign_projection_task SET next_check_at=UTC_TIMESTAMP(3),lease_until=UTC_TIMESTAMP(3) WHERE task_id=?",task);
            assertTrue(tasks.process(task));
            assertEquals("DONE",db.queryForObject("SELECT state FROM campaign_projection_task WHERE task_id=?",String.class,task));
            assertEquals("OPEN",runtime.read(campaign).state());
            assertEquals("1",stock());
        } finally {
            release.countDown();
            worker.shutdownNow();
        }
    }

    @Test
    void confirmTimersIncludeCommitOnlyOnDurableConfirmation() throws Exception {
        open();
        var event=command(purchases.submit(user,"timed",quote));
        String eventId=UUID.randomUUID().toString();
        assertThrows(IllegalStateException.class,() -> confirmation.withBudget(event,() ->
                tx.executeWithoutResult(status -> {
                    confirmation.confirm(event,"test");
                    throw new IllegalStateException("rollback");
                })));
        assertNull(meters.find("ai.campaign.confirm.commit").timer());
        confirmation.withBudget(event,() -> consume(eventId,event));
        confirmation.withBudget(event,() -> consume(eventId,event));
        assertEquals(3,meters.get("ai.campaign.confirm.transaction").timer().count());
        assertEquals(1,meters.get("ai.campaign.confirm.commit").timer().count());
        assertEquals(1,count("campaign_reservation"));
    }

    @Test
    void sameActivityConfirmationsWaitForThePriorCallbackOutsideJdbc() throws Exception {
        var command=new CampaignConfirm(newId(),newId(),Long.toString(campaign),newId());
        var entered=new CountDownLatch(1);
        var done=new CountDownLatch(1);
        var arrivals=new CountDownLatch(2);
        var workers=Executors.newFixedThreadPool(3);
        try {
            var leader=workers.submit(() -> confirmation.withBudget(command,() -> {
                entered.countDown();
                try { assertTrue(done.await(5,TimeUnit.SECONDS)); }
                catch (InterruptedException interrupted) { throw new AssertionError(interrupted); }
            }));
            assertTrue(entered.await(5,TimeUnit.SECONDS));
            var waiting=java.util.stream.IntStream.range(0,2).mapToObj(i -> workers.submit(() -> {
                arrivals.countDown();
                confirmation.withBudget(command,() -> {});
            })).toList();
            assertTrue(arrivals.await(5,TimeUnit.SECONDS));
            assertThrows(java.util.concurrent.TimeoutException.class,() -> waiting.get(0).get(30,TimeUnit.MILLISECONDS));
            assertEquals(0,source.getHikariPoolMXBean().getActiveConnections());
            done.countDown();
            leader.get(5,TimeUnit.SECONDS);
            for (var follower : waiting) follower.get(5,TimeUnit.SECONDS);
            assertEquals(3,meters.get("ai.campaign.confirm.attempts").counter().count());
        } finally {
            done.countDown();
            workers.shutdownNow();
        }
    }

    @Test
    void overdueProjectionBlocksOnlyNewAdmissionUntilDrained() throws Exception {
        open();
        var receipt=purchases.submit(user,"projection-backlog",quote);
        long task=rejectForTest(command(receipt));
        db.update("UPDATE campaign_projection_task SET created_at=UTC_TIMESTAMP(3)-INTERVAL 40 SECOND WHERE task_id=?",task);
        var monitoring=new CampaignQueueMetrics(db,budget,meters,30);
        monitoring.sample();
        assertEquals(1,meters.get("ai.campaign.projection.pending").gauge().value());
        assertTrue(meters.get("ai.campaign.projection.oldest.seconds").gauge().value()>=40);
        assertEquals("PAUSED",runtime.read(campaign).state());
        assertEquals(receipt,purchases.submit(user,"projection-backlog",quote));
        assertThrows(ResponseStatusException.class,() -> tx.executeWithoutResult(status -> runtime.requireOpen(route)));
        assertTrue(tasks.process(task));
        monitoring.sample();
        assertEquals(0,meters.get("ai.campaign.projection.pending").gauge().value());
        assertTrue(runtime.read(campaign).open());
        assertEquals("1",stock());
    }

    @Test
    void tenThousandSoldOutRoutesReuseOneDatabaseRead() throws Exception {
        open();
        purchases.submit(user,"last-unit",quote);
        var routes=new CampaignRuntime(db,meters,5000,30);
        double before=meters.get("ai.campaign.runtime.reads").counter().count();
        for (int i=0;i<10_000;i++) assertTrue(routes.cachedAdmission(campaign,budget).open());
        assertEquals(before+1,meters.get("ai.campaign.runtime.reads").counter().count());
        tx.executeWithoutResult(status -> routes.pause(route));
        assertFalse(routes.cachedAdmission(campaign,budget).open());
        assertEquals(before+2,meters.get("ai.campaign.runtime.reads").counter().count());
    }

    @Test
    void oneThousandSimultaneousExpiriesDrainWithBoundedBatches() throws Exception {
        int pending=1_000;
        db.update("UPDATE campaign SET total=?,available=? WHERE campaign_id=?",pending,pending,campaign);
        open();
        for (int i=1;i<=pending;i++) purchases.submit(20_000+i,"bulk-expiry",quote);
        assertEquals("0",stock());
        db.update("""
                UPDATE campaign_intent SET accepted_at=UTC_TIMESTAMP(3)-INTERVAL 40 SECOND,
                    confirm_by=UTC_TIMESTAMP(3)-INTERVAL 10 SECOND,next_check_at=UTC_TIMESTAMP(3)
                 WHERE campaign_id=?
                """,campaign);
        long since=System.nanoTime();
        maintenance.scan();
        assertTrue(tasks.drain());
        int firstBatch=db.queryForObject("""
                SELECT COUNT(*) FROM campaign_intent WHERE campaign_id=? AND state='REJECTED'
                """,Integer.class,campaign);
        assertTrue(firstBatch>32 && firstBatch<pending);
        for (int i=0;i<5;i++) {
            maintenance.scan();
            if (!tasks.drain()) break;
        }
        assertEquals(pending,db.queryForObject("""
                SELECT COUNT(*) FROM campaign_projection_task WHERE campaign_id=? AND state='DONE' AND target='RELEASED'
                """,Integer.class,campaign));
        assertEquals(Integer.toString(pending),stock());
        assertEquals(pending,available());
        assertEquals(0,count("campaign_reservation"));
        System.out.println("Bulk expiry: "+pending+" released in "+TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-since)+" ms");
    }

    private CampaignConfirm command(PurchaseController.Accepted receipt) {
        String reservation=db.queryForObject("SELECT reservation_id FROM campaign_intent WHERE purchase_no=?",
                String.class,id(receipt.purchaseNo()));
        return new CampaignConfirm(receipt.purchaseNo(),reservation,quote.campaignId(),Long.toString(route.epoch()));
    }

    private void consume(String eventId,CampaignConfirm command) {
        events.consumeOnce(CampaignConfirmation.GROUP,eventId,() -> confirmation.confirm(command,"confirm-test"));
    }

    private int count(String table) {
        return db.queryForObject("SELECT COUNT(*) FROM "+table+" WHERE campaign_id=?",Integer.class,campaign);
    }

    @Test
    void confirmationAfterNaturalEndCreatesOneReservationAndTheOriginalOrderCommand() throws Exception {
        open();
        var receipt=purchases.submit(user,"new",quote);
        var command=command(receipt);
        db.update("""
                UPDATE campaign c JOIN campaign_intent i USING(campaign_id)
                SET c.end_at=i.accepted_at+INTERVAL 1000 MICROSECOND WHERE i.purchase_no=?
                """,id(receipt.purchaseNo()));
        Thread.sleep(10);
        db.update("UPDATE campaign_runtime SET state='PAUSED' WHERE campaign_id=?",campaign);
        String eventId=UUID.randomUUID().toString();
        consume(eventId,command);
        consume(eventId,command);
        consume(UUID.randomUUID().toString(),command);
        tasks.drain();
        assertEquals(0,available());
        assertEquals("0",stock());
        assertEquals(1,count("campaign_reservation"));
        assertEquals(1,count("campaign_stock_flow"));
        assertEquals("CONFIRMED",db.queryForObject("SELECT state FROM campaign_intent WHERE reservation_id=?",
                String.class,id(command.reservationId())));
        var payload=db.queryForObject("SELECT payload FROM outbox_event WHERE topic=? AND biz_id=?",
                String.class,CREATE,receipt.purchaseNo());
        var created=json.treeToValue(json.readTree(payload).get("payload"),Create.class);
        var deadline=db.queryForObject("SELECT create_by FROM campaign_intent WHERE reservation_id=?",
                java.time.LocalDateTime.class,id(command.reservationId()));
        assertEquals(deadline.toInstant(java.time.ZoneOffset.UTC),created.createBy());
        assertEquals(command.reservationId(),created.reservationId());
        assertEquals("ACCEPTED",purchases.lookup(user,"new").orderStatus());
    }

    @Test
    void zeroDatabaseStockRollsBackQuotaAtSavepointAndCommitsRejectionAndDeduplication() throws Exception {
        open();
        var command=command(purchases.submit(user,"mismatch",quote));
        db.update("UPDATE campaign SET available=0 WHERE campaign_id=?",campaign);
        String eventId=UUID.randomUUID().toString();
        consume(eventId,command);
        assertEquals(0,count("campaign_user_quota"));
        assertEquals(0,count("campaign_stock_flow"));
        assertEquals(0,count("campaign_reservation"));
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM consumed_event WHERE consumer_group=? AND event_id=?",
                Integer.class,CampaignConfirmation.GROUP,eventId));
        assertEquals("CAMPAIGN_SOLD_OUT",purchases.lookup(user,"mismatch").rejectionCode());
        assertEquals("CAMPAIGN_ADMISSION_UNAVAILABLE",assertThrows(ResponseStatusException.class,
                () -> purchases.submit(user+1,"stop",quote)).getReason());
        tasks.drain();
        assertEquals("PAUSED",db.queryForObject("SELECT state FROM campaign_runtime WHERE campaign_id=?",String.class,campaign));
        assertEquals("1",stock());
        assertEquals(0,available());
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM outbox_event WHERE topic=? AND biz_id=?",
                Integer.class,CREATE,command.purchaseNo()));
    }

    @Test
    void failureAfterStockChangeRollsBackTheWholeConsumptionAndBrokerRetryCanCommit() throws Exception {
        open();
        var command=command(purchases.submit(user,"retry",quote));
        var failingEvents=mock(LocalEvents.class);
        when(failingEvents.append(eq(CREATE),anyString(),anyString(),any(),isNull()))
                .thenThrow(new IllegalStateException("simulated build failure"));
        var failing=new CampaignConfirmation(db,tx,new TradeMessages(null,failingEvents,json),runtime,
                new CampaignReservations(db),tasks,budget,meters,1,200);
        String eventId=UUID.randomUUID().toString();
        assertThrows(IllegalStateException.class,() -> events.consumeOnce(CampaignConfirmation.GROUP,eventId,
                () -> failing.confirm(command,"confirm-test")));
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM consumed_event WHERE consumer_group=? AND event_id=?",
                Integer.class,CampaignConfirmation.GROUP,eventId));
        assertEquals("QUEUED",purchases.lookup(user,"retry").orderStatus());
        assertEquals(1,available());
        assertEquals(0,count("campaign_stock_flow"));
        assertEquals(0,count("campaign_user_quota"));
        consume(eventId,command);
        assertEquals(0,available());
        assertEquals(1,count("campaign_reservation"));
    }

    @Test
    void earlyCloseRequiresOrderEvidenceAndLateProjectionsDoNotUndoRepurchaseOrSale() throws Exception {
        open();
        var first=command(purchases.submit(user,"first",quote));
        consume(UUID.randomUUID().toString(),first);
        long firstReservation=id(first.reservationId());
        String firstOrder=newId();
        tx.executeWithoutResult(status -> outcomes.closed(new OrderClosed(firstOrder,first.purchaseNo(),first.reservationId())));
        assertEquals(0,available());
        tx.executeWithoutResult(status -> outcomes.observe(new ReservationEvents.Evidence(firstReservation,id(firstOrder),
                id(first.purchaseNo()),user,20L,45L,false)));
        long release=db.queryForObject("""
                SELECT task_id FROM campaign_projection_task WHERE reservation_id=? AND target='RELEASED'
                """,Long.class,firstReservation);
        assertTrue(tasks.process(release));
        assertEquals("1",stock());
        assertEquals(1,available());
        var second=command(purchases.submit(user,"second",quote));
        consume(UUID.randomUUID().toString(),second);
        long secondReservation=id(second.reservationId());
        String secondOrder=newId();
        tx.executeWithoutResult(status -> outcomes.observe(new ReservationEvents.Evidence(secondReservation,id(secondOrder),
                id(second.purchaseNo()),user,20L,45L,true)));
        long sold=db.queryForObject("""
                SELECT task_id FROM campaign_projection_task WHERE reservation_id=? AND target='SOLD'
                """,Long.class,secondReservation);
        assertTrue(tasks.process(sold));
        tasks.drain();
        assertEquals(CampaignQueueRedis.Result.OK,redis.apply(route,new CampaignQueueRedis.Projection(firstReservation,"RELEASED",id(first.purchaseNo()),user)));
        assertEquals(CampaignQueueRedis.Result.NOT_READY,redis.apply(route,new CampaignQueueRedis.Projection(secondReservation,"RELEASED",id(second.purchaseNo()),user)));
        assertEquals(second.reservationId(),template.opsForHash().get(redisKey("users"),Long.toString(user)));
        assertEquals("ALREADY_PURCHASED",assertThrows(ResponseStatusException.class,() -> purchases.submit(user,"third",quote)).getReason());
        assertEquals("0",stock());
        assertEquals(0,available());
        assertEquals(4,count("campaign_stock_flow"));
        assertEquals(java.util.List.of("RELEASED","SOLD"),db.queryForList(
                "SELECT status FROM campaign_reservation WHERE campaign_id=? ORDER BY status",String.class,campaign));
    }

    @Test
    void competingTerminalMessagesCommitOnlyOneStockTransition() throws Exception {
        open();
        var accepted=command(purchases.submit(user,"competing",quote));
        consume(UUID.randomUUID().toString(),accepted);
        long reservation=id(accepted.reservationId());
        String order=newId();
        tx.executeWithoutResult(status -> outcomes.observe(new ReservationEvents.Evidence(reservation,id(order),
                id(accepted.purchaseNo()),user,20L,45L,null)));
        var ready=new CountDownLatch(2);
        var start=new CountDownLatch(1);
        var workers=Executors.newFixedThreadPool(2);
        try {
            var sale=workers.submit(() -> {
                ready.countDown();
                assertTrue(start.await(5,TimeUnit.SECONDS));
                tx.executeWithoutResult(status -> outcomes.paid(new Paid(order,Long.toString(user),
                        accepted.reservationId(),20,accepted.purchaseNo())));
                return true;
            });
            var release=workers.submit(() -> {
                ready.countDown();
                assertTrue(start.await(5,TimeUnit.SECONDS));
                tx.executeWithoutResult(status -> outcomes.closed(new OrderClosed(order,accepted.purchaseNo(),accepted.reservationId())));
                return true;
            });
            assertTrue(ready.await(5,TimeUnit.SECONDS));
            start.countDown();
            assertTrue(sale.get(5,TimeUnit.SECONDS));
            assertTrue(release.get(5,TimeUnit.SECONDS));
            tasks.drain();
            String terminal=db.queryForObject("SELECT status FROM campaign_reservation WHERE reservation_id=?",
                    String.class,reservation);
            assertTrue(java.util.Set.of("SOLD","RELEASED").contains(terminal));
            assertEquals("SOLD".equals(terminal) ? 0 : 1,available());
            assertEquals(Integer.toString(available()),stock());
            assertEquals(2,count("campaign_stock_flow"));
            assertEquals(1,db.queryForObject("""
                    SELECT COUNT(*) FROM reservation_exception WHERE reservation_id=? AND reason='CONFLICTING_ORDER_RESULT'
                    """,Integer.class,reservation));
        } finally {
            start.countDown();
            workers.shutdownNow();
        }
    }

    @Test
    void luaGrantsTheLastUnitToOnlyOneOfOneHundredUsers() throws Exception {
        open();
        var workers = Executors.newFixedThreadPool(16);
        try {
            var results = new java.util.ArrayList<java.util.concurrent.Future<CampaignQueueRedis.Result>>();
            for (int attempt=1;attempt<=100;attempt++) {
                var key = new PurchaseReplay.Key(1000+attempt,"last-unit");
                results.add(workers.submit(() -> redis.reserve(route,key,new byte[32],
                        new CampaignQueueRedis.Hold(newId(),newId()),quote)));
            }
            int granted = 0;
            for (var result : results) {
                var outcome = result.get(5,TimeUnit.SECONDS);
                if (outcome==CampaignQueueRedis.Result.CREATED) granted++;
                else assertEquals(CampaignQueueRedis.Result.SOLD_OUT,outcome);
            }
            assertEquals(1,granted);
            assertEquals("0",stock());
            assertEquals(1,available());
        } finally {
            workers.shutdownNow();
        }
    }

    @Test
    void acceptanceIsDurableAtSoldOutAndExpiryReleasesWithoutCreatingAnOrder() throws Exception {
        open();
        var receipt = purchases.submit(user,"queue",quote);
        assertEquals("0",stock());
        assertEquals(1,available());
        assertEquals("QUEUED",purchases.lookup(user,"queue").orderStatus());
        var history = new PurchaseHistoryController(db,orders,new CampaignDbBudget(meters,5,1,1,100),"test");
        assertEquals("QUEUED",history.list(user,null,20,null).getBody().items().get(0).orderStatus());
        assertEquals(receipt,purchases.submit(user,"queue",quote));
        var changed = new PurchaseController.Purchase("SECKILL",quote.packageId(),quote.campaignId(),1L,46L);
        assertEquals("IDEMPOTENCY_CONFLICT",assertThrows(ResponseStatusException.class,
                () -> purchases.submit(user,"queue",changed)).getReason());
        assertEquals("CAMPAIGN_SOLD_OUT",assertThrows(ResponseStatusException.class,
                () -> purchases.submit(user+1,"sold-out",quote)).getReason());
        assertEquals(java.util.List.of(CAMPAIGN_CONFIRM),db.queryForList(
                "SELECT topic FROM outbox_event WHERE biz_id=?",String.class,receipt.purchaseNo()));
        String eventId = db.queryForObject("SELECT event_id FROM outbox_event WHERE biz_id=?",String.class,receipt.purchaseNo());
        db.update("UPDATE outbox_event SET state='SENT',attempts=1 WHERE event_id=?",eventId);
        db.update("UPDATE campaign_intent SET next_check_at=UTC_TIMESTAMP(3) WHERE purchase_no=?",id(receipt.purchaseNo()));
        maintenance.scan();
        assertEquals("PENDING",db.queryForObject("SELECT state FROM outbox_event WHERE event_id=?",String.class,eventId));
        assertEquals(1,db.queryForObject("SELECT attempts FROM outbox_event WHERE event_id=?",Integer.class,eventId));
        db.update("""
                UPDATE campaign_intent SET accepted_at=UTC_TIMESTAMP(3)-INTERVAL 40 SECOND,
                       confirm_by=UTC_TIMESTAMP(3)-INTERVAL 10 SECOND,next_check_at=UTC_TIMESTAMP(3)
                 WHERE purchase_no=?
                """,id(receipt.purchaseNo()));
        maintenance.scan();
        maintenance.scan();
        tasks.drain();
        var expired = purchases.lookup(user,"queue");
        assertEquals("REJECTED",expired.orderStatus());
        assertEquals("QUEUE_EXPIRED",expired.rejectionCode());
        consume(UUID.randomUUID().toString(),command(receipt));
        assertEquals(0,count("campaign_reservation"));
        assertEquals("QUEUE_EXPIRED",history.list(user,null,20,null).getBody().items().get(0).rejectionCode());
        assertNull(expired.orderNo());
        assertEquals("1",stock());
        assertEquals(1,available());
        verifyNoInteractions(orders,mysqlAdmission);
        var retry = purchases.submit(user,"new-key",quote);
        assertNotEquals(receipt.purchaseNo(),retry.purchaseNo());
        assertEquals("0",stock());
    }

    @Test
    void guardSerializesAnOrphanWithAnUncommittedDatabaseDecision() throws Exception {
        open();
        var temporary = new CampaignQueueRedis.Hold(newId(),newId());
        var key = new PurchaseReplay.Key(user,"orphan");
        assertEquals(CampaignQueueRedis.Result.CREATED,redis.reserve(route,key,new byte[32],temporary,quote));
        assertEquals("PURCHASE_RESULT_UNKNOWN",assertThrows(ResponseStatusException.class,
                () -> purchases.submit(user,"orphan",quote)).getReason());
        assertEquals("0",stock());
        long reservation = id(temporary.reservation());
        var locked = new CountDownLatch(1);
        var allowRollback = new CountDownLatch(1);
        var workers = Executors.newFixedThreadPool(2);
        try {
            var rollback = workers.submit(() -> tx.executeWithoutResult(status -> {
                runtime.share(campaign);
                db.update("""
                        INSERT INTO campaign_hold_guard(reservation_id,campaign_id,epoch,decision) VALUES (?,?,?,'COMMITTED')
                        """,reservation,campaign,route.epoch());
                locked.countDown();
                try {
                    assertTrue(allowRollback.await(5,TimeUnit.SECONDS));
                } catch (InterruptedException interrupted) {
                    throw new AssertionError(interrupted);
                }
                status.setRollbackOnly();
            }));
            assertTrue(locked.await(5,TimeUnit.SECONDS));
            var recovering = workers.submit(() -> tasks.recover(route,reservation));
            assertThrows(java.util.concurrent.TimeoutException.class,() -> recovering.get(200,TimeUnit.MILLISECONDS));
            assertEquals("0",stock());
            allowRollback.countDown();
            rollback.get(5,TimeUnit.SECONDS);
            recovering.get(5,TimeUnit.SECONDS);
            tasks.recover(route,reservation);
            assertEquals("1",stock());
            assertEquals("ABORTED",db.queryForObject("SELECT decision FROM campaign_hold_guard WHERE reservation_id=?",
                    String.class,reservation));
            assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM campaign_projection_task WHERE reservation_id=?",Integer.class,reservation));
            assertThrows(org.springframework.dao.DuplicateKeyException.class,() -> db.update("""
                    INSERT INTO campaign_hold_guard(reservation_id,campaign_id,epoch,decision) VALUES (?,?,?,'COMMITTED')
                    """,reservation,campaign,route.epoch()));
            var accepted = purchases.submit(user,"orphan",quote);
            assertEquals("0",stock());
            assertEquals(CampaignQueueRedis.Result.OK,redis.apply(route,new CampaignQueueRedis.Projection(reservation,"RELEASED",null,null)));
            assertEquals("0",stock());
            assertEquals("QUEUED",purchases.lookup(user,accepted.requestId()).orderStatus());
        } finally {
            allowRollback.countDown();
            workers.shutdownNow();
        }
    }

    @Test
    void corruptStockPausesNewAdmissionAndPrimaryStillReplaysTheOriginal() throws Exception {
        open();
        var receipt = purchases.submit(user,"queue",quote);
        template.opsForValue().set(redisKey("stock"),"broken");
        assertEquals("CAMPAIGN_ADMISSION_UNAVAILABLE",assertThrows(ResponseStatusException.class,
                () -> purchases.submit(user+1,"unavailable",quote)).getReason());
        assertEquals("PAUSED",runtime.read(campaign).state());
        assertEquals(receipt,purchases.submit(user,"queue",quote));
        assertEquals("QUEUED",purchases.lookup(user,"queue").orderStatus());
        verifyNoInteractions(mysqlAdmission);
    }

    @Test
    void pendingSweepFindsAnOrphanAndRecoversIt() throws Exception {
        open();
        var temporary = new CampaignQueueRedis.Hold(newId(),newId());
        assertEquals(CampaignQueueRedis.Result.CREATED,redis.reserve(route,new PurchaseReplay.Key(user,"orphan"),
                new byte[32],temporary,quote));
        template.opsForZSet().add(redisKey("pending"),temporary.reservation(),0);
        maintenance.scan();
        assertEquals("1",stock());
        assertEquals("ABORTED",db.queryForObject("SELECT decision FROM campaign_hold_guard WHERE reservation_id=?",
                String.class,id(temporary.reservation())));
        assertNull(template.opsForZSet().score(redisKey("pending"),temporary.reservation()));
        assertEquals(1,available());
    }

    @Test
    void repricingAfterWarmupRollsBackTheGuardAndImmediatelyReleasesTheHold() throws Exception {
        open();
        db.update("UPDATE campaign SET price_fen=46 WHERE campaign_id=?",campaign);
        assertEquals("PRICE_CHANGED",assertThrows(ResponseStatusException.class,() -> purchases.submit(user,"stale",quote)).getReason());
        assertEquals("1",stock());
        assertEquals(1,db.queryForObject("""
                SELECT COUNT(*) FROM campaign_hold_guard WHERE campaign_id=? AND decision='ABORTED'
                """,Integer.class,campaign));
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM campaign_intent WHERE campaign_id=?",Integer.class,campaign));
    }

    @Test
    void patch02_redisFootprintMonitoringFailureDoesNotPauseOpenCampaignAndRetainsPriorGauges() throws Exception {
        open();
        purchases.submit(user,"monitor-isolation",quote);

        // 1. Initial independent pipelined monitoring sample succeeds and populates gauges + update timestamp.
        maintenance.sampleRedisFootprints();
        double initialHolds = meters.get("ai.campaign.redis.holds.max").gauge().value();
        double initialUpdatedAt = meters.get("ai.campaign.redis.footprint.updated.epoch.seconds").gauge().value();
        assertTrue(initialHolds >= 1.0, "Expected at least 1 observed hold, got " + initialHolds);
        assertTrue(initialUpdatedAt > 0.0, "Expected non-zero footprint updated timestamp");
        assertEquals(1.0, meters.get("ai.campaign.redis.footprint.sample").tag("outcome", "ok").counter().count());

        // 2. Simulate Redis failure ONLY during monitoring sampling while health/due remain healthy.
        var spyRedis = spy(redis);
        doThrow(new org.springframework.dao.DataAccessResourceFailureException("Simulated monitoring pipeline timeout"))
                .when(spyRedis).sampleFootprints(anyList());
        var isolatedMaint = new CampaignQueueMaintenance(db,tx,json,runtime,spyRedis,tasks,budget,64,8);

        isolatedMaint.findOrphans();
        isolatedMaint.sampleRedisFootprints();

        // Campaign MUST remain OPEN (monitoring failure never pauses business!), gauges & timestamp MUST be retained!
        assertEquals("OPEN", runtime.read(campaign).state(), "Monitoring failure must NEVER pause an OPEN campaign");
        assertEquals(initialHolds, meters.get("ai.campaign.redis.holds.max").gauge().value(),
                "Sampling failure must retain previous gauge value");
        assertEquals(initialUpdatedAt, meters.get("ai.campaign.redis.footprint.updated.epoch.seconds").gauge().value(),
                "Sampling failure must retain previous update timestamp");
        assertEquals(1.0, meters.get("ai.campaign.redis.footprint.sample").tag("outcome", "error").counter().count());
    }
}
