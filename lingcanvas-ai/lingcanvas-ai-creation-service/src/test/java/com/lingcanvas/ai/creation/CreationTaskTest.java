package com.lingcanvas.ai.creation;

import com.lingcanvas.ai.outbox.LocalEvents;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.BooleanNode;
import com.lingcanvas.ai.creation.api.ApiException;
import com.lingcanvas.ai.creation.ops.OpsRoles;
import java.io.IOException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.dao.DataAccessException;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import static com.lingcanvas.ai.trade.Trade.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@EnabledIfEnvironmentVariable(named = "AI_CREATION_TEST_PORT", matches = "[0-9]+")
class CreationTaskTest {
    private final DriverManagerDataSource source = new DriverManagerDataSource(
            "jdbc:mysql://127.0.0.1:" + System.getenv("AI_CREATION_TEST_PORT") + "/ai_creation_db?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&allowPublicKeyRetrieval=true&useSSL=false",
            "task_test", System.getenv("AI_CREATION_TEST_PASSWORD"));
    private final TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(source));
    private final JdbcTemplate db = new JdbcTemplate(source);
    private final LocalEvents events = mock(LocalEvents.class);
    private final PrivateAssetStore store = mock(PrivateAssetStore.class);
    private final TaskCredits credits = new TaskCredits(db);
    private final long user = id(newId());
    private WanClient offline(String workspace, long trialUser) {
        var http = new okhttp3.OkHttpClient.Builder().addInterceptor(chain -> {
            throw new AssertionError("Unexpected external call");
        });
        return spy(new WanClient(new ObjectMapper(),http,workspace,"fixture",trialUser,2,28));
    }
    private final WanClient wan = offline("test",user);
    private final CreationTaskController tasks = taskController(wan);
    private CreationTaskController taskController(WanClient client) {
        var quotes = new CreationQuotes(db, client);
        var admission = new CreationAdmission(db, tx, events, credits, client, new ObjectMapper(), 512, 3, 5, true, false);
        return new CreationTaskController(db, tx, credits, quotes, admission);
    }
    private final String model = newId();
    private final CreationTaskController.TaskInput input = new CreationTaskController.TaskInput(model, 1, "sunset", null, null);

    private final CostBudget budget = new CostBudget(db, 280000, 280000, 2);
    private final WanConcurrency fixedConcurrency = new WanConcurrency(db,false,8,30);
    private final TaskQueue queue = new TaskQueue(db, tx, credits, budget, fixedConcurrency, 300, wan, true,64);
    private final DemoImageGenerator renderer = spy(new DemoImageGenerator());
    @org.junit.jupiter.api.io.TempDir java.nio.file.Path journal;
    private TaskDispatcher dispatcher;
    private WanAttempts attempts;
    private WanReceipts receipts;

    @BeforeEach
    void start() {
        receipts = new WanReceipts(db,tx,journal.toString());
        attempts = new WanAttempts(queue,wan,db,tx,receipts,budget,86400);
        dispatcher = new TaskDispatcher(queue, renderer, store, attempts, 1);
    }

    @AfterEach
    void cleanup() throws Exception {
        dispatcher.stop();
        // Dedicated task_test database, created and discarded by With-CreationTestDb.ps1.
        for (String table : new String[]{"live_user_slot","wan_submission","wan_receipt","wan_review","model_cost_ledger","budget_daily","route_decision","task_delivery","asset","task_attempt","credit_ledger","creation_task","credit_account","creation_dispatch_user","model_dispatch_user"}) {
            db.update("DELETE FROM " + table);
        }
        db.update("UPDATE creation_dispatch_clock SET virtual_position=0 WHERE provider_id=401");
        db.update("UPDATE model_dispatch_control SET paused=FALSE,dispatch_scope='PROVIDER' WHERE control_id=1");
        db.update("UPDATE model_dispatch_clock SET virtual_position=0,scan_position=NULL,scan_ready_at=NULL,scan_user_id=NULL");
        db.update("DELETE FROM model_dispatch_clock WHERE model_id=?",id(model));
        db.update("UPDATE wan_trial SET accepted=0,estimated_fen=0");
        db.update("UPDATE ai_provider SET concurrency_limit=2,status='ACTIVE' WHERE provider_id=401");
        db.update("UPDATE provider_slot SET status='FREE',task_id=NULL,attempt_id=NULL,occupied_at=NULL,isolated_until=NULL WHERE provider_id IN (401,402)");
        db.update("DELETE FROM provider_slot WHERE provider_id=402 AND slot_no>1");
        db.update("UPDATE wan_concurrency SET current_limit=1,success_count=0,throttle_epoch=0,cooldown_until=NULL");
        db.update("UPDATE ai_provider SET concurrency_limit=1,status='ACTIVE' WHERE provider_id=402");
        db.update("UPDATE ai_provider SET ops_version=0 WHERE provider_id IN (401,402)");
        db.update("""
                UPDATE provider_runtime SET breaker_state='CLOSED',breaker_epoch=0,failure_count=0,
                       open_until=NULL,probe_attempt_id=NULL,probe_lease_until=NULL WHERE provider_id IN (401,402)
                """);
        db.update("UPDATE provider_runtime SET estimated_micros=0 WHERE provider_id=401");
        db.update("DELETE FROM ops_audit WHERE actor_id=?",user);
        db.update("DELETE FROM ops_command WHERE actor_id=?",user);
        db.update("DELETE FROM ops_role WHERE user_id=?",user);
        db.update("DELETE FROM ai_model_route WHERE model_id=?", id(model));
        db.update("DELETE FROM provider_slot WHERE provider_id=403");
        db.update("DELETE FROM provider_runtime WHERE provider_id=403");
        db.update("DELETE FROM ai_provider WHERE provider_id=403");
        db.update("DELETE FROM ai_model_pricing WHERE model_id=?", id(model));
        db.update("DELETE FROM ai_model WHERE model_id=?", id(model));
    }

    @BeforeEach
    void seed() {
        db.update("INSERT INTO credit_account(user_id,available,granted) VALUES (?,10,10)", user);
        db.update("INSERT INTO ai_model(model_id,name,status,current_pricing_version) VALUES (?,'test','ACTIVE',1)", id(model));
        db.update("INSERT INTO ai_model_pricing(model_id,pricing_version,cost_credits,effective_at) VALUES (?,1,1,UTC_TIMESTAMP(3))", id(model));
        db.update("INSERT INTO ai_model_route(model_id,provider_id,upstream_model,priority,status) VALUES (?,401,'demo-illustration-v1',1,'ACTIVE')", id(model));
    }

    private void checkBalance(long available, long frozen) {
        var balance = db.queryForMap("SELECT available,frozen,consumed FROM credit_account WHERE user_id=?", user);
        assertEquals(available, balance.get("available"));
        assertEquals(frozen, balance.get("frozen"));
        assertEquals(0L, balance.get("consumed"));
    }

    private long createFairUser(int credits) {
        long owner=id(newId());
        db.update("INSERT INTO credit_account(user_id,available,granted) VALUES (?,?,?)",owner,credits,credits);
        return owner;
    }

    private OpsChannels opsChannels(boolean enabled) {
        var roles=new OpsRoles(db);
        return new OpsChannels(db,new OpsWrites(db,tx,new ObjectMapper(),roles,enabled),roles,fixedConcurrency,wan,budget);
    }

    @Test
    void privilegedPricePublishSerializesWithAdmissionAndKeepsTheOldFreeze() throws Exception {
        db.update("INSERT INTO ops_role(user_id,role) VALUES (?,'VIEWER')",user);
        OpsChannels ops=opsChannels(true);
        var price=new OpsChannels.PriceInput(1L,"调整模型测试报价",3L);
        assertEquals("OPS_FORBIDDEN",assertThrows(ApiException.class,() -> ops.price(user,id(model),"price-1",price)).code());
        db.update("INSERT INTO ops_role(user_id,role) VALUES (?,'OPERATOR')",user);
        var frozen=new CountDownLatch(1);
        var commit=new CountDownLatch(1);
        var writer=new CountDownLatch(1);
        ExecutorService threads=Executors.newFixedThreadPool(2);
        try {
            var accepted=threads.submit(() -> tx.execute(status -> {
                var task=tasks.submit(user,"before-price",input);
                frozen.countDown();
                await(commit);
                return task;
            }));
            await(frozen);
            var updated=threads.submit(() -> {
                writer.countDown();
                return ops.price(user,id(model),"price-1",price);
            });
            await(writer);
            assertThrows(TimeoutException.class,() -> updated.get(250,TimeUnit.MILLISECONDS));
            commit.countDown();
            var old=accepted.get(10,TimeUnit.SECONDS);
            var result=updated.get(10,TimeUnit.SECONDS);
            assertEquals(2,result.version());
            assertEquals(1L,old.costCredits());
            assertEquals(old.taskId(),tasks.submit(user,"before-price",input).taskId());
            assertEquals("PRICE_CHANGED",assertThrows(ResponseStatusException.class,
                    () -> tasks.submit(user,"new-stale-price",input)).getReason());
            assertEquals(3,tasks.quote(user,model).costCredits());
            assertEquals(1L,db.queryForObject("SELECT cost_credits FROM ai_model_pricing WHERE model_id=? AND pricing_version=1",Long.class,id(model)));
            assertEquals(result,opsChannels(false).price(user,id(model),"price-1",price));
            assertEquals("VERSION_CONFLICT",assertThrows(ApiException.class,() -> ops.price(user,id(model),"stale",price)).code());
            assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM ops_audit WHERE actor_id=? AND action='MODEL_PRICE'",Integer.class,user));
            checkBalance(9,1);
        } finally {
            commit.countDown();
            threads.shutdownNow();
            assertTrue(threads.awaitTermination(15,TimeUnit.SECONDS));
        }
    }

    @Test
    void lowerLimitAndPauseDoNotReclaimExistingSlots() {
        db.update("INSERT INTO ops_role(user_id,role) VALUES (?,'OPERATOR')",user);
        var ops=opsChannels(true);
        var first=submitReady(tasks,user,"existing-a",input);
        var second=submitReady(tasks,user,"existing-b",input);
        var waiting=submitReady(tasks,user,"waiting",input);
        db.update("UPDATE creation_task SET next_run_at='2000-01-02' WHERE task_id=?",id(waiting.taskId()));
        var a=queue.next();
        var b=queue.next();
        assertNotNull(a);
        assertNotNull(b);
        assertEquals("INVALID_CHANNEL_LIMIT",assertThrows(ApiException.class,() -> ops.configure(user,401,"above-slots",
                new OpsChannels.ChannelInput(0L,"超过槽位数量",BooleanNode.TRUE,3))).code());
        assertEquals(1,ops.configure(user,401,"lower",new OpsChannels.ChannelInput(0L,"降低并发上限",BooleanNode.TRUE,1)).version());
        var local=ops.list().items().get(0);
        assertEquals(1,local.currentLimit());
        assertEquals(2,local.occupied());
        assertNull(queue.next());
        queue.failClaim(a,"SUBMITTING",TaskFailure.GENERATION_FAILED);
        assertNull(queue.next());
        var paused=ops.configure(user,401,"pause",new OpsChannels.ChannelInput(1L,"暂停新任务领取",BooleanNode.FALSE,1));
        assertEquals("PAUSED",paused.status());
        assertEquals(0,ops.list().items().get(0).currentLimit());
        assertEquals(1,occupied());
        queue.failClaim(b,"SUBMITTING",TaskFailure.GENERATION_FAILED);
        assertNull(queue.next());
        assertEquals("QUEUED",tasks.task(user,waiting.taskId()).status());
        assertEquals("FAILED",tasks.task(user,first.taskId()).status());
        assertEquals("FAILED",tasks.task(user,second.taskId()).status());
        ops.configure(user,401,"resume",new OpsChannels.ChannelInput(2L,"恢复渠道领取",BooleanNode.TRUE,1));
        assertEquals(id(waiting.taskId()),queue.next().task());
    }

    private static void await(CountDownLatch latch) {
        try { assertTrue(latch.await(10,TimeUnit.SECONDS),"Timed out waiting for fixture"); }
        catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }

    @Test
    void shadowSuggestionWritesOneDecisionAndRecoveryDoesNotAdvanceFairness() throws Exception {
        var task=submitReady(tasks,user,"shadow-local",input);
        db.update("INSERT INTO ai_provider(provider_id,name,status,concurrency_limit) VALUES (403,'shadow demo','ACTIVE',1)");
        db.update("INSERT INTO provider_runtime(provider_id,baseline_ms,estimated_micros) VALUES (403,6000,3)");
        db.update("INSERT INTO provider_slot(provider_id,slot_no) VALUES (403,1)");
        db.update("INSERT INTO ai_model_route(model_id,provider_id,upstream_model,priority,status) VALUES (?,403,'demo-illustration-v1',2,'ACTIVE')",id(model));
        db.update("UPDATE provider_runtime SET estimated_micros=8 WHERE provider_id=401");
        try {
            var routing=new ProviderRouting(db,source,new ObjectMapper(),fixedConcurrency,wan,"SHADOW","ECONOMY");
            var worker=new TaskQueue(db,tx,credits,budget,fixedConcurrency,300,wan,true,64,
                    new DispatchScope(db,"PROVIDER"),new ModelDispatch(db),routing);
            var claim=worker.next();
            assertEquals(id(task.taskId()),claim.task());
            assertEquals(401,claim.provider());
            assertEquals(403L,db.queryForObject("SELECT shadow_provider FROM route_decision WHERE attempt_id=?",Long.class,claim.attempt()));
            assertEquals("FREE",db.queryForObject("SELECT status FROM provider_slot WHERE provider_id=403",String.class));
            long progress=db.queryForObject("SELECT next_position FROM creation_dispatch_user WHERE provider_id=401 AND user_id=?",Long.class,user);
            expireLease(task.taskId());
            var recovery=worker.next();
            assertEquals(claim.attempt(),recovery.attempt());
            assertTrue(recovery.version()>claim.version());
            assertEquals(progress,db.queryForObject("SELECT next_position FROM creation_dispatch_user WHERE provider_id=401 AND user_id=?",Long.class,user));
            assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM route_decision WHERE task_id=?",Integer.class,claim.task()));
            assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM task_attempt WHERE task_id=?",Integer.class,claim.task()));
            checkBalance(9,1);
        } finally {
            db.update("UPDATE provider_runtime SET estimated_micros=0 WHERE provider_id=401");
        }
    }

    @Test
    void activeModelRoutingSwitchesOnceAndSettlesTheOriginalTask() throws Exception {
        addAlternateDemoRoute();
        db.update("UPDATE provider_runtime SET estimated_micros=8 WHERE provider_id=401");
        try {
            var worker=activeQueue("ECONOMY","403",2);
            var task=queueActiveTask(user,"active-alternate",false);
            doThrow(new IllegalStateException("Simulated channel fault")).when(renderer).render(403,"sunset");
            var active=new TaskDispatcher(worker,renderer,store,attempts,1);
            try {
                assertTrue(active.dispatchNext());
                assertEquals("QUEUED",tasks.task(user,Long.toString(task)).status());
                checkBalance(9,1);
                assertTrue(active.dispatchNext());
                assertFalse(active.dispatchNext());
            } finally {
                active.stop();
            }
            assertEquals("SUCCEEDED",tasks.task(user,Long.toString(task)).status());
            assertEquals(java.util.List.of(403L,401L),db.queryForList("""
                    SELECT chosen_provider FROM route_decision d JOIN task_attempt a USING(attempt_id)
                     WHERE a.task_id=? AND d.reason_code='ACTIVE_ROUTE' ORDER BY a.attempt_no
                    """,Long.class,task));
            assertEquals(java.util.List.of("CONSUME","FREEZE"),db.queryForList(
                    "SELECT action FROM credit_ledger WHERE biz_id=? ORDER BY action",String.class,task));
            verify(renderer,times(1)).render(403,"sunset");
            verify(renderer,times(1)).render(401,"sunset");
            assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM model_cost_ledger",Integer.class));
        } finally {
            db.update("UPDATE provider_runtime SET estimated_micros=0 WHERE provider_id=401");
        }
    }

    @Test
    void breakerOpensAfterFiveFaultsAndPermitsOnlyOneProbeAcrossWorkers() {
        addAlternateDemoRoute();
        var primary=activeQueue("FAST","",2);
        for (int n=0;n<5;n++) {
            queueActiveTask(user,"breaker-fault-"+n,false);
            primary.generationFailed(java.util.Objects.requireNonNull(primary.next()));
        }
        assertEquals("OPEN:5",breakerState(401));
        var alternate=activeQueue("FAST","403",2);
        queueActiveTask(user,"open-primary",false);
        assertEquals(403,alternate.next().provider());
        db.update("UPDATE provider_runtime SET open_until='2000-01-01' WHERE provider_id=401");
        long probeTask=queueActiveTask(user,"half-open-probe",false);
        var probe=alternate.next();
        assertEquals(probeTask,probe.task());
        assertEquals(401,probe.provider());
        assertEquals("HALF_OPEN:5",breakerState(401));
        var peer=activeQueue("FAST","403",2);
        queueActiveTask(createFairUser(1),"probe-occupied",false);
        assertNull(peer.next());
        assertTrue(alternate.stage(probe,new byte[]{1},TaskDispatcher.sha256(new byte[]{1})));
        assertEquals("CLOSED:0",breakerState(401));
        assertEquals(401,peer.next().provider());
    }

    @Test
    void modelPersonalLimitLetsOtherUsersProgressAndFixedModeRecoversOriginalAttempt() {
        addAlternateDemoRoute();
        db.update("UPDATE provider_runtime SET estimated_micros=8 WHERE provider_id=401");
        var active=activeQueue("ECONOMY","403",1);
        long other=createFairUser(2);
        long first=queueActiveTask(user,"cap-one",true);
        queueActiveTask(user,"cap-two",false);
        long otherTask=queueActiveTask(other,"cap-other",false);
        var alternate=active.next();
        assertEquals(first,alternate.task());
        assertEquals(403,alternate.provider());
        var claimed=active.next();
        assertEquals(otherTask,claimed.task());
        assertEquals(401,claimed.provider());
        assertNull(active.next());
        long progress=db.queryForObject("SELECT next_position FROM model_dispatch_user WHERE model_id=? AND user_id=?",
                Long.class,id(model),user);
        var fixed=new TaskQueue(db,tx,credits,budget,fixedConcurrency,300,wan,true,1,
                new DispatchScope(db,"MODEL"),new ModelDispatch(db),
                new ProviderRouting(db,source,new ObjectMapper(),fixedConcurrency,wan,"FIXED","AUTO"));
        expireLease(Long.toString(first));
        var recovered=fixed.next();
        assertEquals(alternate.attempt(),recovered.attempt());
        assertEquals(403,recovered.provider());
        assertEquals(progress,db.queryForObject("SELECT next_position FROM model_dispatch_user WHERE model_id=? AND user_id=?",
                Long.class,id(model),user));
        assertTrue(fixed.stage(recovered,new byte[]{1},TaskDispatcher.sha256(new byte[]{1})));
        assertEquals(401,fixed.next().provider());
    }

    @Test
    void staleBreakerEpochDoesNotDiscardWanThrottleFeedback() throws Exception {
        var pending=submitReady(tasks,user,"active-throttle",remote);
        var scope=new DispatchScope(db,"MODEL");
        db.update("UPDATE model_dispatch_control SET dispatch_scope='MODEL' WHERE control_id=1");
        var adaptive=new WanConcurrency(db,true,8,30);
        var routing=new ProviderRouting(db,source,new ObjectMapper(),adaptive,wan,"ACTIVE","AUTO","AUTO","",scope);
        var worker=new TaskQueue(db,tx,credits,budget,adaptive,300,wan,true,2,scope,new ModelDispatch(db),routing);
        var claim=worker.next();
        assertEquals(402,claim.provider());
        doAnswer(invocation -> {
            db.update("""
                    UPDATE provider_runtime SET breaker_state='OPEN',breaker_epoch=1,failure_count=5,
                           open_until=UTC_TIMESTAMP(3)+INTERVAL 60 SECOND WHERE provider_id=402
                    """);
            return new WanClient.Receipt(null,null,true,false,10);
        }).when(wan).submit(anyString(),any());
        new WanAttempts(worker,wan,db,tx,receipts,budget,86400).submit(claim);
        assertEquals("OPEN:5",breakerState(402));
        assertEquals(1L,db.queryForObject("SELECT throttle_epoch FROM wan_concurrency WHERE provider_id=402",Long.class));
        assertEquals("QUEUED",tasks.task(user,pending.taskId()).status());
        assertEquals("RATE_LIMITED",costStatus());
        assertEquals("FREE",slotState());
        checkBalance(0,10);
    }

    @Test
    void chosenPolicyControlsNewClaimsAndReplaySurvivesCapabilityChange() {
        addAlternateDemoRoute();
        db.update("UPDATE provider_runtime SET estimated_micros=8 WHERE provider_id=401");
        db.update("UPDATE model_dispatch_control SET dispatch_scope='MODEL' WHERE control_id=1");
        var scope=new DispatchScope(db,"MODEL");
        var routing=new ProviderRouting(db,source,new ObjectMapper(),fixedConcurrency,wan,"ACTIVE","AUTO","FAST","403",scope);
        var quotes=new CreationQuotes(db,wan,routing);
        var admission=new CreationAdmission(db,tx,events,credits,wan,new ObjectMapper(),512,3,5,true,false,scope);
        var controller=new CreationTaskController(db,tx,credits,quotes,admission);
        var worker=new TaskQueue(db,tx,credits,budget,fixedConcurrency,300,wan,true,2,scope,new ModelDispatch(db),routing);
        var cap=quotes.requiredAccess(user,model,false).capabilities();
        assertEquals(java.util.List.of(RoutingPolicy.FIXED,RoutingPolicy.AUTO,RoutingPolicy.FAST,RoutingPolicy.ECONOMY),
                cap.strategies());
        assertTrue(quotes.access(createFairUser(1),"302",false).isEmpty());
        var economy=new CreationTaskController.TaskInput(model,1,"sunset",null,null,null,null,null,
                "ECONOMY",cap.capabilityVersion());
        var fast=new CreationTaskController.TaskInput(model,1,"sunset",null,null,null,null,null,
                "FAST",cap.capabilityVersion());
        var accepted=submitReady(controller,user,"prefer-economy",economy);
        assertEquals("ECONOMY:"+cap.capabilityVersion(),db.queryForObject("""
                SELECT CONCAT(routing_policy,':',capability_version) FROM creation_task WHERE task_id=?
                """,String.class,id(accepted.taskId())));
        assertEquals(409,assertThrows(ResponseStatusException.class,
                () -> controller.submit(user,"prefer-economy",fast)).getStatusCode().value());
        var chosen=worker.next();
        assertEquals(403,chosen.provider());
        assertEquals("ECONOMY",db.queryForObject("SELECT policy FROM route_decision WHERE attempt_id=?",String.class,chosen.attempt()));
        worker.failClaim(chosen,"SUBMITTING",TaskFailure.GENERATION_FAILED);
        var fixed=submitReady(controller,user,"legacy-fixed",input);
        var legacy=worker.next();
        assertEquals(id(fixed.taskId()),legacy.task());
        assertEquals(401,legacy.provider());
        assertEquals("FIXED",db.queryForObject("SELECT policy FROM route_decision WHERE attempt_id=?",String.class,legacy.attempt()));
        db.update("UPDATE ai_model_route SET status='DISABLED' WHERE model_id=? AND provider_id=403",id(model));
        assertEquals(accepted.taskId(),controller.submit(user,"prefer-economy",economy).taskId());
        assertEquals("CAPABILITY_CHANGED",assertThrows(ApiException.class,
                () -> controller.submit(user,"fresh-stale-capability",fast)).code());
        assertEquals(2,db.queryForObject("SELECT COUNT(*) FROM credit_ledger WHERE action='FREEZE'",Integer.class));
        db.update("UPDATE ai_model_route SET status='ACTIVE' WHERE model_id=? AND provider_id=403",id(model));
        db.update("UPDATE ai_provider SET status='PAUSED' WHERE provider_id=401");
        var backup=quotes.requiredAccess(user,model,false).capabilities();
        assertEquals(java.util.List.of(RoutingPolicy.AUTO),backup.strategies());
        assertEquals(404,assertThrows(ResponseStatusException.class,
                () -> controller.submit(user,"legacy-while-paused",input)).getStatusCode().value());
        var backupInput=new CreationTaskController.TaskInput(model,1,"sunset",null,null,null,null,null,
                "AUTO",backup.capabilityVersion());
        var acceptedBackup=submitReady(controller,user,"backup-only",backupInput);
        var backupClaim=worker.next();
        assertEquals(id(acceptedBackup.taskId()),backupClaim.task());
        assertEquals(403,backupClaim.provider());
        assertEquals(3,db.queryForObject("SELECT COUNT(*) FROM credit_ledger WHERE action='FREEZE'",Integer.class));
    }

    private void addAlternateDemoRoute() {
        db.update("INSERT INTO ai_provider(provider_id,name,status,concurrency_limit) VALUES (403,'alternate demo','ACTIVE',1)");
        db.update("INSERT INTO provider_runtime(provider_id,baseline_ms,estimated_micros) VALUES (403,6000,3)");
        db.update("INSERT INTO provider_slot(provider_id,slot_no) VALUES (403,1)");
        db.update("INSERT INTO ai_model_route(model_id,provider_id,upstream_model,priority,status) VALUES (?,403,'demo-illustration-v1',2,'ACTIVE')",id(model));
    }

    private TaskQueue activeQueue(String policy,String alternateProviders,int userLimit) {
        db.update("UPDATE model_dispatch_control SET dispatch_scope='MODEL' WHERE control_id=1");
        var scope=new DispatchScope(db,"MODEL");
        var routing=new ProviderRouting(db,source,new ObjectMapper(),fixedConcurrency,wan,"ACTIVE","AUTO",policy,alternateProviders,scope);
        return new TaskQueue(db,tx,credits,budget,fixedConcurrency,300,wan,true,userLimit,scope,new ModelDispatch(db),routing);
    }

    private long queueActiveTask(long owner,String key,boolean earlier) {
        var admission=new CreationAdmission(db,tx,events,credits,wan,new ObjectMapper(),512,3,5,true,false,
                new DispatchScope(db,"MODEL"));
        var controller=new CreationTaskController(db,tx,credits,new CreationQuotes(db,wan),admission);
        long task=id(controller.submit(owner,key,input).taskId());
        // Existing V6.7 rows predate per-task policy and retain the server policy.
        db.update("UPDATE creation_task SET next_run_at=?,routing_policy=NULL,capability_version=NULL WHERE task_id=?",
                earlier ? "2000-01-01" : "2000-01-02",task);
        return task;
    }

    private String breakerState(long provider) {
        return db.queryForObject("SELECT CONCAT(breaker_state,':',failure_count) FROM provider_runtime WHERE provider_id=?",
                String.class,provider);
    }

    @Test
    void scopeGateAllowsRecoveryAndPreservesFreezeWhileDispatchMovesToModel() {
        var first=submitReady(tasks,user,"old-claimed",input);
        var old=queue.next();
        assertEquals(id(first.taskId()),old.task());
        long next=queueFairTask(user,"old-queued",false);
        db.update("UPDATE model_dispatch_control SET paused=TRUE WHERE control_id=1");
        assertEquals(first.taskId(),tasks.submit(user,"old-claimed",input).taskId());
        assertEquals("DISPATCH_PAUSED",assertThrows(ApiException.class,() -> tasks.submit(user,"paused",input)).code());
        assertNull(queue.next());
        expireLease(first.taskId());
        assertEquals(old.attempt(),queue.next().attempt());

        long oldPosition=db.queryForObject("SELECT virtual_position FROM creation_dispatch_clock WHERE provider_id=401",Long.class);
        db.update("INSERT INTO model_dispatch_clock(model_id,virtual_position) VALUES (?,?)",id(model),oldPosition);
        db.update("INSERT INTO model_dispatch_user(model_id,user_id,dispatch_weight,next_position) VALUES (?,?,2,10000)",id(model),user);
        db.update("UPDATE model_dispatch_control SET paused=FALSE,dispatch_scope='MODEL' WHERE control_id=1");
        assertNull(queue.next());
        assertEquals("DISPATCH_PAUSED",assertThrows(ApiException.class,() -> tasks.submit(user,"mismatch",input)).code());
        var modelQueue=new TaskQueue(db,tx,credits,budget,fixedConcurrency,300,wan,true,64,
                new DispatchScope(db,"MODEL"),new ModelDispatch(db),null);
        var claimed=modelQueue.next();
        assertNotNull(claimed);
        assertEquals(next,claimed.task());
        assertEquals(10_420L,db.queryForObject("SELECT next_position FROM model_dispatch_user WHERE model_id=? AND user_id=?",Long.class,id(model),user));
        assertEquals(oldPosition,db.queryForObject("SELECT virtual_position FROM creation_dispatch_clock WHERE provider_id=401",Long.class));
        expireLease(Long.toString(next));
        assertEquals(claimed.attempt(),modelQueue.next().attempt());
        assertEquals(10_420L,db.queryForObject("SELECT next_position FROM model_dispatch_user WHERE model_id=? AND user_id=?",Long.class,id(model),user));
        assertEquals(2,db.queryForObject("SELECT COUNT(*) FROM task_attempt",Integer.class));
        checkBalance(8,2);
    }

    private CreationTaskController.Accepted submitReady(CreationTaskController controller,long owner,
                                                        String key,CreationTaskController.TaskInput request) {
        var task=controller.submit(owner,key,request);
        // Docker's wall clock may step back between submission and the immediate test claim.
        db.update("UPDATE creation_task SET next_run_at='2000-01-01' WHERE task_id=?",id(task.taskId()));
        return task;
    }

    private long queueFairTask(long owner,String key,boolean earlier) {
        long task=id(tasks.submit(owner,key,input).taskId());
        db.update("UPDATE creation_task SET next_run_at=? WHERE task_id=?",earlier ? "2000-01-01" : "2000-01-02",task);
        return task;
    }

    @Test
    void fairnessSharesCapacityAcrossWorkersAndDoesNotChargeFailedClaims() throws Exception {
        long otherUser=createFairUser(3);
        for (int i=0;i<3;i++) {
            queueFairTask(user,"primary-"+i,true);
            queueFairTask(otherUser,"secondary-"+i,false);
        }
        var otherWorker=new TaskQueue(db,tx,credits,budget, fixedConcurrency,300,wan,true,64);
        var start=new CountDownLatch(1);
        var first=CompletableFuture.supplyAsync(()->afterStart(start,queue));
        var second=CompletableFuture.supplyAsync(()->afterStart(start,otherWorker));
        start.countDown();
        var a=first.get(8,TimeUnit.SECONDS);
        var b=second.get(8,TimeUnit.SECONDS);
        assertNotNull(a);
        assertNotNull(b);
        assertNotEquals(a.user(),b.user());
        assertNotEquals(a.attempt(),b.attempt());
        assertNull(queue.next());
        assertEquals(2,occupied());
        assertEquals(3360L,db.queryForObject("SELECT SUM(next_position) FROM creation_dispatch_user",Long.class));
    }

    private static TaskQueue.Claim afterStart(CountDownLatch start,TaskQueue worker) {
        try {
            if (!start.await(5,TimeUnit.SECONDS)) throw new AssertionError("Start signal missing");
            return worker.next();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }

    @Test
    void backlogSharesClaimsByWeightAcrossWorkerRestart() {
        long heavy=createFairUser(20), regular=createFairUser(20);
        db.update("INSERT INTO creation_dispatch_user(provider_id,user_id,dispatch_weight) VALUES (401,?,3)",heavy);
        for (int i=0;i<16;i++) {
            queueFairTask(heavy,"weighted-"+i,true);
            queueFairTask(regular,"regular-"+i,false);
        }
        int heavyClaims=0;
        var worker=queue;
        for (int i=0;i<16;i++) {
            if (i==5) worker=new TaskQueue(db,tx,credits,budget, fixedConcurrency,300,wan,true,64);
            var claim=worker.next();
            assertNotNull(claim);
            if (claim.user()==heavy) heavyClaims++;
            worker.failClaim(claim, "SUBMITTING", TaskFailure.GENERATION_FAILED);
        }
        assertEquals(12,heavyClaims);
        assertEquals(4,db.queryForObject("SELECT COUNT(*) FROM creation_task WHERE user_id=? AND status='FAILED'",Integer.class,regular));
    }

    @Test
    void idleUserStartsAtCurrentPositionAndLockedTaskDoesNotBlockAnotherUser() throws Exception {
        long other=createFairUser(4);
        db.update("UPDATE creation_dispatch_clock SET virtual_position=8400 WHERE provider_id=401");
        db.update("INSERT INTO creation_dispatch_user(provider_id,user_id,next_position) VALUES (401,?,840)",user);
        long locked=queueFairTask(user,"locked",true);
        long free=queueFairTask(other,"ready",false);
        try (var blocker=source.getConnection()) {
            blocker.setAutoCommit(false);
            try (var statement=blocker.prepareStatement("SELECT task_id FROM creation_task WHERE task_id=? FOR UPDATE")) {
                statement.setLong(1,locked);
                statement.executeQuery().close();
                var claim=CompletableFuture.supplyAsync(queue::next).get(5,TimeUnit.SECONDS);
                assertNotNull(claim);
                assertEquals(free,claim.task());
                queue.failClaim(claim, "SUBMITTING", TaskFailure.GENERATION_FAILED);
            } finally {
                blocker.rollback();
            }
        }
        var claimed=queue.next();
        assertEquals(locked,claimed.task());
        assertEquals(10080L,db.queryForObject("SELECT next_position FROM creation_dispatch_user WHERE provider_id=401 AND user_id=?",
                Long.class,user));
    }

    @Test
    void comparesFifoWithFairSchedulingForOccasionalSmallUsers() throws Exception {
        var fifo=measureSmallUserWait(false);
        var fair=measureSmallUserWait(true);
        assertEquals(fifo.tasks(),fair.tasks());
        assertTrue(fair.turnsP95()<=4);
        assertTrue(fifo.turnsP95()>=20);
        System.out.printf(java.util.Locale.ROOT,
                "FAIR_DISPATCH fifo_small_p95_turns=%d fifo_small_p95_ms=%d fifo_claims_per_s=%.1f fair_small_p95_turns=%d fair_small_p95_ms=%d fair_claims_per_s=%.1f%n",
                fifo.turnsP95(),fifo.elapsedP95(),fifo.throughput(),fair.turnsP95(),fair.elapsedP95(),fair.throughput());
    }

    private record DispatchMeasurement(int tasks,long turnsP95,long elapsedP95,double throughput) {}

    private DispatchMeasurement measureSmallUserWait(boolean fair) throws Exception {
        var worker=new TaskQueue(db,tx,credits,budget, fixedConcurrency,300,wan,fair,64);
        long heavy=createFairUser(32);
        for (int i=0;i<24;i++) queueFairTask(heavy,"heavy-"+i,true);
        var waiting=new java.util.HashMap<Long,long[]>();
        var turns=new ArrayList<Long>();
        var millis=new ArrayList<Long>();
        var showcase=new ArrayList<String>();
        long begin=System.nanoTime();
        int total=32;
        for (int turn=0;turn<total;turn++) {
            if (turn<16 && turn%2==0) {
                long task=queueFairTask(createFairUser(1),"small",false);
                waiting.put(task,new long[]{turn,System.nanoTime()});
            }
            var claim=worker.next();
            assertNotNull(claim);
            var arrival=waiting.remove(claim.task());
            if (arrival!=null) {
                turns.add(turn-arrival[0]);
                millis.add(TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-arrival[1]));
            }
            if (Boolean.getBoolean("lingcanvas.showcase")) {
                showcase.add(arrival==null ? "B" : "S:"+(turn-arrival[0]));
            }
            // A fixed slot service time makes the FIFO baseline and the experiment comparable.
            Thread.sleep(10);
            worker.failClaim(claim, "SUBMITTING", TaskFailure.GENERATION_FAILED);
        }
        double seconds=(System.nanoTime()-begin)/1_000_000_000.0;
        assertTrue(waiting.isEmpty());
        turns.sort(Long::compare);
        millis.sort(Long::compare);
        int p95=(int)Math.ceil(turns.size()*0.95)-1;
        if (!showcase.isEmpty()) {
            System.out.println("SHOWCASE "+(fair ? "FAIR" : "FIFO")+" "+String.join(",",showcase));
        }
        return new DispatchMeasurement(total,turns.get(p95),millis.get(p95),total/seconds);
    }

    @Test
    void concurrentTasksCannotOverdrawAndCancellationRefundsOnlyOnce() throws Exception {
        var pool = Executors.newFixedThreadPool(12);
        try {
            var results = new ArrayList<Future<Boolean>>();
            for (int i = 0; i < 100; i++) {
                String key = newId();
                results.add(pool.submit(() -> {
                    try {
                        tasks.submit(user, key, input);
                        return true;
                    } catch (ResponseStatusException rejected) {
                        assertEquals("INSUFFICIENT_CREDITS", rejected.getReason());
                        return false;
                    }
                }));
            }
            int accepted = 0;
            for (var result : results) if (result.get(30, TimeUnit.SECONDS)) accepted++;
            assertEquals(10, accepted);
            checkBalance(0, 10);
            var queued = tasks.history(user);
            assertEquals(10, queued.size());
            verify(events, times(10)).append(eq(READY), anyString(), anyString(), any(), isNull());
            for (var task : queued) {
                assertEquals("CANCELLED", tasks.cancel(user, task.taskId()).status());
                var terminal = db.queryForObject("SELECT terminal_at FROM creation_task WHERE task_id=?",
                        java.time.LocalDateTime.class, id(task.taskId()));
                assertNotNull(terminal);
                assertEquals("CANCELLED", tasks.cancel(user, task.taskId()).status());
                assertEquals(terminal, db.queryForObject("SELECT terminal_at FROM creation_task WHERE task_id=?",
                        java.time.LocalDateTime.class, id(task.taskId())));
            }
            checkBalance(10, 0);
            assertEquals(10, db.queryForObject("SELECT COUNT(*) FROM credit_ledger WHERE user_id=? AND action='RELEASE'", Integer.class, user));
        } finally {
            pool.shutdownNow();
            pool.awaitTermination(30, TimeUnit.SECONDS);
        }
    }

    private void expireLease(String task) {
        db.update("UPDATE creation_task SET lease_until='2000-01-01' WHERE task_id=?", id(task));
    }

    private int occupied() {
        return db.queryForObject("SELECT COUNT(*) FROM provider_slot WHERE status='OCCUPIED'", Integer.class);
    }

    private String slotState() {
        return db.queryForObject("SELECT status FROM provider_slot WHERE provider_id=402 AND slot_no=1",String.class);
    }

    private void recheck() {
        db.update("UPDATE provider_slot SET isolated_until='2000-01-01' WHERE status='ISOLATED'");
        new WanIsolation(queue,attempts,wan,db,tx).scan();
    }

    private String uncertainPoll() throws Exception {
        var task=acceptedTask();
        doReturn(new WanClient.Result("UNKNOWN",null,null,null)).when(wan).poll("wan-id");
        assertTrue(dispatcher.dispatchNext());
        assertEquals("UNKNOWN",tasks.task(user,task).status());
        assertEquals("ISOLATED",slotState());
        return task;
    }

    @Test
    void claimLocksOnlyOneOfManyDueDeliveries() {
        for (int i=0;i<48;i++) {
            long tid=id(newId()), attempt=id(newId());
            db.update("""
                INSERT INTO creation_task(task_id,user_id,request_id,payload_hash,model_id,pricing_version,params,cost_credits,status,current_attempt_id,lease_until)
                VALUES (?,?,?,UNHEX(SHA2('x',256)),?,1,JSON_OBJECT('prompt','x'),1,'DELIVERING',?,UTC_TIMESTAMP(3)-INTERVAL 1 MINUTE)
                """,tid,user,newId(),id(model),attempt);
            db.update("INSERT INTO task_attempt(attempt_id,task_id,attempt_no,provider_id,status) VALUES (?,?,1,401,'DELIVERING')",attempt,tid);
        }
        var read=new TransactionTemplate(tx.getTransactionManager());
        read.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED);
        var other=new TaskQueue(db,tx,credits,budget, fixedConcurrency,300,wan, true,64);
        read.executeWithoutResult(s->{
            var first=queue.next();
            assertNotNull(first);
            try {
                var eligible=CompletableFuture.supplyAsync(()->read.execute(v->db.queryForList("SELECT task_id FROM creation_task FOR UPDATE SKIP LOCKED").size())).get(5,TimeUnit.SECONDS);
                var b=CompletableFuture.supplyAsync(other::next).get(5,TimeUnit.SECONDS);
                assertEquals(47,eligible);
                assertNotNull(b);
                assertNotEquals(first.task(),b.task());
            } catch(Exception e){throw new RuntimeException(e);}
        });
    }

    @Test
    void expiredWorkerCannotSettleAfterAccountLockWait() throws Exception {
        var task=submitReady(tasks,user,"late-settle",input).taskId();
        var c=queue.next();
        assertNotNull(c);
        var bytes=new byte[]{1};
        var digest=TaskDispatcher.sha256(bytes);
        assertTrue(queue.stage(c,bytes,digest));
        assertTrue(queue.verified(c));
        db.update("UPDATE creation_task SET lease_until=UTC_TIMESTAMP(3)+INTERVAL 2 SECOND WHERE task_id=?",id(task));
        var worker=tx.execute(s->{
            db.queryForObject("SELECT available FROM credit_account WHERE user_id=? FOR UPDATE",Long.class,user);
            var f=CompletableFuture.runAsync(()->queue.finish(c,"DELIVERING",digest));
            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);
            while (!db.queryForObject("SELECT lease_until<UTC_TIMESTAMP(3) FROM creation_task",Boolean.class)) {
                assertTrue(System.nanoTime()<deadline,"Database clock did not reach lease expiry");
                db.queryForObject("SELECT SLEEP(0.1)",Integer.class);
            }
            assertFalse(f.isDone());
            return f;
        });
        worker.get(5,TimeUnit.SECONDS);
        assertEquals("DELIVERING",tasks.task(user,task).status());
        checkBalance(9,1);
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM asset",Integer.class));
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM task_delivery WHERE verified=TRUE",Integer.class));
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM credit_ledger WHERE action='CONSUME'",Integer.class));
        expireLease(task);
        var next=queue.next();
        assertNotNull(next);
        assertEquals(c.attempt(),next.attempt());
        assertTrue(next.version()>c.version());
        queue.finish(next,"DELIVERING",digest);
        assertEquals("SUCCEEDED",tasks.task(user,task).status());
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM asset",Integer.class));
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM credit_ledger WHERE action='CONSUME'",Integer.class));
    }

    @Test
    void waitingOnTaskLockCannotReviveExpiredLease() throws Exception {
        String task=submitReady(tasks,user,"waiting",input).taskId();
        var claim=queue.next();
        var started=new CountDownLatch(1);
        var pending=tx.execute(s->{
            db.update("UPDATE creation_task SET lease_until=UTC_TIMESTAMP(3)+INTERVAL 2 SECOND WHERE task_id=?",id(task));
            var attempt=CompletableFuture.supplyAsync(()->{
                started.countDown();
                return queue.renew(claim);
            });
            try { assertTrue(started.await(5,TimeUnit.SECONDS)); }
            catch (InterruptedException interrupted) { throw new AssertionError(interrupted); }
            db.queryForObject("SELECT SLEEP(2.2)",Integer.class);
            assertFalse(attempt.isDone());
            return attempt;
        });
        assertFalse(pending.get(5,TimeUnit.SECONDS));
        assertFalse(queue.stage(claim,new byte[]{1},new byte[32]));
        assertEquals(claim.attempt(),queue.next().attempt());
    }

    @Test
    void heartbeatProtectsActiveDispatchButNotAnExpiredAttempt() throws Exception {
        String task=submitReady(tasks,user,"heartbeat",input).taskId();
        doAnswer(call -> {
            db.update("UPDATE creation_task SET lease_until=UTC_TIMESTAMP(3)+INTERVAL 3 SECOND WHERE task_id=?",id(task));
            dispatcher.heartbeat();
            assertTrue(db.queryForObject("SELECT lease_until>UTC_TIMESTAMP(3)+INTERVAL 60 SECOND FROM creation_task",Boolean.class));
            expireLease(task);
            dispatcher.heartbeat();
            assertTrue(db.queryForObject("SELECT lease_until<UTC_TIMESTAMP(3) FROM creation_task",Boolean.class));
            return new byte[]{1};
        }).when(renderer).render("sunset");
        assertTrue(dispatcher.dispatchNext());
        assertEquals("SUBMITTING",tasks.task(user,task).status());
        checkBalance(9,1);
    }

    @Test
    void oldUnknownBindingIsIsolatedAndLateReceiptAfterRefundOnlyRecoversSlot() throws Exception {
        doThrow(new IOException("no response")).when(wan).submit(anyString(),any());
        String task=submitReady(tasks,user,"legacy",remote).taskId();
        assertTrue(dispatcher.dispatchNext());
        db.update("UPDATE provider_slot SET status='OCCUPIED',isolated_until=NULL WHERE provider_id=402");
        attempts.reviewExpiredSubmissions();
        assertEquals("ISOLATED",slotState());
        db.update("UPDATE wan_submission SET authorized_at=UTC_TIMESTAMP(3)-INTERVAL 2 DAY");
        recheck();
        var refunded=current();
        receipts.save(refunded.attempt(),accepted);
        attempts.reviewExpiredSubmissions();
        assertEquals("wan-id",current().upstream());
        assertEquals("ISOLATED",slotState());
        doReturn(generated).when(wan).poll("wan-id");
        recheck();
        assertEquals("FREE",slotState());
        assertEquals("FAILED",tasks.task(user,task).status());
        checkBalance(10,0);
        verify(wan).submit(anyString(),any());
        verify(wan,never()).download(anyString());
    }

    @Test
    void twoReviewersCannotPollTheSameIsolationRound() throws Exception {
        String task=uncertainPoll();
        var second=new WanIsolation(queue,attempts,wan,db,tx);
        doAnswer(call -> {
            second.scan();
            return new WanClient.Result("RUNNING",null,null,null);
        }).when(wan).poll("wan-id");
        recheck();
        verify(wan,times(2)).poll("wan-id");
        assertEquals("OCCUPIED",slotState());
        assertEquals("RUNNING",tasks.task(user,task).status());
        checkBalance(0,10);
    }

    @Test
    void lostWorkerUsesOriginalAttemptAndCannotRenewOrPollAgain() throws Exception {
        String task=acceptedTask();
        var old=queue.next();
        db.update("UPDATE creation_task SET lease_until=UTC_TIMESTAMP(3)+INTERVAL 10 SECOND");
        assertTrue(queue.renew(old));
        assertTrue(db.queryForObject("SELECT TIMESTAMPDIFF(SECOND,heartbeat_at,lease_until)=90 FROM creation_task",Boolean.class));
        expireLease(task);
        assertFalse(queue.renew(old));
        var other=new TaskQueue(db,tx,credits,budget, fixedConcurrency,300,wan, true,64);
        var next=other.next();
        assertEquals(old.attempt(),next.attempt());
        assertEquals(old.version()+1,next.version());
        assertEquals("ISOLATED",slotState());
        assertFalse(attempts.poll(old));
        doReturn(new WanClient.Result("RUNNING",null,null,null)).when(wan).poll("wan-id");
        assertFalse(new WanAttempts(other,wan,db,tx,receipts,budget,86400).poll(next));
        assertEquals("OCCUPIED",slotState());
        verify(wan).poll("wan-id");
        verify(wan).submit(anyString(),any());
    }

    @Test
    void checkRecoversOutputAndTransfersItToDeliveryOnly() throws Exception {
        String task=uncertainPoll();
        doThrow(new IOException("offline")).doReturn(generated).when(wan).poll("wan-id");
        recheck();
        assertEquals("ISOLATED",slotState());
        checkBalance(0,10);
        doReturn(new byte[]{2}).when(wan).download("signed");
        recheck();
        assertEquals("FREE",slotState());
        assertEquals("DELIVERING",tasks.task(user,task).status());
        assertTrue(dispatcher.dispatchNext());
        assertEquals("SUCCEEDED",tasks.task(user,task).status());
        verify(wan).submit(anyString(),any());
        verify(wan).download("signed");
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM credit_ledger WHERE action='CONSUME'",Integer.class));
    }

    private void ageAuthorization() {
        db.update("UPDATE wan_submission SET authorized_at=UTC_TIMESTAMP(3)-INTERVAL 2 DAY");
    }

    private void assertRefundedOnce(String task) throws IOException {
        assertEquals("FAILED",tasks.task(user,task).status());
        assertEquals("VERIFICATION_TIMEOUT", failureCode(task));
        assertEquals("ISOLATED",slotState());
        assertEquals("PENDING_REVIEW",costStatus());
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM credit_ledger WHERE action='RELEASE'",Integer.class));
        checkBalance(10,0);
        verify(wan,never()).download(anyString());
    }

    @Test
    void expiredAuthorizedSubmissionCannotRestartFromLateAcceptance() throws Exception {
        var task=submitReady(tasks,user,"authorized",remote).taskId();
        var claim=queue.next();
        ageAuthorization();
        expireLease(task);
        receipts.save(claim.attempt(),accepted);
        attempts.reviewExpiredSubmissions();
        assertRefundedOnce(task);
        assertEquals("wan-id",current().upstream());
        verify(wan,never()).submit(anyString(),any());
    }

    @Test
    void lateReceiptCannotResumeEvenIfReconciledBeforeScanner() throws Exception {
        doThrow(new IOException()).when(wan).submit(anyString(),any());
        String task=submitReady(tasks,user,"receipt",remote).taskId();
        assertTrue(dispatcher.dispatchNext());
        ageAuthorization();
        receipts.save(current().attempt(),accepted);
        attempts.reviewExpiredSubmissions();
        attempts.reviewExpiredSubmissions();
        assertRefundedOnce(task);
        assertEquals("wan-id",current().upstream());
        assertTrue(db.queryForObject("SELECT applied FROM wan_receipt",Boolean.class));
        verify(wan).submit(anyString(),any());
    }

    @Test
    void scannerRefundsBeforeApplyingPendingReceipt() throws Exception {
        doThrow(new IOException()).when(wan).submit(anyString(),any());
        String task=submitReady(tasks,user,"pending",remote).taskId();
        assertTrue(dispatcher.dispatchNext());
        ageAuthorization();
        receipts.save(current().attempt(),accepted);
        recheck();
        assertRefundedOnce(task);
        attempts.reviewExpiredSubmissions();
        assertEquals("wan-id",current().upstream());
        assertRefundedOnce(task);
    }

    @Test
    void manualResumeCannotRollBackOverdueRefund() throws Exception {
        var task=uncertainPoll();
        ageAuthorization();
        var claim=current();
        var resume=new WanReviewController.Decision(task,claim.version(),"RESUME","ops","ticket",
                "test","wan-id",null,null);
        for (int i=0;i<2;i++) {
            var denied=assertThrows(ResponseStatusException.class,()->review(claim,resume));
            assertEquals(409,denied.getStatusCode().value());
        }
        assertRefundedOnce(task);
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM wan_review",Integer.class));
    }

    @Test
    void isolationRechecksAuthorizationAgeAfterRunningResponse() throws Exception {
        var task=uncertainPoll();
        doAnswer(call -> {
            ageAuthorization();
            return new WanClient.Result("RUNNING",null,null,null);
        }).when(wan).poll("wan-id");
        recheck();
        assertRefundedOnce(task);
    }

    @Test
    void isolationAcceptsOnlyEvidenceWhenSuccessCrossesDeadline() throws Exception {
        var task=uncertainPoll();
        doAnswer(call -> {
            ageAuthorization();
            return generated;
        }).when(wan).poll("wan-id");
        recheck();
        assertEquals("FAILED",tasks.task(user,task).status());
        assertEquals("FREE",slotState());
        assertEquals("PENDING_REVIEW",costStatus());
        assertEquals(1,db.queryForObject("""
                SELECT COUNT(*) FROM wan_submission WHERE image_count=1 AND poll_request_id='poll-id'
                  AND result_url IS NULL AND reason='AFTER_REFUND_SUCCEEDED'
                """,Integer.class));
        assertNull(queue.next());
        checkBalance(10,0);
        verify(wan,never()).download(anyString());
        verifyNoInteractions(store);
    }

    @Test
    void isolationRechecksAuthorizationAgeAfterNetworkFailure() throws Exception {
        var task=uncertainPoll();
        doAnswer(call -> {
            ageAuthorization();
            throw new IOException("timeout");
        }).when(wan).poll("wan-id");
        recheck();
        assertRefundedOnce(task);
    }

    @Test
    void billWaitsForChannelEndEvenAfterTimeoutRefund() throws Exception {
        String task=uncertainPoll();
        ageAuthorization();
        doReturn(new WanClient.Result("RUNNING",null,null,null)).doReturn(generated).when(wan).poll("wan-id");
        recheck();
        var claim=current();
        var premature=new WanReviewController.Decision(task,claim.version(),"BILL","ops","nocharge",
                "test","wan-id",0L,"line-1");
        assertEquals(409,assertThrows(ResponseStatusException.class,()->review(claim,premature)).getStatusCode().value());
        assertRefundedOnce(task);
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM wan_review",Integer.class));
        recheck();
        assertEquals("FREE",slotState());
        assertEquals("PENDING_REVIEW",costStatus());
        assertEquals(1,db.queryForObject("SELECT image_count FROM wan_submission",Integer.class));
        var bill=new WanReviewController.Decision(task,claim.version(),"BILL","ops","invoice",
                "test","wan-id",140000L,"line-2");
        review(claim,bill);
        review(claim,bill);
        assertEquals("CONFIRMED",costStatus());
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM wan_review",Integer.class));
        checkBalance(10,0);
    }

    @Test
    void legacyConfirmedBillIsFlaggedWithoutOverwritingIt() throws Exception {
        String task=uncertainPoll();
        ageAuthorization();
        doReturn(new WanClient.Result("RUNNING",null,null,null)).doReturn(generated).when(wan).poll("wan-id");
        recheck();
        assertRefundedOnce(task);
        db.update("UPDATE model_cost_ledger SET status='CONFIRMED',actual_cost=0,provider_bill_id='legacy'");
        recheck();
        assertEquals("FREE",slotState());
        assertEquals("LATE_CONFLICT",db.queryForObject("SELECT reason FROM wan_submission",String.class));
        assertEquals(0L,db.queryForObject("SELECT actual_cost FROM model_cost_ledger",Long.class));
        assertEquals("CONFIRMED",costStatus());
        checkBalance(10,0);
    }

    @Test
    void refundKeepsUnknownSlotBlockedUntilUpstreamEnds() throws Exception {
        var task=uncertainPoll();
        db.update("UPDATE wan_submission SET authorized_at=UTC_TIMESTAMP(3)-INTERVAL 2 DAY");
        doReturn(new WanClient.Result("RUNNING",null,null,null)).doReturn(generated).when(wan).poll("wan-id");
        recheck();
        assertEquals("FAILED",tasks.task(user,task).status());
        assertEquals("ISOLATED",slotState());
        checkBalance(10,0);
        var second=submitReady(tasks,user,"next",remote);
        assertNull(queue.next());
        recheck();
        assertEquals("FREE",slotState());
        assertEquals("FAILED",tasks.task(user,task).status());
        assertEquals("PENDING_REVIEW",costStatus());
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM credit_ledger WHERE action='RELEASE'",Integer.class));
        assertEquals(id(second.taskId()),queue.next().task());
        verify(wan,never()).download(anyString());
        verify(wan).submit(anyString(),any());
    }

    @Test
    void missingIdTimeoutRefundsOnceAndManualEvidenceCanCloseSlot() throws Exception {
        doThrow(new IOException()).when(wan).submit(anyString(),any());
        var task=submitReady(tasks,user,"lost",remote).taskId();
        assertTrue(dispatcher.dispatchNext());
        db.update("UPDATE wan_submission SET authorized_at=UTC_TIMESTAMP(3)-INTERVAL 2 DAY");
        recheck();
        recheck();
        assertEquals("ISOLATED",slotState());
        var claim=current();
        var close=new WanReviewController.Decision(task,claim.version(),"CLOSE","ops","verified-end","test",null,null,null);
        review(claim,close);
        review(claim,close);
        assertEquals("FREE",slotState());
        checkBalance(10,0);
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM credit_ledger WHERE action='RELEASE'",Integer.class));
        verify(wan,never()).poll(anyString());
    }

    @Test
    void delayedIsolationResultCannotReleaseReassignedSlot() throws Exception {
        var task=uncertainPoll();
        var claim=current();
        doAnswer(call -> {
            var close=new WanReviewController.Decision(task,claim.version(),"CLOSE","ops","verified-end","test","wan-id",null,null);
            review(claim,close);
            var second=submitReady(tasks,user,"next",remote);
            assertEquals(id(second.taskId()),queue.next().task());
            return generated;
        }).when(wan).poll("wan-id");
        recheck();
        assertEquals("OCCUPIED",slotState());
        assertEquals("FAILED",tasks.task(user,task).status());
        assertNotEquals(claim.attempt(),db.queryForObject("SELECT attempt_id FROM provider_slot WHERE provider_id=402",Long.class));
        checkBalance(0,10);
        verify(wan,never()).download(anyString());
    }

    private final CreationTaskController.TaskInput remote =
            new CreationTaskController.TaskInput("302", 1, "mountains", null, null);

    private final WanClient.Receipt accepted = new WanClient.Receipt("wan-id","request-id",false);
    private final WanClient.Result generated = new WanClient.Result("SUCCEEDED","signed","poll-id",1);

    private class AdaptiveFixture {
        final WanClient client=spy(new WanClient(new ObjectMapper(),
                new okhttp3.OkHttpClient.Builder().addInterceptor(chain->{
                    throw new AssertionError("Unexpected external call");
                }),"test","fixture",user,256,4000));
        final CostBudget openBudget=new CostBudget(db,50_000_000,50_000_000,256);
        final CreationTaskController controller=taskController(client);
        final int threshold;
        TaskQueue worker;
        WanAttempts handler;

        AdaptiveFixture(int threshold,int maximum,boolean adaptive) {
            this.threshold=threshold;
            db.update("UPDATE credit_account SET available=2560,granted=2560+frozen+consumed WHERE user_id=?",user);
            db.update("UPDATE ai_provider SET concurrency_limit=? WHERE provider_id=402",maximum);
            for (int slot=2;slot<=maximum;slot++) {
                db.update("INSERT INTO provider_slot(provider_id,slot_no,status) VALUES (402,?,'FREE')",slot);
            }
            restart(adaptive);
        }

        void restart(boolean adaptive) {
            worker=new TaskQueue(db,tx,credits,openBudget,new WanConcurrency(db,adaptive,threshold,30),300,client,true,64);
            handler=new WanAttempts(worker,client,db,tx,receipts,openBudget,86400);
        }

        String submit(String key) {
            return submitReady(controller,user,key,remote).taskId();
        }

        TaskQueue.Claim next() {
            var claim=worker.next();
            assertNotNull(claim);
            return claim;
        }

        void accept(TaskQueue.Claim claim) throws Exception {
            doReturn(new WanClient.Receipt("wan-"+claim.attempt(),null,false)).when(client).submit(anyString(),any());
            handler.submit(claim);
        }

        void complete(TaskQueue.Claim claim) throws Exception {
            expireLease(Long.toString(claim.task()));
            doReturn(generated).when(client).poll("wan-"+claim.attempt());
            var poll=next();
            assertEquals(claim.attempt(),poll.attempt());
            assertTrue(handler.poll(poll));
            byte[] png={1};
            byte[] digest=TaskDispatcher.sha256(png);
            assertTrue(worker.stage(poll,png,digest));
            assertTrue(worker.verified(poll));
            worker.finish(poll,"DELIVERING",digest);
        }

        void throttle(TaskQueue.Claim claim) throws Exception {
            doReturn(new WanClient.Receipt(null,null,true,false,10)).when(client).submit(anyString(),any());
            handler.submit(claim);
        }

        int limit() {
            return db.queryForObject("SELECT current_limit FROM wan_concurrency WHERE provider_id=402",Integer.class);
        }

        void endCooldown() {
            db.update("UPDATE wan_concurrency SET cooldown_until='2000-01-01' WHERE provider_id=402");
        }
    }

    @Test
    void adaptiveWindowGrowsAfterCompletedGenerationsAndSurvivesWorkerRestart() throws Exception {
        var fixture=new AdaptiveFixture(2,3,true);
        for (int i=0;i<6;i++) fixture.submit("aimd-grow-"+i);
        var first=fixture.next();
        assertNull(fixture.worker.next());
        fixture.accept(first);
        fixture.complete(first);
        assertEquals(1,fixture.limit());
        fixture.restart(true);
        for (int i=1;i<6;i++) {
            var claim=fixture.next();
            fixture.accept(claim);
            fixture.complete(claim);
            assertEquals(Math.min(3,1+(i+1)/2),fixture.limit());
        }
        assertEquals(6,db.queryForObject("SELECT COUNT(*) FROM asset",Integer.class));
    }

    @Test
    void adaptiveThrottlePreservesInFlightAndIsolatedWorkAndDeduplicatesFeedback() throws Exception {
        var fixture=new AdaptiveFixture(1,4,true);
        db.update("UPDATE wan_concurrency SET current_limit=4 WHERE provider_id=402");
        for (int i=0;i<7;i++) fixture.submit("aimd-cut-"+i);
        var unknown=fixture.next();
        var running=fixture.next();
        var throttled=fixture.next();
        var duplicateWindow=fixture.next();
        assertNull(fixture.worker.next());
        doThrow(new IOException("lost response")).when(fixture.client).submit(anyString(),any());
        fixture.handler.submit(unknown);
        assertEquals("UNKNOWN",tasks.task(user,Long.toString(unknown.task())).status());
        assertEquals(4,fixture.limit());
        fixture.accept(running);
        fixture.throttle(throttled);
        fixture.throttle(duplicateWindow);
        fixture.handler.reviewExpiredSubmissions();
        assertEquals(2,fixture.limit());
        assertEquals(1L,db.queryForObject("SELECT throttle_epoch FROM wan_concurrency",Long.class));
        assertNull(fixture.worker.next(),"The running and isolated slots count against the reduced window");
        fixture.endCooldown();
        fixture.complete(running);
        assertEquals(2,fixture.limit(),"Success from a pre-throttle attempt cannot increase the window");
        var cooling=fixture.next();
        fixture.throttle(cooling);
        assertEquals(1,fixture.limit());
        assertNull(fixture.worker.next());
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM provider_slot WHERE provider_id=402 AND status='ISOLATED'",
                Integer.class));
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM model_cost_ledger WHERE status='PENDING_REVIEW'",Integer.class));
        assertEquals(3,db.queryForObject("SELECT COUNT(*) FROM model_cost_ledger WHERE status='RATE_LIMITED'",Integer.class));
    }

    @Test
    void adaptiveCooldownBlocksGrowthAndManualCeilingStillBoundsConcurrentClaims() throws Exception {
        var fixture=new AdaptiveFixture(1,4,true);
        for (int i=0;i<5;i++) fixture.submit("aimd-cap-"+i);
        var rejected=fixture.next();
        fixture.throttle(rejected);
        var cooling=fixture.next();
        fixture.accept(cooling);
        fixture.complete(cooling);
        assertEquals(1,fixture.limit());
        fixture.endCooldown();
        var probe=fixture.next();
        fixture.accept(probe);
        fixture.complete(probe);
        assertEquals(2,fixture.limit());
        db.update("UPDATE ai_provider SET concurrency_limit=1 WHERE provider_id=402");
        var other=new TaskQueue(db,tx,credits,fixture.openBudget,new WanConcurrency(db,true,1,30),300,fixture.client,true,64);
        var latch=new CountDownLatch(1);
        var a=CompletableFuture.supplyAsync(()->afterStart(latch,fixture.worker));
        var b=CompletableFuture.supplyAsync(()->afterStart(latch,other));
        latch.countDown();
        assertTrue((a.get(8,TimeUnit.SECONDS)==null)!=(b.get(8,TimeUnit.SECONDS)==null));
        assertEquals(1,occupied());
    }

    @Test
    void adaptiveSuccessUsesTheLatestThrottleStateInsideRepeatableRead() throws Exception {
        var fixture=new AdaptiveFixture(1,5,true);
        db.update("UPDATE wan_concurrency SET current_limit=4 WHERE provider_id=402");
        fixture.submit("aimd-running");
        fixture.submit("aimd-throttle");
        var running=fixture.next();
        var rejected=fixture.next();
        fixture.accept(running);
        expireLease(Long.toString(running.task()));
        var poll=fixture.next();
        assertEquals(running.attempt(),poll.attempt());
        doReturn(generated).when(fixture.client).poll("wan-"+running.attempt());
        doReturn(new WanClient.Receipt(null,null,true,false,10)).when(fixture.client).submit(anyString(),any());

        tx.executeWithoutResult(status -> {
            // Establish a snapshot before a separate worker commits the decrease.
            assertEquals(4,fixture.limit());
            CompletableFuture.runAsync(()->fixture.handler.submit(rejected)).orTimeout(8,TimeUnit.SECONDS).join();
            assertEquals(4,fixture.limit());
            assertTrue(fixture.handler.poll(poll));
        });

        assertEquals(2,fixture.limit());
        assertEquals(1L,db.queryForObject("SELECT throttle_epoch FROM wan_concurrency WHERE provider_id=402",Long.class));
    }

    @ParameterizedTest
    @ValueSource(booleans={false,true})
    void adaptiveThrottleUsesChannelCapAfterAcquiringWindowLock(boolean changeDuringWait) throws Exception {
        var fixture=new AdaptiveFixture(8,4,true);
        db.update("UPDATE wan_concurrency SET current_limit=4 WHERE provider_id=402");
        for (int i=0;i<3;i++) fixture.submit("aimd-cap-change-"+i);
        var rejected=fixture.next();
        doReturn(new WanClient.Receipt(null,null,true,false,60)).when(fixture.client).submit(anyString(),any());

        if (changeDuringWait) {
            var pending=tx.execute(status -> {
                String lockWindow="SELECT provider_id FROM wan_concurrency WHERE provider_id=402 FOR UPDATE";
                db.queryForObject(lockWindow,Long.class);
                var feedback=CompletableFuture.runAsync(()->fixture.handler.submit(rejected));
                long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(8);
                while (db.queryForList("SHOW FULL PROCESSLIST").stream()
                        .noneMatch(row -> lockWindow.equals(row.get("Info")))) {
                    assertTrue(System.nanoTime()<deadline && !feedback.isDone(),
                            "Expected 429 feedback to wait for the window lock");
                    db.queryForObject("SELECT SLEEP(0.05)",Integer.class);
                }
                db.update("UPDATE ai_provider SET concurrency_limit=2 WHERE provider_id=402");
                return feedback;
            });
            pending.get(10,TimeUnit.SECONDS);
        } else {
            db.update("UPDATE ai_provider SET concurrency_limit=2 WHERE provider_id=402");
            fixture.handler.submit(rejected);
        }

        assertEquals(1,fixture.limit());
        assertEquals(1L,db.queryForObject("SELECT throttle_epoch FROM wan_concurrency WHERE provider_id=402",Long.class));
        assertTrue(db.queryForObject("SELECT applied FROM wan_receipt WHERE attempt_id=?",Boolean.class,rejected.attempt()));
        fixture.next();
        assertNull(fixture.worker.next());
    }

    @ParameterizedTest
    @CsvSource({"PAUSED,5","ACTIVE,0","ACTIVE,2"})
    void adaptiveSuccessKeepsWindowAndProgressDuringAnAdministrativeCap(String status,int hardLimit) throws Exception {
        var fixture=new AdaptiveFixture(3,5,true);
        db.update("UPDATE wan_concurrency SET current_limit=4,success_count=2 WHERE provider_id=402");
        String task=fixture.submit("aimd-before-cap");
        var running=fixture.next();
        fixture.accept(running);
        fixture.submit("aimd-after-cap");

        db.update("UPDATE ai_provider SET status=?,concurrency_limit=? WHERE provider_id=402",status,hardLimit);
        fixture.complete(running);
        assertEquals("SUCCEEDED",tasks.task(user,task).status());
        assertEquals(4,fixture.limit());
        assertEquals(2,db.queryForObject("SELECT success_count FROM wan_concurrency WHERE provider_id=402",Integer.class));
        if (hardLimit==0 || "PAUSED".equals(status)) assertNull(fixture.worker.next());

        db.update("UPDATE ai_provider SET status='ACTIVE',concurrency_limit=5 WHERE provider_id=402");
        var resumed=fixture.next();
        fixture.accept(resumed);
        fixture.complete(resumed);
        assertEquals(5,fixture.limit());
    }

    @Test
    void adaptiveSuccessDiscoveredAfterRefundDoesNotGrowTheCurrentWindow() throws Exception {
        var fixture=new AdaptiveFixture(1,4,true);
        String task=fixture.submit("aimd-refunded");
        var claim=fixture.next();
        fixture.accept(claim);
        expireLease(task);
        doReturn(new WanClient.Result("UNKNOWN",null,null,null)).when(fixture.client).poll("wan-"+claim.attempt());
        assertFalse(fixture.handler.poll(fixture.next()));
        ageAuthorization();
        doReturn(generated).when(fixture.client).poll("wan-"+claim.attempt());
        db.update("UPDATE provider_slot SET isolated_until='2000-01-01' WHERE status='ISOLATED'");
        var scanner=new WanIsolation(fixture.worker,fixture.handler,fixture.client,db,tx);
        scanner.scan();
        scanner.scan();

        assertEquals("FAILED",tasks.task(user,task).status());
        assertEquals("FREE",slotState());
        assertEquals("PENDING_REVIEW",costStatus());
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM credit_ledger WHERE action='RELEASE'",Integer.class));
        checkBalance(2560,0);
        verify(fixture.client,never()).download(anyString());
        assertEquals("AFTER_REFUND_SUCCEEDED",db.queryForObject(
                "SELECT reason FROM wan_submission WHERE attempt_id=?",String.class,claim.attempt()));
        assertEquals(1,fixture.limit());
    }

    private record CapacityRun(int completed,int waves,int submissions,int throttles,int waitP95) {}

    @Test
    void compareAdaptiveAndFixedConcurrencyUnderChangingSimulatedCapacity() throws Exception {
        var fixed=simulateCapacity(false);
        db.update("DELETE FROM provider_slot WHERE provider_id=402 AND slot_no>1");
        db.update("UPDATE wan_trial SET accepted=0,estimated_fen=0");
        db.update("DELETE FROM budget_daily");
        var adaptive=simulateCapacity(true);
        System.out.printf("AIMD fixed=%s adaptive=%s%n",fixed,adaptive);
        assertTrue(adaptive.throttles()<fixed.throttles());
        assertEquals(28,adaptive.completed());
    }

    private CapacityRun simulateCapacity(boolean adaptive) throws Exception {
        var fixture=new AdaptiveFixture(2,4,adaptive);
        for (int i=0;i<28;i++) fixture.submit((adaptive ? "adaptive-" : "fixed-")+i);
        var retryWave=new java.util.HashMap<Long,Integer>();
        var waits=new ArrayList<Integer>();
        var showcase=new ArrayList<String>();
        int wave=0,submissions=0,throttles=0,cooldownUntil=0;
        while (wave<40) {
            int current=++wave;
            retryWave.entrySet().removeIf(entry->{
                if (entry.getValue()>current) return false;
                db.update("UPDATE creation_task SET next_run_at='2000-01-01' WHERE task_id=? AND status='QUEUED'", entry.getKey());
                return true;
            });
            if (current>=cooldownUntil) fixture.endCooldown();
            int capacity=current<=4 || current>=9 ? 3 : 1;
            var claims=new ArrayList<TaskQueue.Claim>();
            for (TaskQueue.Claim claim; (claim=fixture.worker.next())!=null; ) claims.add(claim);
            if (claims.isEmpty() && retryWave.isEmpty()) break;
            if (Boolean.getBoolean("lingcanvas.showcase")) {
                showcase.add(claims.size()+":"+Math.min(capacity,claims.size()));
            }
            submissions+=claims.size();
            for (int i=capacity;i<claims.size();i++) {
                var claim=claims.get(i);
                fixture.throttle(claim);
                throttles++;
                retryWave.put(claim.task(),current+2);
                cooldownUntil=current+2;
            }
            for (int i=0;i<Math.min(capacity,claims.size());i++) {
                var claim=claims.get(i);
                fixture.accept(claim);
                fixture.complete(claim);
                waits.add(current-1);
            }
        }
        assertEquals(0, db.queryForObject("""
                SELECT COUNT(*) FROM creation_task WHERE status NOT IN ('SUCCEEDED','FAILED')
                """,Integer.class));
        waits.sort(Integer::compareTo);
        assertFalse(waits.isEmpty());
        if (!showcase.isEmpty()) {
            System.out.println("SHOWCASE "+(adaptive ? "AIMD" : "FIXED")+" "+String.join(",",showcase));
        }
        return new CapacityRun(waits.size(),wave-1,submissions,throttles,
                waits.get((95*waits.size()+99)/100-1));
    }

    @Test
    void wanAcceptedPollRetryAndDeliveryDoNotResubmit() throws Exception {
        db.update("UPDATE credit_account SET granted=100,available=100 WHERE user_id=?", user);
        doReturn(accepted).when(wan).submit(eq("mountains"),any());
        doThrow(new IOException("lost status")).doReturn(new WanClient.Result("RUNNING",null,null,null))
                .doReturn(generated).when(wan).poll("wan-id");
        doReturn(new byte[]{1}).when(wan).download("signed");
        var task = submitReady(tasks,user,"external",remote);
        assertEquals(task.taskId(), tasks.submit(user,"external",remote).taskId());
        assertEquals(1,db.queryForObject("SELECT accepted FROM wan_trial WHERE provider_id=402",Integer.class));
        assertTrue(dispatcher.dispatchNext());
        db.update("INSERT INTO ops_role(user_id,role) VALUES (?,'OPERATOR')",user);
        opsChannels(true).configure(user,402,"pause-wan",new OpsChannels.ChannelInput(0L,"核对暂停后的在途回执",BooleanNode.FALSE,1));
        for(int i=0;i<3;i++) {
            assertEquals("RUNNING", tasks.task(user, task.taskId()).status());
            expireLease(task.taskId());
            assertTrue(dispatcher.dispatchNext());
        }
        verify(wan).submit(eq("mountains"),any());
        verify(wan,times(3)).poll("wan-id");
        verifyNoInteractions(renderer);
        assertEquals(0, occupied());
        assertEquals("SUCCEEDED", tasks.task(user,task.taskId()).status());
        assertEquals(10, db.queryForObject("SELECT consumed FROM credit_account WHERE user_id=?",Long.class,user));
    }

    @Test
    void wanAmbiguousSubmitNeverAutomaticallyRetries() throws Exception {
        doThrow(new IOException("lost submit response")).when(wan).submit(anyString(),any());
        String task = submitReady(tasks,user,"ambiguous",remote).taskId();
        assertTrue(dispatcher.dispatchNext());
        expireLease(task);
        assertFalse(dispatcher.dispatchNext());
        assertEquals("UNKNOWN",tasks.cancel(user,task).status());
        assertEquals("ISOLATED",slotState());
        checkBalance(0,10);
        verify(wan).submit(anyString(),any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"FAILED,PROVIDER_FAILED", "CANCELED,PROVIDER_CANCELLED"})
    void distinguishesAcceptedProviderFailures(String providerState, String reason) throws Exception {
        doReturn(accepted).when(wan).submit(anyString(), any());
        doReturn(new WanClient.Result(providerState, null, null, null)).when(wan).poll("wan-id");
        String task = submitReady(tasks, user, "provider-terminal", remote).taskId();
        assertTrue(dispatcher.dispatchNext());
        expireLease(task);
        assertTrue(dispatcher.dispatchNext());
        assertEquals("FAILED", tasks.task(user, task).status());
        assertEquals(reason, failureCode(task));
        checkBalance(10, 0);
    }

    @Test
    void localRenderingFailureIsRecordedBeforeDelivery() throws Exception {
        doThrow(new IOException("render interrupted")).when(renderer).render(anyString());
        String task = submitReady(tasks, user, "render-terminal", input).taskId();
        assertTrue(dispatcher.dispatchNext());
        assertEquals("FAILED", tasks.task(user, task).status());
        assertEquals("GENERATION_FAILED", failureCode(task));
        checkBalance(10, 0);
        verifyNoInteractions(store);
    }

    @Test
    void wanExpiredBeforeSendCannotStartOrCharge() {
        String task = submitReady(tasks,user,"crash",remote).taskId();
        var stale = queue.next();
        var day = db.queryForObject("SELECT budget_day FROM model_cost_ledger", LocalDate.class);
        assertBudget("USER",user,day,1,0);
        expireLease(task);
        attempts.submit(stale);
        attempts.reviewExpiredSubmissions();
        attempts.submit(stale);
        verifyNoInteractions(wan);
        assertEquals("FAILED",tasks.task(user,task).status());
        assertEquals("NOT_SENT",costStatus());
        assertBudget("PLATFORM",0,day,0,0);
        assertBudget("PROVIDER",402,day,0,0);
        assertBudget("USER",user,day,0,0);
        checkBalance(10,0);
        assertEquals(0,occupied());
    }

    private String costStatus() {
        return db.queryForObject("SELECT status FROM model_cost_ledger",String.class);
    }

    private LocalDate budgetDay() {
        return db.queryForObject("SELECT DATE(UTC_TIMESTAMP(3) + INTERVAL 8 HOUR)", LocalDate.class);
    }

    private void assertBudget(String scope, long scopeId, LocalDate day, long reserved, long used) {
        var row = db.queryForMap("""
                SELECT reserved_value,used_value FROM budget_daily WHERE scope_type=? AND scope_id=? AND biz_day=?
                """, scope, scopeId, day);
        assertEquals(reserved, row.get("reserved_value"));
        assertEquals(used, row.get("used_value"));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"PLATFORM","PROVIDER","USER"})
    void exhaustedBudgetDefersWithoutCreatingAttemptOrHoldingSlot(String scope) {
        var limited = new CostBudget(db, "PLATFORM".equals(scope)?0:280000,
                "PROVIDER".equals(scope)?0:280000, "USER".equals(scope)?0:2);
        var worker = new TaskQueue(db,tx,credits,limited, fixedConcurrency,300,wan, true,64);
        var task = submitReady(tasks,user,"budget-"+scope,remote).taskId();
        assertNull(worker.next());
        assertEquals("QUEUED",tasks.task(user,task).status());
        assertEquals(1,db.queryForObject("""
                SELECT COUNT(*) FROM creation_task WHERE task_id=? AND next_run_at>UTC_TIMESTAMP(3)
                """, Integer.class, id(task)));
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM task_attempt",Integer.class));
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM model_cost_ledger",Integer.class));
        assertEquals(0L,db.queryForObject("SELECT SUM(reserved_value) FROM budget_daily",Long.class));
        assertEquals("FREE",slotState());
        checkBalance(0,10);
        db.update("UPDATE creation_task SET created_at=UTC_TIMESTAMP(3)-INTERVAL 10 MINUTE WHERE task_id=?",id(task));
        assertEquals(1,worker.expireQueued());
        assertEquals("FAILED",tasks.task(user,task).status());
        assertNotNull(db.queryForObject("SELECT terminal_at FROM creation_task WHERE task_id=?",
                java.time.LocalDateTime.class, id(task)));
        checkBalance(10,0);
    }

    @Test
    void concurrentWorkersCannotReserveLastPlatformBudgetTwice() throws Exception {
        long anotherUser = id(newId());
        db.update("INSERT INTO credit_account(user_id,available,granted) VALUES (?,10,10)",anotherUser);
        db.update("INSERT INTO provider_slot(provider_id,slot_no,status) VALUES (402,2,'FREE')");
        db.update("UPDATE ai_provider SET concurrency_limit=2 WHERE provider_id=402");
        var otherWan = offline("test",anotherUser);
        var otherTasks = taskController(otherWan);
        var limited = new CostBudget(db,140000,280000,2);
        var firstQueue = new TaskQueue(db,tx,credits,limited, fixedConcurrency,300,wan, true,64);
        var secondQueue = new TaskQueue(db,tx,credits,limited, fixedConcurrency,300,otherWan, true,64);
        submitReady(tasks,user,"platform-one",remote);
        submitReady(otherTasks,anotherUser,"platform-two",remote);
        var start = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var first = pool.submit(() -> { start.await(); return firstQueue.next(); });
            var second = pool.submit(() -> { start.await(); return secondQueue.next(); });
            start.countDown();
            var left = first.get(8,TimeUnit.SECONDS);
            var right = second.get(8,TimeUnit.SECONDS);
            assertTrue((left==null) != (right==null));
            var winner = left==null?right:left;
            var day = db.queryForObject("SELECT budget_day FROM model_cost_ledger", LocalDate.class);
            assertBudget("PLATFORM",0,day,140000,0);
            assertBudget("PROVIDER",402,day,140000,0);
            assertBudget("USER",winner.user(),day,1,0);
            assertEquals(1,occupied());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void midnightAuthorizationMovesReservationAndBillingUsesThatDay() throws Exception {
        doReturn(new WanClient.Receipt(null,null,true)).when(wan).submit(anyString(),any());
        String task=submitReady(tasks,user,"midnight",remote).taskId();
        var claim=queue.next();
        var yesterday=budgetDay().minusDays(1);
        db.update("UPDATE budget_daily SET biz_day=?",yesterday);
        db.update("UPDATE model_cost_ledger SET budget_day=?",yesterday);
        attempts.submit(claim);
        assertEquals("FAILED",tasks.task(user,task).status());
        var day = db.queryForObject("SELECT budget_day FROM model_cost_ledger", LocalDate.class);
        assertTrue(day.isAfter(yesterday));
        assertBudget("PLATFORM",0,yesterday,0,0);
        assertBudget("PLATFORM",0,day,140000,0);
        assertBudget("USER",user,day,1,0);

        // Represent a later-day review. Only the recorded authorization day's counters change.
        db.update("UPDATE budget_daily SET biz_day=? WHERE biz_day=?",yesterday.minusDays(1),yesterday);
        db.update("UPDATE budget_daily SET biz_day=? WHERE biz_day=?",yesterday,day);
        db.update("UPDATE model_cost_ledger SET budget_day=?",yesterday);
        var bill = new WanReviewController.Decision(task,claim.version(),"BILL","ops","invoice",
                "test",null,300000L,"over-budget");
        review(claim,bill);
        review(claim,bill);
        assertBudget("PLATFORM",0,yesterday,0,300000);
        assertBudget("PROVIDER",402,yesterday,0,300000);
        assertBudget("USER",user,yesterday,0,1);
        checkBalance(10,0);
    }

    @Test
    void unavailableNewDayBudgetRequeuesWithoutAuthorizingOrRefunding() throws Exception {
        String task=submitReady(tasks,user,"midnight-defer",remote).taskId();
        var first=queue.next();
        var yesterday=budgetDay().minusDays(1);
        db.update("UPDATE budget_daily SET biz_day=?",yesterday);
        db.update("UPDATE model_cost_ledger SET budget_day=?",yesterday);
        var stopped = new CostBudget(db,0,280000,2);
        new WanAttempts(queue,wan,db,tx,receipts,stopped,86400).submit(first);
        assertEquals("QUEUED",tasks.task(user,task).status());
        assertEquals("NOT_SENT",costStatus());
        assertEquals("FREE",slotState());
        assertBudget("PLATFORM",0,yesterday,0,0);
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM wan_submission WHERE authorized_at IS NOT NULL",Integer.class));
        checkBalance(0,10);
        verify(wan,never()).submit(anyString(),any());

        db.update("UPDATE creation_task SET next_run_at='2000-01-01' WHERE task_id=?",id(task));
        var next=queue.next();
        assertNotNull(next);
        assertEquals(first.task(),next.task());
        assertNotEquals(first.attempt(),next.attempt());
        assertEquals(2,db.queryForObject("SELECT attempt_no FROM task_attempt WHERE attempt_id=?",Integer.class,next.attempt()));
    }

    @Test
    void billOverageBetweenClaimAndAuthorizationPreventsNewCall() throws Exception {
        doReturn(new WanClient.Receipt(null,null,true)).when(wan).submit(anyString(),any());
        String firstTask=submitReady(tasks,user,"first-bill",remote).taskId();
        var first=queue.next();
        attempts.submit(first);
        String secondTask=submitReady(tasks,user,"second-call",remote).taskId();
        var second=queue.next();
        var day = db.queryForObject("SELECT budget_day FROM model_cost_ledger WHERE attempt_id=?", LocalDate.class,first.attempt());
        assertBudget("PLATFORM",0,day,280000,0);
        var bill=new WanReviewController.Decision(firstTask,first.version(),"BILL","ops","overage","test",
                null,300000L,"unexpected-bill");
        review(first,bill);
        attempts.submit(second);
        assertEquals("QUEUED",tasks.task(user,secondTask).status());
        assertEquals("FREE",slotState());
        assertBudget("PLATFORM",0,day,0,300000);
        assertBudget("PROVIDER",402,day,0,300000);
        assertBudget("USER",user,day,0,1);
        checkBalance(0,10);
        verify(wan,times(1)).submit(anyString(),any());
    }

    @Test
    void upgradeBackfillsLegacyReservationsAndDoesNotResetLiveCounters() throws Exception {
        var task=uncertainPoll();
        var claim=current();
        var day = db.queryForObject("SELECT budget_day FROM model_cost_ledger", LocalDate.class);
        db.update("DELETE FROM budget_daily");
        var migration = new org.springframework.core.io.FileSystemResource("../../sql/ai/10-creation-budget.sql");
        new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(migration).execute(source);
        assertBudget("PLATFORM",0,day,140000,0);
        assertBudget("USER",user,day,1,0);
        var close = new WanReviewController.Decision(task,claim.version(),"CLOSE","ops","ticket",
                "test","wan-id",null,null);
        review(claim,close);
        var bill = new WanReviewController.Decision(task,claim.version(),"BILL","ops","no-charge",
                "test","wan-id",0L,"zero-cost");
        review(claim,bill);
        db.update("UPDATE budget_daily SET limit_value=5 WHERE scope_type='USER'");
        new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(migration).execute(source);
        assertBudget("PLATFORM",0,day,0,0);
        assertBudget("USER",user,day,0,1);
        assertEquals(5L,db.queryForObject("SELECT limit_value FROM budget_daily WHERE scope_type='USER'",Long.class));
    }

    @Test
    void wanRejectedCallsRefundAndTrialIsBounded() throws Exception {
        assertThrows(ResponseStatusException.class, () -> tasks.quote(user+1,"302"));
        doReturn(new WanClient.Receipt(null,null,true)).when(wan).submit(anyString(),any());
        for(int i=0;i<2;i++) {
            String task = submitReady(tasks,user,"reject"+i,remote).taskId();
            assertTrue(dispatcher.dispatchNext());
            assertEquals("FAILED",tasks.task(user,task).status());
            assertEquals("PROVIDER_REJECTED", failureCode(task));
            checkBalance(10,0);
            assertEquals(0,occupied());
        }
        assertEquals("TRIAL_LIMIT",assertThrows(ResponseStatusException.class,
                () -> tasks.submit(user,"exceeded",remote)).getReason());
        assertEquals(28,db.queryForObject("SELECT estimated_fen FROM wan_trial WHERE provider_id=402",Integer.class));
    }

    @Test
    void wanReceiptSurvivesTaskRollbackAndIsAppliedOnlyOnce() throws Exception {
        doReturn(accepted).when(wan).submit(anyString(),any());
        String task = submitReady(tasks,user,"rollback",remote).taskId();
        db.execute("ALTER TABLE task_attempt ADD CONSTRAINT reject_id CHECK(upstream_task_id IS NULL)");
        try {
            assertThrows(DataAccessException.class, dispatcher::dispatchNext);
            assertEquals("request-id",db.queryForObject("SELECT request_id FROM wan_receipt WHERE applied=FALSE",String.class));
            expireLease(task);
        } finally {
            db.execute("ALTER TABLE task_attempt DROP CHECK reject_id");
        }
        attempts.reviewExpiredSubmissions();
        attempts.reviewExpiredSubmissions();
        assertEquals("RUNNING",tasks.task(user,task).status());
        assertEquals("wan-id",db.queryForObject("SELECT upstream_task_id FROM task_attempt",String.class));
        assertEquals("ACCEPTED",costStatus());
        checkBalance(0,10);
        verify(wan).submit(anyString(),any());
    }

    @Test
    void wanReceiptRestoredFromVolumeAfterDbWriteOutage() throws Exception {
        doReturn(accepted).when(wan).submit(anyString(),any());
        String task = submitReady(tasks,user,"outage",remote).taskId();
        db.execute("ALTER TABLE wan_receipt ADD CONSTRAINT unavailable CHECK(upstream_id IS NULL)");
        try {
            assertThrows(DataAccessException.class, dispatcher::dispatchNext);
            expireLease(task);
            attempts.reviewExpiredSubmissions();
            assertEquals("UNKNOWN",tasks.task(user,task).status());
        } finally {
            db.execute("ALTER TABLE wan_receipt DROP CHECK unavailable");
        }
        var restart = new WanAttempts(queue,wan,db,tx,new WanReceipts(db,tx,journal.toString()),budget,86400);
        restart.reviewExpiredSubmissions();
        assertEquals("RUNNING",tasks.task(user,task).status());
        assertEquals("wan-id",db.queryForObject("SELECT upstream_task_id FROM task_attempt",String.class));
        verify(wan).submit(anyString(),any());
    }

    @Test
    void wanLateResponseAndDuplicateWorkerNeverResubmit() throws Exception {
        String task = submitReady(tasks,user,"late",remote).taskId();
        var claim = queue.next();
        doAnswer(call -> {
            attempts.submit(claim);
            expireLease(task);
            attempts.reviewExpiredSubmissions();
            assertEquals("UNKNOWN",tasks.task(user,task).status());
            assertEquals("PENDING_REVIEW",costStatus());
            return accepted;
        }).when(wan).submit(anyString(),any());
        attempts.submit(claim);
        assertEquals("RUNNING",tasks.task(user,task).status());
        assertEquals(1,occupied());
        verify(wan).submit(anyString(),any());
    }

    private String acceptedTask() throws Exception {
        doReturn(accepted).when(wan).submit(anyString(),any());
        String task = submitReady(tasks,user,"generated",remote).taskId();
        assertTrue(dispatcher.dispatchNext());
        expireLease(task);
        return task;
    }

    @Test
    void wanGenerationReleasesSlotBeforeDownloadAndKeepsCostAfterRefund() throws Exception {
        String task = acceptedTask();
        db.update("UPDATE task_attempt SET check_round=120");
        doReturn(generated).when(wan).poll("wan-id");
        doAnswer(call -> {
            assertEquals("DELIVERING",tasks.task(user,task).status());
            assertEquals(0,occupied());
            assertEquals("AWAITING_BILL",costStatus());
            throw new IOException("timeout");
        }).when(wan).download("signed");
        for (int i=0; i<5; i++) {
            expireLease(task);
            assertTrue(dispatcher.dispatchNext());
            if (i<4) checkBalance(0,10);
        }
        assertEquals("FAILED",tasks.task(user,task).status());
        checkBalance(10,0);
        verify(wan).poll("wan-id");
        verify(wan,times(5)).download("signed");
        assertEquals(1,db.queryForObject("""
                SELECT COUNT(*) FROM wan_submission JOIN model_cost_ledger USING(attempt_id)
                 WHERE result_url IS NULL AND poll_request_id='poll-id' AND image_count=1
                   AND estimated_cost=140000 AND actual_cost IS NULL AND status='AWAITING_BILL'
                """,Integer.class));
        verifyNoInteractions(store);
        var claim = current();
        var bill = new WanReviewController.Decision(task,claim.version(),"BILL","ops","invoice",
                "test","wan-id",125000L,"line-1");
        review(claim,bill);
        review(claim,bill);
        assertEquals("CONFIRMED",costStatus());
        assertEquals(125000L,db.queryForObject("SELECT actual_cost FROM model_cost_ledger",Long.class));
        checkBalance(10,0);
    }

    @Test
    void expiredResultIsNotDownloadedAgain() throws Exception {
        String task = acceptedTask();
        doReturn(generated).when(wan).poll("wan-id");
        doThrow(new IOException()).when(wan).download("signed");
        assertTrue(dispatcher.dispatchNext());
        db.update("UPDATE wan_submission SET expires_at='2000-01-01'");
        expireLease(task);
        assertTrue(dispatcher.dispatchNext());
        assertEquals("FAILED",tasks.task(user,task).status());
        verify(wan).download("signed");
        checkBalance(10,0);
    }

    @Test
    void disabledTrialCanFinishEarlierTaskUsingOriginalWorkspace() throws Exception {
        String task = acceptedTask();
        var disabled = offline("test",0);
        var other = new TaskQueue(db,tx,credits,budget, fixedConcurrency,300,disabled, true,64);
        var ops = new WanAttempts(other,disabled,db,tx,receipts,budget,86400);
        doReturn(generated).when(disabled).poll("wan-id");
        doReturn(new byte[]{1}).when(disabled).download("signed");
        var restarted = new TaskDispatcher(other,renderer,store,ops,1);
        try {
            assertTrue(restarted.dispatchNext());
            assertEquals("SUCCEEDED",tasks.task(user,task).status());
            assertEquals(0,occupied());
            verify(disabled,never()).submit(anyString(),any());
        } finally {
            restarted.stop();
        }
    }

    private TaskQueue.Claim current() {
        return attempts.lock(db.queryForObject("SELECT attempt_id FROM task_attempt",Long.class)).claim();
    }

    private static final String REVIEW_KEY = "fixture-".repeat(5);
    private void review(TaskQueue.Claim claim, WanReviewController.Decision d) {
        new WanReviewController(db,tx,attempts,queue,wan,budget,REVIEW_KEY)
                .review(REVIEW_KEY,String.valueOf(claim.attempt()),d);
    }

    @Test
    void wrongWorkspaceRequiresExplicitAuditedResumeWithMatchingTaskId() throws Exception {
        String task = acceptedTask();
        var wrong = offline("other",0);
        var ops = new WanAttempts(queue,wrong,db,tx,receipts,budget,86400);
        assertFalse(ops.poll(queue.next()));
        verify(wrong,never()).poll(anyString());
        assertEquals("UNKNOWN",tasks.task(user,task).status());
        var claim = current();
        var conflict = new WanReviewController.Decision(task,claim.version(),"RESUME","ops","ticket",
                "test","wrong-id",null,null);
        assertThrows(ResponseStatusException.class,() -> review(claim,conflict));
        var resume = new WanReviewController.Decision(task,claim.version(),"RESUME","ops","ticket",
                "test","wan-id",null,null);
        review(claim,resume);
        review(claim,resume);
        assertEquals("RUNNING",tasks.task(user,task).status());
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM wan_review",Integer.class));
        verify(wan).submit(anyString(),any());
    }

    @Test
    void missingIdPreservesRequestReferenceForManualAssociation() throws Exception {
        doReturn(new WanClient.Receipt(null,"req-2",false)).when(wan).submit(anyString(),any());
        String task = submitReady(tasks,user,"no-id",remote).taskId();
        assertTrue(dispatcher.dispatchNext());
        assertEquals("UNKNOWN",tasks.task(user,task).status());
        assertEquals("req-2",db.queryForObject("SELECT request_id FROM wan_receipt",String.class));
        var claim = current();
        var resume = new WanReviewController.Decision(task,claim.version(),"RESUME","ops","ticket",
                "test","verified-id",null,null);
        review(claim,resume);
        expireLease(task);
        doReturn(new WanClient.Result("FAILED",null,"req-3",0)).when(wan).poll("verified-id");
        assertTrue(dispatcher.dispatchNext());
        assertEquals("FAILED",tasks.task(user,task).status());
        assertEquals("PROVIDER_FAILED",costStatus());
        checkBalance(10,0);
        verify(wan).submit(anyString(),any());
    }

    @Test
    void manualCloseIsProtectedAndLateReceiptCannotResettle() throws Exception {
        doThrow(new IOException()).when(wan).submit(anyString(),any());
        String task = submitReady(tasks,user,"lost",remote).taskId();
        assertTrue(dispatcher.dispatchNext());
        var claim = current();
        var close = new WanReviewController.Decision(task,claim.version(),"CLOSE","ops","ticket",
                "test",null,null,null);
        var disabled = new WanReviewController(db,tx,attempts,queue,wan,budget,"");
        assertThrows(ResponseStatusException.class,()->disabled.review(REVIEW_KEY,String.valueOf(claim.attempt()),close));
        review(claim,close);
        review(claim,close);
        receipts.save(claim.attempt(),accepted);
        attempts.reviewExpiredSubmissions();
        assertEquals("FAILED",tasks.task(user,task).status());
        assertEquals("LATE_CONFLICT",db.queryForObject("SELECT reason FROM wan_submission",String.class));
        assertEquals("PENDING_REVIEW",costStatus());
        assertEquals(0,occupied());
        checkBalance(10,0);
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM credit_ledger WHERE action='RELEASE'",Integer.class));
    }

    @Test
    void persistentDeliveryFailureRefundsOnce() throws Exception {
        doThrow(new IOException("Simulated upload failure")).when(store).ensureUploaded(anyString(), any(), any());
        String task = submitReady(tasks,user, "test", input).taskId();
        for (int i = 0; i < 5; i++) {
            assertTrue(dispatcher.dispatchNext());
            if (i < 4) {
                assertFalse(dispatcher.dispatchNext());
                checkBalance(9, 1);
                expireLease(task);
            }
        }
        assertEquals("FAILED", tasks.cancel(user, task).status());
        assertEquals("DELIVERY_FAILED", failureCode(task));
        checkBalance(10, 0);
        assertEquals(0, occupied());
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM credit_ledger WHERE user_id=? AND action='RELEASE'", Integer.class, user));
        verify(renderer).render(anyString());
    }

    @Test
    void transientReadFailureResumesSameBytesAndAttempt() throws Exception {
        doThrow(new IOException("Timeout after upload")).doNothing().when(store).ensureUploaded(anyString(), any(), any());
        String task = submitReady(tasks,user, "retry", input).taskId();
        assertTrue(dispatcher.dispatchNext());
        assertEquals("DELIVERING", tasks.task(user, task).status());
        checkBalance(9, 1);
        assertEquals(0, occupied());
        expireLease(task);
        assertTrue(dispatcher.dispatchNext());
        assertEquals("SUCCEEDED", tasks.task(user, task).status());
        verify(renderer).render(anyString());
        var keys = org.mockito.ArgumentCaptor.forClass(String.class);
        var images = org.mockito.ArgumentCaptor.forClass(byte[].class);
        verify(store,times(2)).ensureUploaded(keys.capture(),images.capture(),any());
        assertEquals(keys.getAllValues().get(0), keys.getAllValues().get(1));
        assertArrayEquals(images.getAllValues().get(0), images.getAllValues().get(1));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM task_delivery", Integer.class));
    }

    @Test
    void twoSettlementRollbacksDoNotBlockAnotherTaskOrRepeatUpload() throws Exception {
        db.execute("ALTER TABLE asset ADD CONSTRAINT fail_asset CHECK (image_index<>0)");
        try {
            for (int n = 0; n < 2; n++) {
                String task = submitReady(tasks,user, "rollback"+n, input).taskId();
                assertThrows(DataAccessException.class, dispatcher::dispatchNext);
                assertEquals("DELIVERING", tasks.task(user,task).status());
            }
            assertEquals(0, occupied());
            checkBalance(8,2);
        } finally {
            db.execute("ALTER TABLE asset DROP CHECK fail_asset");
        }
        String next = submitReady(tasks,user,"backlog",input).taskId();
        assertTrue(dispatcher.dispatchNext());
        assertEquals("SUCCEEDED", tasks.task(user,next).status());
        db.update("UPDATE creation_task SET lease_until='2000-01-01' WHERE status='DELIVERING'");
        assertTrue(dispatcher.dispatchNext());
        assertTrue(dispatcher.dispatchNext());
        assertFalse(dispatcher.dispatchNext());
        verify(renderer, times(3)).render(anyString());
        verify(store, times(3)).ensureUploaded(anyString(),any(),any());
        assertEquals(3, db.queryForObject("SELECT COUNT(*) FROM asset",Integer.class));
        assertEquals(3, db.queryForObject("SELECT consumed FROM credit_account WHERE user_id=?",Long.class,user));
        assertEquals(0, db.queryForObject("SELECT frozen FROM credit_account WHERE user_id=?",Long.class,user));
    }

    @Test
    void leaseTakeoverRejectsStaleWorkerAndDoesNotDuplicateAttempt() {
        String task = submitReady(tasks,user,"stale",input).taskId();
        var old = queue.next();
        assertNotNull(old);
        assertNull(queue.next());
        expireLease(task);
        var resumed = queue.next();
        assertEquals(old.attempt(), resumed.attempt());
        assertFalse(queue.stage(old, new byte[]{1}, new byte[32]));
        queue.failClaim(old, "SUBMITTING", TaskFailure.GENERATION_FAILED);
        assertEquals(1, occupied());
        checkBalance(9,1);
        assertTrue(queue.stage(resumed, new byte[]{1}, new byte[32]));
        expireLease(task);
        assertTrue(dispatcher.dispatchNext());
        assertEquals("SUCCEEDED", tasks.task(user,task).status());
        assertEquals(0, occupied());
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM task_attempt",Integer.class));
    }

    @Test
    void disabledProviderRejectsAndDisabledRouteCannotKeepFrozenCredits() {
        String task = submitReady(tasks,user,"already",input).taskId();
        db.update("UPDATE ai_provider SET concurrency_limit=0 WHERE provider_id=401");
        assertEquals("MODEL_UNAVAILABLE", assertThrows(ResponseStatusException.class,
                () -> tasks.submit(user,"paused",input)).getReason());
        assertEquals(task,tasks.submit(user,"already",input).taskId());
        checkBalance(9,1);
        assertFalse(dispatcher.dispatchNext());
        db.update("UPDATE ai_provider SET concurrency_limit=2 WHERE provider_id=401");
        db.update("UPDATE ai_model_route SET status='DRAFT' WHERE model_id=?", id(model));
        assertFalse(dispatcher.dispatchNext());
        db.update("UPDATE creation_task SET created_at='2000-01-01' WHERE task_id=?", id(task));
        assertEquals(1,queue.expireQueued());
        assertEquals(0,queue.expireQueued());
        assertEquals("FAILED",tasks.cancel(user,task).status());
        assertEquals("QUEUE_TIMEOUT", failureCode(task));
        checkBalance(10,0);
    }

    private String failureCode(String task) {
        return db.queryForObject("SELECT failure_code FROM creation_task WHERE task_id=?", String.class, id(task));
    }

    @Test
    void deliveryAcceptsFourMiBAndRejectsOneByteMoreBeforeStaging() {
        String task = submitReady(tasks, user, "payload-limit", input).taskId();
        var claim = queue.next();
        byte[] png = new byte[ImagePayload.MAX_BYTES];
        byte[] digest = TaskDispatcher.sha256(png);
        assertThrows(IllegalArgumentException.class,
                () -> queue.stage(claim, new byte[ImagePayload.MAX_BYTES + 1], digest));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM task_delivery WHERE attempt_id=?",
                Integer.class, claim.attempt()));
        assertTrue(queue.stage(claim, png, digest));
        assertEquals(ImagePayload.MAX_BYTES, queue.output(claim).png().length);
        assertTrue(queue.verified(claim));
        queue.finish(claim, "DELIVERING", digest);
        assertEquals("SUCCEEDED", tasks.task(user, task).status());
        assertNull(failureCode(task));
    }

    @Test
    void loweredLimitCountsBusySlotsAboveNewLimit() {
        submitReady(tasks,user,"first",input);
        var first = queue.next();
        submitReady(tasks,user,"second",input);
        var second = queue.next();
        assertEquals(2,occupied());
        db.update("UPDATE ai_provider SET concurrency_limit=1 WHERE provider_id=401");
        queue.failClaim(first, "SUBMITTING", TaskFailure.GENERATION_FAILED);
        submitReady(tasks,user,"third",input);
        assertEquals(1,occupied());
        assertNull(queue.next());
        queue.failClaim(second, "SUBMITTING", TaskFailure.GENERATION_FAILED);
        assertTrue(dispatcher.dispatchNext());
        assertEquals(0,occupied());
    }

    @Test
    void reviewPollSuccessCannotReviveLeaseLostWaitingForSubmissionLock() throws Exception {
        String task = acceptedTask();
        var claim = queue.next();
        var entered = new CountDownLatch(1);
        doAnswer(call -> {
            entered.countDown();
            return generated;
        }).when(wan).poll("wan-id");

        CompletableFuture<Boolean> result;
        try (var blocker = source.getConnection()) {
            blocker.setAutoCommit(false);
            try (var statement = blocker.createStatement()) {
                statement.executeQuery("SELECT attempt_id FROM wan_submission FOR UPDATE").close();
                db.update("UPDATE creation_task SET lease_until=UTC_TIMESTAMP(3)+INTERVAL 2 SECOND WHERE task_id=?", id(task));
                result = CompletableFuture.supplyAsync(() -> attempts.poll(claim));
                assertTrue(entered.await(2, TimeUnit.SECONDS));
                // The worker validates its lease, then blocks on the first result write.
                long deadline = System.nanoTime()+TimeUnit.SECONDS.toNanos(10);
                while (!db.queryForObject("SELECT lease_until<=UTC_TIMESTAMP(3) FROM creation_task WHERE task_id=?",
                        Boolean.class, id(task))) {
                    assertTrue(System.nanoTime()<deadline, "Database did not reach lease expiry");
                    Thread.sleep(50);
                }
                assertFalse(result.isDone(), "Poll should wait for the locked submission row");
            } finally {
                blocker.rollback();
            }
        }
        assertFalse(result.get(5, TimeUnit.SECONDS), "Expired worker must not start delivery");
        assertEquals("RUNNING", tasks.task(user, task).status());
        assertEquals("OCCUPIED", slotState());
        assertFalse(queue.owns(claim, "DELIVERING"));
        assertEquals("ACCEPTED", costStatus());
        assertEquals(0,db.queryForObject("SELECT check_round FROM task_attempt",Integer.class));
        assertNull(db.queryForObject("SELECT result_url FROM wan_submission",String.class));
        checkBalance(0,10);
    }

    @Test
    void reviewLeaseLostBeforeFirstBodyByteReleasesSlotAndBudget() throws Exception {
        String task = submitReady(tasks,user, "no-body", remote).taskId();
        var bytes = new okio.Buffer();
        var http = new okhttp3.OkHttpClient.Builder().addInterceptor(chain -> {
            expireLease(task);
            chain.request().body().writeTo(bytes);
            throw new AssertionError("A worker without a lease must not submit");
        });
        var client = new WanClient(new ObjectMapper(), http, "test", "fixture", user, 2, 28);
        var worker = new WanAttempts(queue, client, db, tx, receipts, budget, 86400);
        var claim = queue.next();
        var day = db.queryForObject("SELECT budget_day FROM model_cost_ledger", LocalDate.class);
        worker.submit(claim);
        worker.reviewExpiredSubmissions();
        assertEquals(0L, bytes.size());
        assertEquals("NOT_SENT", costStatus(), "Local pre-write rejection is definitive");
        assertEquals("FREE", slotState());
        assertBudget("PLATFORM", 0, day, 0, 0);
        assertBudget("PROVIDER", 402, day, 0, 0);
        assertBudget("USER", user, day, 0, 0);
        assertEquals("FAILED",tasks.task(user,task).status());
        checkBalance(10,0);
    }

    private WanClient throttlingClient(String retryAfter, int maxTasks) {
        var http = new okhttp3.OkHttpClient.Builder().addInterceptor(chain -> {
            chain.request().body().writeTo(new okio.Buffer());
            return new okhttp3.Response.Builder().request(chain.request()).protocol(okhttp3.Protocol.HTTP_1_1)
                    .code(429).header("Retry-After", retryAfter).message("Too Many Requests")
                    .body(okhttp3.ResponseBody.create("{}".getBytes(java.nio.charset.StandardCharsets.UTF_8), null))
                    .build();
        });
        return new WanClient(new ObjectMapper(), http, "test", "fixture", user, maxTasks, maxTasks*14);
    }

    @Test
    void reviewFirstExplicitThrottleDefersTaskAndPreservesFreeze() {
        String task = submitReady(tasks,user, "throttled", remote).taskId();
        var client = throttlingClient("10", 2);
        var worker = new WanAttempts(queue, client, db, tx, receipts, budget, 86400);
        worker.submit(queue.next());
        assertEquals("QUEUED", tasks.task(user, task).status());
        assertTrue(db.queryForObject("""
                SELECT next_run_at>=created_at+INTERVAL 10 SECOND FROM creation_task WHERE task_id=?
                """, Boolean.class, id(task)));
        assertEquals("FREE", slotState());
        checkBalance(0, 10);
        var day = db.queryForObject("SELECT budget_day FROM model_cost_ledger", LocalDate.class);
        assertBudget("PLATFORM",0,day,0,0);
        assertBudget("PROVIDER",402,day,0,0);
        assertBudget("USER",user,day,0,1);
        worker.reviewExpiredSubmissions();
        assertEquals(2,db.queryForObject("SELECT accepted FROM wan_trial WHERE provider_id=402",Integer.class));

        db.update("UPDATE creation_task SET next_run_at='2000-01-01' WHERE task_id=?",id(task));
        worker.submit(queue.next());
        assertEquals("FAILED",tasks.task(user,task).status());
        assertBudget("USER",user,day,0,2);
        assertEquals(2,db.queryForObject("SELECT accepted FROM wan_trial WHERE provider_id=402",Integer.class));
        checkBalance(10,0);
    }

    @Test
    void throttlingStopsAfterTwoRetriesEvenWithTrialBudgetRemaining() {
        var generous = new CostBudget(db, 2_000_000, 2_000_000, 10);
        var workerQueue = new TaskQueue(db,tx,credits,generous, fixedConcurrency,300,wan, true,64);
        var worker = new WanAttempts(workerQueue,throttlingClient("1",10),db,tx,receipts,generous,86400);
        String task = submitReady(tasks,user,"throttle-retry-cap",remote).taskId();
        for (int i=0;i<3;i++) {
            var attempt = workerQueue.next();
            assertNotNull(attempt);
            worker.submit(attempt);
            assertEquals(i<2 ? "QUEUED" : "FAILED",tasks.task(user,task).status());
            db.update("UPDATE creation_task SET next_run_at='2000-01-01' WHERE task_id=?",id(task));
        }
        assertNull(workerQueue.next());
        assertEquals(3,db.queryForObject("SELECT COUNT(*) FROM wan_receipt WHERE applied AND retry_seconds=1",Integer.class));
        assertEquals(3,db.queryForObject("SELECT accepted FROM wan_trial WHERE provider_id=402",Integer.class));
        checkBalance(10,0);
    }

    @Test
    void throttleBeyondOriginalQueueDeadlineFailsWithoutConsumingAnotherTrial() {
        var worker = new WanAttempts(queue,throttlingClient("301",10),db,tx,receipts,budget,86400);
        String task = submitReady(tasks,user,"throttle-expiry",remote).taskId();
        worker.submit(queue.next());
        assertEquals("FAILED",tasks.task(user,task).status());
        assertEquals("FREE",slotState());
        assertEquals(1,db.queryForObject("SELECT accepted FROM wan_trial WHERE provider_id=402",Integer.class));
        checkBalance(10,0);
    }

    @Test
    void journaledNotSentAfterTimeoutReleasesReservationWithoutSecondRefund() throws Exception {
        doThrow(new IOException("response lost")).when(wan).submit(anyString(),any());
        String task = submitReady(tasks,user,"late-local-refusal",remote).taskId();
        var claim = queue.next();
        attempts.submit(claim);
        var day = db.queryForObject("SELECT budget_day FROM model_cost_ledger", LocalDate.class);
        ageAuthorization();
        recheck();
        assertRefundedOnce(task);
        receipts.save(claim.attempt(),new WanClient.Receipt(null,null,false,true,null));
        attempts.reviewExpiredSubmissions();
        attempts.reviewExpiredSubmissions();
        assertEquals("NOT_SENT",costStatus());
        assertEquals("FREE",slotState());
        assertBudget("PLATFORM",0,day,0,0);
        assertBudget("PROVIDER",402,day,0,0);
        assertBudget("USER",user,day,0,0);
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM credit_ledger WHERE action='RELEASE'",Integer.class));
        checkBalance(10,0);
    }

    @Test
    void reviewContinuouslyBackloggedUsersMustProgressDuringNewArrivals() {
        long heavy = createFairUser(32), light = createFairUser(32);
        db.update("INSERT INTO creation_dispatch_user(provider_id,user_id,dispatch_weight) VALUES (401,?,3)", heavy);
        for (int i = 0; i < 30; i++) {
            queueFairTask(heavy, "heavy-" + i, true);
            queueFairTask(light, "light-" + i, true);
        }
        for (int i = 0; i < 2; i++) {
            var claim = queue.next();
            assertNotNull(claim);
            queue.failClaim(claim, "SUBMITTING", TaskFailure.GENERATION_FAILED);
        }
        int a = 0, b = 0;
        for (int i = 0; i < 24; i++) {
            queueFairTask(createFairUser(1), "one-off", false);
            var claim = queue.next();
            assertNotNull(claim);
            if (claim.user() == heavy) a++;
            if (claim.user() == light) b++;
            queue.failClaim(claim, "SUBMITTING", TaskFailure.GENERATION_FAILED);
        }
        long clock = db.queryForObject("SELECT virtual_position FROM creation_dispatch_clock WHERE provider_id=401", Long.class);
        System.out.printf("V3A new arrivals: heavy=%d light=%d new=%d clock=%d%n", a, b, 24-a-b, clock);
        assertTrue(a > 0 && b > 0, "Neither backlogged user should be starved by one-off arrivals");
    }

    @Test
    void establishedUsersKeepReceivingClaimsAcrossSustainedSmallUserTraffic() {
        long heavy=createFairUser(96), light=createFairUser(96);
        db.update("INSERT INTO creation_dispatch_user(provider_id,user_id,dispatch_weight) VALUES (401,?,3)",heavy);
        for (int i=0;i<64;i++) {
            queueFairTask(heavy,"long-heavy-"+i,true);
            queueFairTask(light,"long-light-"+i,true);
        }
        int previousHeavy=-1,previousLight=-1,maxHeavy=0,maxLight=0;
        for (int turn=0;turn<96;turn++) {
            if (turn%2==0) queueFairTask(createFairUser(1),"one-off",false);
            var claim=queue.next();
            assertNotNull(claim);
            if (claim.user()==heavy) {
                maxHeavy=Math.max(maxHeavy,turn-previousHeavy);
                previousHeavy=turn;
            } else if (claim.user()==light) {
                maxLight=Math.max(maxLight,turn-previousLight);
                previousLight=turn;
            }
            queue.failClaim(claim, "SUBMITTING", TaskFailure.GENERATION_FAILED);
        }
        maxHeavy=Math.max(maxHeavy,95-previousHeavy);
        maxLight=Math.max(maxLight,95-previousLight);
        System.out.printf("V3A mixed traffic max gaps: heavy=%d light=%d%n",maxHeavy,maxLight);
        assertTrue(maxHeavy<=5 && maxLight<=12,"Each weight must continue getting service during sustained mixed traffic");
    }

    @Test
    void reviewSkipLockedMustReachTheFirstFreeTaskBeyondTheCandidateWindow() throws Exception {
        long busy = createFairUser(16);
        for (int i = 0; i < 16; i++) queueFairTask(busy, "locked-" + i, true);
        long free = queueFairTask(user, "available", false);
        try (var blocker = source.getConnection()) {
            blocker.setAutoCommit(false);
            try (var stmt = blocker.prepareStatement("SELECT task_id FROM creation_task FORCE INDEX (uk_task_request) WHERE user_id=? FOR UPDATE")) {
                stmt.setLong(1, busy);
                stmt.executeQuery().close();
                assertEquals(1, db.queryForList("SELECT task_id FROM creation_task WHERE task_id=? FOR UPDATE SKIP LOCKED", free).size());
                var claim = CompletableFuture.supplyAsync(queue::next).get(5, TimeUnit.SECONDS);
                System.out.printf("V3A locked head: claimed=%s occupied=%d%n", claim != null, occupied());
                assertNotNull(claim, "A ready task and two free slots remain");
                assertEquals(free, claim.task());
            } finally {
                blocker.rollback();
            }
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans={true,false})
    void reviewExpiredWhileWaitingForSlotMustNotUseDispatchProgress(boolean fair) throws Exception {
        var worker = new TaskQueue(db, tx, credits, budget, fixedConcurrency, 3, wan, fair,64);
        CompletableFuture<TaskQueue.Claim> result;
        long task = queueFairTask(user, "waiting-for-slot", true);
        try (var blocker = source.getConnection()) {
            blocker.setAutoCommit(false);
            try (var stmt = blocker.createStatement()) {
                stmt.executeQuery("SELECT slot_no FROM provider_slot WHERE provider_id=401 FOR UPDATE").close();
                result = CompletableFuture.supplyAsync(worker::next);
                Thread.sleep(150);
                long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                while (!db.queryForList("SELECT task_id FROM creation_task WHERE task_id=? FOR UPDATE SKIP LOCKED", task).isEmpty()) {
                    assertTrue(System.nanoTime() < end, "Worker did not acquire the task lock");
                    Thread.sleep(30);
                }
                long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);
                while (!db.queryForObject("SELECT created_at+INTERVAL 3 SECOND<=UTC_TIMESTAMP(3) FROM creation_task WHERE task_id=?",
                        Boolean.class,task)) {
                    assertTrue(System.nanoTime()<deadline,"Database queue deadline was not reached");
                    Thread.sleep(50);
                }
                assertFalse(result.isDone());
            } finally {
                blocker.rollback();
            }
        }
        var claim = result.get(5, TimeUnit.SECONDS);
        assertNull(claim, "Queue deadline elapsed before the slot could be reserved");
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM task_attempt",Integer.class));
        assertEquals(0L,db.queryForObject("SELECT COALESCE(SUM(next_position),0) FROM creation_dispatch_user",Long.class));
        assertEquals(0,occupied());
        assertEquals(1,worker.expireQueued());
        checkBalance(10, 0);
    }

}
