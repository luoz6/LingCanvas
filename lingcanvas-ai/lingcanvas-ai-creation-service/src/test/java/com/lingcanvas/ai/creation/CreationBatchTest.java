package com.lingcanvas.ai.creation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lingcanvas.ai.creation.api.ApiException;
import com.lingcanvas.ai.creation.api.CreationApiErrors;
import com.lingcanvas.ai.outbox.LocalEvents;
import com.lingcanvas.ai.trade.Trade;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipInputStream;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.server.ResponseStatusException;

import static com.lingcanvas.ai.trade.Trade.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.AdditionalMatchers.aryEq;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@EnabledIfEnvironmentVariable(named = "AI_CREATION_TEST_PORT", matches = "[0-9]+")
class CreationBatchTest {
    private static final long USER = 804516;
    private final DriverManagerDataSource source = new DriverManagerDataSource(
            "jdbc:mysql://127.0.0.1:" + System.getenv("AI_CREATION_TEST_PORT") + "/ai_creation_db"
                    + "?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&allowPublicKeyRetrieval=true&useSSL=false",
            "task_test", System.getenv("AI_CREATION_TEST_PASSWORD"));
    private final JdbcTemplate db = new JdbcTemplate(source);
    private final TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(source));
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    private final WanClient wan = new WanClient(json, new OkHttpClient.Builder().addInterceptor(chain -> {
        throw new AssertionError("Unexpected paid request");
    }), "test", "fixture", USER, 20, 280);
    private final CreationQuotes quotes = new CreationQuotes(db, wan);
    private final TemplatePreviews previews = new TemplatePreviews(new TemplateCatalog(db, json), quotes, db, json);
    private final TaskCredits credits = new TaskCredits(db);
    private final LocalEvents events = mock(LocalEvents.class);
    private final CreationAdmission admission = admission(true);
    private final CreationBatches batches = new CreationBatches(db, admission, previews);
    private final CreationTaskController single = new CreationTaskController(db,tx,credits,quotes,admission);

    @AfterEach
    void cleanUp() {
        for (long user = USER; user <= USER + 2; user++) cleanUser(user);
        db.update("DELETE FROM budget_daily WHERE scope_id BETWEEN ? AND ? OR scope_type IN ('PLATFORM','PROVIDER')", USER, USER + 2);
        db.update("UPDATE wan_trial SET accepted=0,estimated_fen=0 WHERE provider_id=402");
        db.update("DELETE FROM provider_slot WHERE provider_id=402 AND slot_no>1");
        db.update("UPDATE ai_provider SET concurrency_limit=2 WHERE provider_id=401");
        db.update("UPDATE ai_provider SET concurrency_limit=1 WHERE provider_id=402");
        db.update("UPDATE ai_model SET current_pricing_version=1 WHERE model_id=301");
        db.update("DELETE FROM ai_model_pricing WHERE model_id=301 AND pricing_version=2");
        db.update("UPDATE model_dispatch_control SET dispatch_scope='PROVIDER' WHERE control_id=1");
        db.update("DELETE FROM ai_model_route WHERE model_id=301 AND provider_id=403");
        db.update("DELETE FROM provider_slot WHERE provider_id=403");
        db.update("DELETE FROM provider_runtime WHERE provider_id=403");
        db.update("DELETE FROM ai_provider WHERE provider_id=403");
    }

    private void cleanUser(long USER) {
        db.update("DELETE FROM creation_batch_item WHERE batch_id IN (SELECT batch_id FROM creation_batch WHERE user_id=?)", USER);
        db.update("DELETE FROM creation_batch WHERE user_id=?", USER);
        db.update("DELETE FROM live_user_slot WHERE user_id=?", USER);
        db.update("UPDATE provider_slot SET status='FREE',task_id=NULL,attempt_id=NULL,occupied_at=NULL,isolated_until=NULL WHERE task_id IN (SELECT task_id FROM creation_task WHERE user_id=?)", USER);
        db.update("DELETE FROM model_cost_ledger WHERE attempt_id IN (SELECT attempt_id FROM task_attempt a JOIN creation_task t ON t.task_id=a.task_id WHERE t.user_id=?)", USER);
        db.update("DELETE FROM wan_submission WHERE attempt_id IN (SELECT attempt_id FROM task_attempt a JOIN creation_task t ON t.task_id=a.task_id WHERE t.user_id=?)", USER);
        db.update("DELETE FROM wan_receipt WHERE attempt_id IN (SELECT attempt_id FROM task_attempt a JOIN creation_task t ON t.task_id=a.task_id WHERE t.user_id=?)", USER);
        db.update("DELETE FROM task_delivery WHERE attempt_id IN (SELECT attempt_id FROM task_attempt a JOIN creation_task t ON t.task_id=a.task_id WHERE t.user_id=?)", USER);
        db.update("DELETE FROM asset WHERE owner_id=?", USER);
        db.update("DELETE FROM task_attempt WHERE task_id IN (SELECT task_id FROM creation_task WHERE user_id=?)", USER);
        db.update("DELETE FROM outbox_event WHERE biz_id IN (SELECT CAST(task_id AS CHAR) FROM creation_task WHERE user_id=?)", USER);
        db.update("DELETE FROM credit_ledger WHERE user_id=?", USER);
        db.update("DELETE FROM creation_task WHERE user_id=?", USER);
        db.update("DELETE FROM credit_account WHERE user_id=?", USER);
        db.update("DELETE FROM creation_admission WHERE user_id=?", USER);
        db.update("DELETE FROM creation_dispatch_user WHERE user_id=?", USER);
    }

    @Test
    void batchPreviewBindsPolicyAndVersionBeforeFrozenItemsAreWritten() {
        fund(100);
        db.update("UPDATE model_dispatch_control SET dispatch_scope='MODEL' WHERE control_id=1");
        db.update("INSERT INTO ai_provider(provider_id,name,status,concurrency_limit) VALUES (403,'test demo','ACTIVE',1)");
        db.update("INSERT INTO provider_slot(provider_id,slot_no) VALUES (403,1)");
        db.update("INSERT INTO provider_runtime(provider_id,baseline_ms,estimated_micros) VALUES (403,6000,3)");
        db.update("INSERT INTO ai_model_route(model_id,provider_id,upstream_model,priority,status) VALUES (301,403,'demo-illustration-v1',2,'ACTIVE')");
        var scope=new DispatchScope(db,"MODEL");
        var routing=new ProviderRouting(db,source,json,new WanConcurrency(db,false,8,30),wan,"ACTIVE","AUTO","AUTO","403",scope);
        var activeQuotes=new CreationQuotes(db,wan,routing);
        var activePreviews=new TemplatePreviews(new TemplateCatalog(db,json),activeQuotes,db,json);
        var activeAdmission=new CreationAdmission(db,tx,events,credits,wan,json,64,3,5,true,false,scope);
        var activeBatches=new CreationBatches(db,activeAdmission,activePreviews);
        var model=activePreviews.models(USER,"1001",2).get(0);
        var fields=Map.of("subject","白瓷杯");
        var styles=List.of("warm","daylight");
        var version=model.capabilityVersion();
        var requested=new TemplateController.PreviewInput("1001",2L,"301",fields,styles,null,"ECONOMY",version);
        var estimate=activePreviews.preview(USER,requested);
        var mismatch=new BatchController.Input("1001",2L,"301",fields,styles,null,estimate.pricingVersion(),
                estimate.previewHash(),"FAST",version);
        assertEquals("PREVIEW_CHANGED",assertThrows(ApiException.class,
                () -> activeBatches.submit(USER,"safe-batch-route",mismatch)).code());
        balance(100,0,0);
        var confirmed=new BatchController.Input("1001",2L,"301",fields,styles,null,estimate.pricingVersion(),
                estimate.previewHash(),"ECONOMY",version);
        var accepted=activeBatches.submit(USER,"safe-batch-route",confirmed);
        assertEquals(2,count("SELECT COUNT(*) FROM creation_task WHERE user_id=? AND routing_policy='ECONOMY' AND capability_version=?",USER,version));
        assertEquals(estimate.totalCredits(),accepted.totalCredits());
        db.update("UPDATE ai_provider SET status='PAUSED' WHERE provider_id=403");
        assertEquals(accepted,activeBatches.submit(USER,"safe-batch-route",confirmed));
        assertEquals("CAPABILITY_CHANGED",assertThrows(ApiException.class,
                () -> activeBatches.submit(USER,"fresh-stale-batch",confirmed)).code());
        balance(100-estimate.totalCredits(),estimate.totalCredits(),0);
    }

    @Test
    void freezesOnceAndArchivesTwoSuccessesAndAllThreeStatuses() throws Exception {
        fund(100);
        var accepted = batches.submit(USER, "try-3", preview("301", "warm", "daylight", "minimal"));
        balance(70, 30, 0);
        assertEquals(3, count("SELECT COUNT(*) FROM credit_ledger WHERE user_id=? AND action='FREEZE'", USER));
        assertEquals(3, count("SELECT COUNT(*) FROM outbox_event WHERE topic=?", READY));
        assertEquals(3, batches.detail(USER, accepted.batchId()).pending());
        assertThrows(ApiException.class, () -> batches.detail(USER + 1, accepted.batchId()));
        assertThrows(ApiException.class, () -> batches.byRequest(USER + 1, "try-3"));
        var queue = queue(2);
        db.update("UPDATE creation_task SET next_run_at='2000-01-01' WHERE user_id=?", USER);
        byte[] png = new byte[ImagePayload.MAX_BYTES];
        var digest = TaskDispatcher.sha256(png);
        for (int index = 0; index < 3; index++) {
            var claim = queue.next();
            assertNotNull(claim);
            if (index == 2) {
                queue.failClaim(claim, "SUBMITTING", TaskFailure.GENERATION_FAILED);
            } else {
                assertTrue(queue.stage(claim, png, digest));
                assertTrue(queue.verified(claim));
                queue.finish(claim, "DELIVERING", digest);
            }
        }
        var detail = batches.detail(USER, accepted.batchId());
        assertEquals("PARTIAL", detail.status());
        assertEquals(2, detail.succeeded());
        assertEquals(1, detail.failed());
        assertEquals(0, detail.pending());
        assertEquals(20, detail.consumedCredits());
        assertEquals(10, detail.releasedCredits());
        assertEquals(0, detail.frozenCredits());
        balance(80, 0, 20);
        var store = mock(PrivateAssetStore.class);
        when(store.length(anyString())).thenAnswer(call -> {
            assertFalse(TransactionSynchronizationManager.hasResource(source));
            return (long) png.length;
        });
        when(store.readVerified(anyString(), aryEq(digest))).thenReturn(png);
        var archive = new BatchArchiveController(batches, store, db, json, new SimpleMeterRegistry());
        var mvc = mvc(archive);
        try {
            mvc.perform(get(archivePath(accepted)).header(Trade.USER, USER + 1))
                    .andExpect(status().isNotFound());
            mvc.perform(get(archivePath(accepted))).andExpect(status().isUnauthorized());
            var result = requestArchive(mvc, accepted, USER);
            byte[] zip = mvc.perform(asyncDispatch(result)).andExpect(status().isOk())
                    .andExpect(content().contentType("application/zip")).andReturn().getResponse().getContentAsByteArray();
            try (var entries = new ZipInputStream(new ByteArrayInputStream(zip))) {
                for (String name : detail.items().stream().filter(item -> item.assetId() != null)
                        .map(item -> String.format("%02d.png", item.index() + 1)).toList()) {
                    assertEquals(name, entries.getNextEntry().getName());
                    assertArrayEquals(png, entries.readAllBytes());
                }
                assertEquals("manifest.json", entries.getNextEntry().getName());
                var manifest = json.readTree(entries.readAllBytes());
                assertEquals("PARTIAL", manifest.get("status").asText());
                assertEquals(3, manifest.get("items").size());
                assertEquals(2, manifest.get("succeeded").asInt());
                assertEquals(1, manifest.get("failed").asInt());
                assertNull(entries.getNextEntry());
            }
            var disconnectedClient = MockMvcBuilders.standaloneSetup(archive).addFilters((request, response, chain) ->
                    chain.doFilter(request, new HttpServletResponseWrapper((HttpServletResponse) response) {
                        @Override public void flushBuffer() throws IOException {
                            super.flushBuffer();
                            throw new IOException("client disconnected after receiving first image");
                        }
                    })).build();
            var interrupted = requestArchive(disconnectedClient, accepted, USER);
            assertInstanceOf(IOException.class, interrupted.getAsyncResult(10_000));
            assertTrue(interrupted.getResponse().isCommitted());
            try (var entries = new ZipInputStream(new ByteArrayInputStream(interrupted.getResponse().getContentAsByteArray()))) {
                assertTrue(entries.getNextEntry().getName().endsWith(".png"));
                assertArrayEquals(png, entries.readAllBytes());
                assertNull(entries.getNextEntry());
            }
            reset(store);
            when(store.length(anyString())).thenReturn((long) png.length, (long) png.length + 1);
            mvc.perform(asyncDispatch(requestArchive(mvc, accepted, USER))).andExpect(status().isPayloadTooLarge())
                    .andExpect(jsonPath("$.code").value("ARCHIVE_TOO_LARGE"));
            verify(store, never()).readVerified(anyString(), any());
        } finally {
            archive.stop();
        }
    }

    @Test
    void paginatesAllOwnedAssetsAndExposesOnlyRecipeFields() {
        fund(100);
        var firstBatch = batches.submit(USER, "history-first", preview("301", "warm", "daylight"));
        var secondBatch = batches.submit(USER, "history-second", preview("301", "studio"));
        db.update("UPDATE creation_batch SET created_at='2026-01-01 00:00:00.123' WHERE user_id=?", USER);
        for (int index = 1; index <= 56; index++) {
            db.update("""
                    INSERT INTO creation_task(task_id,user_id,request_id,payload_hash,model_id,pricing_version,params,cost_credits,status)
                    VALUES (?,?,?,REPEAT('0',32),301,1,'{"prompt":"旧作品","width":768,"height":768,"workspace":"private"}',10,'SUCCEEDED')
                    """, index, USER, "history-" + index);
            db.update("""
                    INSERT INTO asset(asset_id,task_id,attempt_id,owner_id,image_index,object_key,digest,created_at)
                    VALUES (?,?,?,?,0,?,REPEAT('0',32),'2026-01-01 00:00:00.123')
                    """, index,index,index,USER,"history/" + index);
        }
        var history = new CreationHistory(db, "history-test");
        var page = history.assets(USER, null, 50);
        assertEquals(50, page.items().size());
        assertEquals("56", page.items().get(0).assetId());
        assertEquals("7", page.items().get(49).assetId());
        var tail = history.assets(USER, page.nextCursor(), 50);
        assertEquals(List.of("6", "5", "4", "3", "2", "1"), tail.items().stream().map(CreationHistory.Asset::assetId).toList());
        assertNull(tail.nextCursor());
        var position = page.nextCursor();
        assertEquals("INVALID_CURSOR", assertThrows(ApiException.class, () -> history.assets(USER + 1, position, 50)).code());
        assertEquals("INVALID_CURSOR", assertThrows(ApiException.class, () -> history.batches(USER, position, 50)).code());
        var tampered = (position.startsWith("A") ? "B" : "A") + position.substring(1);
        assertEquals("INVALID_CURSOR", assertThrows(ApiException.class, () -> history.assets(USER, tampered, 50)).code());
        assertThrows(ApiException.class, () -> history.assets(USER, null, 51));
        var summaries = history.batches(USER, null, 1);
        var sortedBatches = List.of(firstBatch, secondBatch).stream()
                .sorted(java.util.Comparator.comparingLong((CreationBatches.Accepted batch) -> id(batch.batchId())).reversed()).toList();
        assertEquals(sortedBatches.get(0).batchId(), summaries.items().get(0).batchId());
        assertEquals(sortedBatches.get(0).totalCredits(), summaries.items().get(0).frozenCredits());
        assertEquals(sortedBatches.get(1).batchId(), history.batches(USER, summaries.nextCursor(), 1).items().get(0).batchId());
        var recipe = history.assetRecipe(USER, "1");
        assertEquals("1", recipe.taskId());
        assertEquals("旧作品", recipe.recipe().prompt());
        assertEquals(768, recipe.recipe().width());
        assertFalse(json.valueToTree(recipe.recipe()).has("workspace"));
        assertEquals("warm", history.recipe(USER, firstBatch.items().get(0).taskId()).style());
        assertEquals(404, assertThrows(ResponseStatusException.class, () -> history.recipe(USER + 1, "1")).getStatusCode().value());
        assertEquals(404, assertThrows(ResponseStatusException.class, () -> history.assetRecipe(USER + 1, "1")).getStatusCode().value());
        var input = new CreationTaskController.TaskInput("301", 1, "复用", 768, 768, recipe.taskId());
        var reused = single.submit(USER, "recipe-source", input);
        assertEquals(recipe.taskId(), history.recipe(USER, reused.taskId()).sourceTaskId());
        assertEquals(reused, single.submit(USER, "recipe-source", input));
        assertThrows(ResponseStatusException.class, () -> single.submit(USER + 1, "recipe-cross-user", input));
    }

    @Test
    void unknownBatchRefundAndLateSuccessNeverChargeAgain(@org.junit.jupiter.api.io.TempDir java.nio.file.Path journal) throws Exception {
        fund(100);
        var remote = spy(wan);
        var budget = new CostBudget(db,2_800_000,2_800_000,20);
        var worker = new TaskQueue(db,tx,credits,budget,new WanConcurrency(db,false,8,30),300,remote,true,2);
        var receipts = new WanReceipts(db,tx,journal.toString());
        var attempts = new WanAttempts(worker,remote,db,tx,receipts,budget,86400);
        var accepted = batches.submit(USER,"unknown-batch",preview("301","warm","daylight","minimal"));
        // Three remote items exercise aggregation beyond the remote public batch-size limit of two.
        db.update("UPDATE creation_task SET model_id=302,params=JSON_SET(params,'$.workspace',?) WHERE user_id=?",wan.workspace,USER);
        makeReady();
        for (int index=0; index<3; index++) {
            var claim=worker.next();
            assertNotNull(claim);
            String upstream="batch-wan-"+claim.attempt();
            doReturn(new WanClient.Receipt(upstream,null,false)).when(remote).submit(anyString(),any());
            attempts.submit(claim);
            db.update("UPDATE creation_task SET lease_until='2000-01-01' WHERE task_id=?",claim.task());
            var poll=worker.next();
            doReturn(new WanClient.Result(index==0 ? "SUCCEEDED" : index==1 ? "FAILED" : "UNKNOWN",
                    index==0 ? "signed" : null,null,1)).when(remote).poll(upstream);
            boolean deliver=attempts.poll(poll);
            if (index==0) {
                assertTrue(deliver);
                finishImage(worker,poll);
            }
        }
        var unresolved=batches.detail(USER,accepted.batchId());
        assertEquals("VERIFYING",unresolved.status());
        assertEquals(1,unresolved.pending());
        balance(80,10,10);
        db.update("UPDATE wan_submission SET authorized_at=UTC_TIMESTAMP(3)-INTERVAL 2 DAY");
        db.update("UPDATE provider_slot SET isolated_until='2000-01-01' WHERE status='ISOLATED'");
        var scanner=new WanIsolation(worker,attempts,remote,db,tx);
        scanner.scan();
        var refunded=batches.detail(USER,accepted.batchId());
        assertEquals("PARTIAL",refunded.status());
        assertEquals(2,refunded.failed());
        balance(90,0,10);
        doReturn(new WanClient.Result("SUCCEEDED","late",null,1)).when(remote).poll(anyString());
        db.update("UPDATE provider_slot SET isolated_until='2000-01-01' WHERE status='ISOLATED'");
        scanner.scan();
        assertEquals(refunded,batches.detail(USER,accepted.batchId()));
        balance(90,0,10);
        assertEquals(3,count("SELECT COUNT(*) FROM credit_ledger WHERE user_id=? AND action IN ('CONSUME','RELEASE')",USER));
        assertEquals(1,count("SELECT COUNT(*) FROM wan_submission WHERE reason='AFTER_REFUND_SUCCEEDED'"));
        assertEquals(1,count("""
                SELECT COUNT(*) FROM model_cost_ledger l JOIN task_attempt a ON a.attempt_id=l.attempt_id
                  JOIN creation_task t ON t.task_id=a.task_id WHERE t.user_id=? AND l.status='PENDING_REVIEW'
                """,USER));
        verify(remote,never()).download(anyString());
        assertNull(worker.next());
    }

    @Test
    void cancelRacesClaimAndRemainsSafeAfterWorkerRestart() throws Exception {
        fund(100);
        var accepted = batches.submit(USER, "cancel-race", preview("301", "warm", "daylight", "minimal"));
        makeReady();
        var worker = queue(1);
        var preclaimed = worker.next();
        assertNotNull(preclaimed);
        var pool = Executors.newFixedThreadPool(2);
        var start = new CountDownLatch(1);
        try {
            var competingClaim = pool.submit(() -> { start.await(); return worker.next(); });
            var cancel = pool.submit(() -> { start.await(); return new BatchController(batches, credits, tx).cancel(USER, accepted.batchId()); });
            start.countDown();
            var raceClaim = competingClaim.get(10, TimeUnit.SECONDS);
            cancel.get(10, TimeUnit.SECONDS);
            var restarted = queue(1);
            var controller = new BatchController(new CreationBatches(db, admission(false), previews), credits, tx);
            var snapshot = controller.cancel(USER, accepted.batchId()).getBody();
            assertEquals(snapshot, controller.cancel(USER, accepted.batchId()).getBody());
            assertEquals(raceClaim == null ? 2 : 1, snapshot.cancelled());
            db.update("UPDATE creation_task SET lease_until='2000-01-01' WHERE user_id=? AND status='SUBMITTING'", USER);
            for (int i = 0; i < snapshot.pending(); i++) {
                var recovered = restarted.next();
                assertNotNull(recovered);
                assertTrue(recovered.task() == preclaimed.task() || raceClaim != null && recovered.task() == raceClaim.task());
                finishImage(restarted, recovered);
            }
            assertNull(restarted.next());
            assertEquals(3, count("SELECT COUNT(*) FROM credit_ledger WHERE user_id=? AND action IN ('RELEASE','CONSUME')",USER));
            balance(100 - snapshot.pending() * 10L, 0, snapshot.pending() * 10L);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void competingWorkersShareOneSlotAndScheduleNewOwnersBeforeTheSixthImage() throws Exception {
        fund(100);
        db.update("UPDATE ai_provider SET concurrency_limit=1 WHERE provider_id=401");
        for (int i = 1; i <= 2; i++) db.update("INSERT INTO credit_account(user_id,available,granted) VALUES (?,100,100)", USER + i);
        batches.submit(USER, "fair-a", preview("301", "warm", "daylight", "minimal", "studio", "editorial", "contrast"));
        makeReady();
        var one = queue(1);
        var two = queue(1);
        var first = one.next();
        assertNotNull(first);
        assertEquals(USER, first.user());
        var input = new CreationTaskController.TaskInput("301",1,"fair",768,768);
        single.submit(USER + 1, "fair-b", input);
        single.submit(USER + 2, "fair-c", input);
        makeReady();
        long clock = count("SELECT virtual_position FROM creation_dispatch_clock WHERE provider_id=401");
        assertNull(two.next());
        assertEquals(clock, count("SELECT virtual_position FROM creation_dispatch_clock WHERE provider_id=401"));
        finishImage(one, first);
        var order = new ArrayList<Long>();
        order.add(first.user());
        var pool = Executors.newFixedThreadPool(2);
        try {
            for (int i = 0; i < 7; i++) {
                var start = new CountDownLatch(1);
                var left = pool.submit(() -> { start.await(); return one.next(); });
                var right = pool.submit(() -> { start.await(); return two.next(); });
                start.countDown();
                var a = left.get(10, TimeUnit.SECONDS);
                var b = right.get(10, TimeUnit.SECONDS);
                assertTrue((a == null) != (b == null));
                var winner = a != null ? a : b;
                order.add(winner.user());
                finishImage(a != null ? one : two, winner);
            }
        } finally {
            pool.shutdownNow();
        }
        int lastA = order.lastIndexOf(USER);
        assertTrue(order.indexOf(USER + 1) < lastA && order.indexOf(USER + 2) < lastA);
        assertEquals(8, count("SELECT COUNT(*) FROM credit_ledger WHERE user_id BETWEEN ? AND ? AND action='CONSUME'", USER, USER + 2));
        System.out.println("V4-10 claim sequence: " + order.stream().map(user -> String.valueOf((char) ('A' + user - USER))).toList());
    }

    @Test
    void retriesAWorkerClaimAfterMysqlDeadlockWithoutDuplicatingTheAttempt() {
        fund(100);
        var accepted = single.submit(USER,"claim-retry",new CreationTaskController.TaskInput("301",1,"测试",768,768));
        makeReady();
        var contended = spy(new JdbcTemplate(source));
        doThrow(new org.springframework.dao.CannotAcquireLockException("deadlock fixture",
                new java.sql.SQLTransactionRollbackException("fixture","40001",1213))).doCallRealMethod()
                .when(contended).queryForObject(contains("FROM creation_dispatch_clock"),eq(Long.class),eq(401L));
        var worker = new TaskQueue(contended,tx,credits,new CostBudget(db,2_800_000,2_800_000,20),
                new WanConcurrency(db,false,8,30),300,wan,true,2);
        assertEquals(id(accepted.taskId()),worker.next().task());
        assertEquals(1,count("SELECT COUNT(*) FROM task_attempt WHERE task_id=?",id(accepted.taskId())));
        balance(90,10,0);
    }

    @Test
    void archiveRejectsOverCapacityAndReleasesWorkersAfterStorageFailure() throws Exception {
        fund(100);
        for (int i = 1; i <= 2; i++) db.update("INSERT INTO credit_account(user_id,available,granted) VALUES (?,100,100)", USER + i);
        var input = preview("301", "warm");
        var first = batches.submit(USER, "archive-a", input);
        var second = batches.submit(USER + 1, "archive-b", input);
        var third = batches.submit(USER + 2, "archive-c", input);
        var store = mock(PrivateAssetStore.class);
        var archive = new BatchArchiveController(batches, store, db, json, new SimpleMeterRegistry());
        var mvc = mvc(archive);
        var inStorage = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        try {
            mvc.perform(get(archivePath(first)).header(Trade.USER, USER)).andExpect(status().isConflict());
            makeReady();
            var worker = queue(1);
            for (int i = 0; i < 3; i++) finishImage(worker, worker.next());
            when(store.length(anyString())).thenAnswer(call -> {
                inStorage.countDown();
                if (!release.await(10, TimeUnit.SECONDS)) throw new IOException("fixture timed out");
                throw new IOException("fixture disconnected");
            });
            var one = requestArchive(mvc, first, USER);
            assertArchiveBusy(mvc, mvc.perform(get(archivePath(first)).header(Trade.USER, USER)).andReturn());
            var two = requestArchive(mvc, second, USER + 1);
            assertTrue(inStorage.await(10, TimeUnit.SECONDS));
            assertArchiveBusy(mvc, mvc.perform(get(archivePath(third)).header(Trade.USER, USER + 2)).andReturn());
            release.countDown();
            for (var pending : List.of(one, two)) {
                mvc.perform(asyncDispatch(pending)).andExpect(status().isServiceUnavailable())
                        .andExpect(jsonPath("$.code").value("ARCHIVE_STORAGE_UNAVAILABLE"));
            }
            reset(store);
            when(store.length(anyString())).thenReturn(1L);
            when(store.readVerified(anyString(), any())).thenReturn(new byte[]{1});
            mvc.perform(asyncDispatch(requestArchive(mvc, first, USER))).andExpect(status().isOk());
            mvc.perform(asyncDispatch(requestArchive(mvc, third, USER + 2))).andExpect(status().isOk());
            balance(90, 0, 10);
        } finally {
            release.countDown();
            archive.stop();
        }
    }

    private static void assertArchiveBusy(MockMvc mvc, MvcResult result) throws Exception {
        if (result.getRequest().isAsyncStarted()) {
            mvc.perform(asyncDispatch(result)).andExpect(status().isTooManyRequests())
                    .andExpect(header().string("Retry-After", "2")).andExpect(jsonPath("$.code").value("ARCHIVE_BUSY"));
            return;
        }
        assertEquals(429, result.getResponse().getStatus());
        assertEquals("2", result.getResponse().getHeader("Retry-After"));
    }

    private static MockMvc mvc(BatchArchiveController archive) {
        return MockMvcBuilders.standaloneSetup(archive).setControllerAdvice(new CreationApiErrors()).build();
    }

    private static String archivePath(CreationBatches.Accepted batch) {
        return "/api/batches/" + batch.batchId() + "/archive";
    }

    private static MvcResult requestArchive(MockMvc mvc, CreationBatches.Accepted batch, long user) throws Exception {
        return mvc.perform(get(archivePath(batch)).header(Trade.USER, user)).andExpect(request().asyncStarted()).andReturn();
    }

    private void makeReady() {
        db.update("UPDATE creation_task SET next_run_at='2000-01-01' WHERE user_id BETWEEN ? AND ?", USER, USER + 2);
    }

    private static void finishImage(TaskQueue queue, TaskQueue.Claim claim) {
        assertNotNull(claim);
        byte[] png = {1};
        byte[] digest = TaskDispatcher.sha256(png);
        assertTrue(queue.stage(claim, png, digest));
        assertTrue(queue.verified(claim));
        queue.finish(claim, "DELIVERING", digest);
    }

    @Test
    void rejectedBalanceAndSecondEventRollBackEveryWriteIncludingTrial() {
        fund(10);
        var local = preview("301", "warm", "daylight", "minimal");
        var remote = preview("302", "warm", "daylight");
        assertEquals("INSUFFICIENT_CREDITS", assertThrows(ResponseStatusException.class,
                () -> batches.submit(USER, "local-poor", local)).getReason());
        assertEquals("INSUFFICIENT_CREDITS", assertThrows(ResponseStatusException.class,
                () -> batches.submit(USER, "wan-poor", remote)).getReason());
        assertEmpty();
        balance(10, 0, 0);
        db.update("UPDATE credit_account SET granted=100,available=100 WHERE user_id=?", USER);
        var calls = new AtomicInteger();
        recordEvents(calls, 2);
        assertThrows(IllegalStateException.class, () -> batches.submit(USER, "event-rollback", remote));
        assertEquals(2, calls.get());
        assertEmpty();
        balance(100, 0, 0);
        db.update("UPDATE wan_trial SET accepted=19,estimated_fen=0 WHERE provider_id=402");
        assertEquals("TRIAL_LIMIT", assertThrows(ResponseStatusException.class,
                () -> batches.submit(USER, "wan-count", remote)).getReason());
        db.update("UPDATE wan_trial SET accepted=0,estimated_fen=266 WHERE provider_id=402");
        assertEquals("TRIAL_LIMIT", assertThrows(ResponseStatusException.class,
                () -> batches.submit(USER, "wan-budget", remote)).getReason());
        assertEquals(266, count("SELECT estimated_fen FROM wan_trial WHERE provider_id=402"));
        assertEmpty();
    }

    @Test
    void twentyConcurrentRetriesReplayAfterPriceChangesAndWhileDisabled() throws Exception {
        fund(100);
        var input = preview("301", "warm", "daylight", "minimal");
        var pool = Executors.newFixedThreadPool(20);
        var start = new CountDownLatch(1);
        var futures = new ArrayList<java.util.concurrent.Future<CreationBatches.Accepted>>();
        try {
            for (int index = 0; index < 20; index++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return batches.submit(USER, "same-batch", input);
                }));
            }
            start.countDown();
            var results = new HashSet<CreationBatches.Accepted>();
            for (var call : futures) results.add(call.get(20, TimeUnit.SECONDS));
            assertEquals(1, results.size());
            var saved = results.iterator().next();
            db.update("INSERT INTO ai_model_pricing(model_id,pricing_version,cost_credits,effective_at) VALUES (301,2,11,UTC_TIMESTAMP(3))");
            db.update("UPDATE ai_model SET current_pricing_version=2 WHERE model_id=301");
            assertEquals(saved, batches.byRequest(USER, "same-batch"));
            var disabled = new CreationBatches(db, admission(false), previews);
            assertEquals(saved, disabled.submit(USER, "same-batch", input));
            assertEquals("BATCH_DISABLED", assertThrows(ApiException.class,
                    () -> disabled.submit(USER, "brand-new", input)).code());
            assertEquals("PRICE_CHANGED", assertThrows(ApiException.class,
                    () -> batches.submit(USER, "old-quote", input)).code());
            var changed = preview("301", "minimal", "warm", "daylight");
            assertEquals("IDEMPOTENCY_CONFLICT", assertThrows(ResponseStatusException.class,
                    () -> batches.submit(USER, "same-batch", changed)).getReason());
            balance(70, 30, 0);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void sharesPerUserBacklogBetweenSingleAndBatchAndReturnsTheOriginalAtCapacity() throws Exception {
        fund(300);
        var six = preview("301", "warm", "daylight", "minimal", "studio", "editorial", "contrast");
        var five = preview("301", "warm", "daylight", "minimal", "studio", "editorial");
        var first = batches.submit(USER, "a", six);
        batches.submit(USER, "b", six);
        batches.submit(USER, "c", five);
        assertEquals("BATCH_BACKLOG_LIMIT", assertThrows(ApiException.class,
                () -> batches.submit(USER, "batch-d", five)).code());
        var singleInput = new CreationTaskController.TaskInput("301", 1, "test", null, null);
        var pool = Executors.newFixedThreadPool(2);
        var start = new CountDownLatch(1);
        var one = pool.submit(() -> { start.await(); return single.submit(USER, "s1", singleInput); });
        var two = pool.submit(() -> { start.await(); return single.submit(USER, "s2", singleInput); });
        try {
            start.countDown();
            int accepted = 0;
            for (var result : List.of(one, two)) {
                try { result.get(10, TimeUnit.SECONDS); accepted++; }
                catch (ExecutionException ex) { assertEquals("TASK_BACKLOG_LIMIT", assertInstanceOf(ApiException.class, ex.getCause()).code()); }
            }
            assertEquals(1, accepted);
        } finally {
            pool.shutdownNow();
        }
        assertEquals(first, batches.submit(USER, "a", six));
        single.cancel(USER, first.items().get(0).taskId());
        assertNotNull(single.submit(USER, "s3", singleInput));
        assertEquals(18, count("SELECT COUNT(*) FROM creation_task WHERE user_id=? AND status='QUEUED'", USER));
    }

    @Test
    void preservesLegacySingleDigestAndCountsIsolatedWanAttemptsAgainstTheUserLimit() {
        fund(100);
        var singleInput = new CreationTaskController.TaskInput("301", 1, "legacy", null, null);
        var existing = insertLegacyTask();
        assertEquals(existing, single.submit(USER, "legacy-key", singleInput).taskId());
        db.update("UPDATE ai_provider SET concurrency_limit=3 WHERE provider_id=402");
        db.update("INSERT INTO provider_slot(provider_id,slot_no,status) VALUES (402,2,'FREE'),(402,3,'FREE')");
        var task = new CreationTaskController.TaskInput("302", 1, "test", null, null);
        for (int i = 0; i < 3; i++) single.submit(USER, "wan-" + i, task);
        db.update("UPDATE creation_task SET next_run_at='2000-01-01' WHERE user_id=? AND model_id=302", USER);
        var first = queue(2);
        var second = queue(2);
        var isolated = first.next();
        assertEquals(402, isolated.provider());
        tx.executeWithoutResult(status -> first.isolate(isolated));
        var other = second.next();
        assertEquals(402, other.provider());
        assertNull(first.next());
        assertEquals(2, count("SELECT COUNT(*) FROM live_user_slot WHERE user_id=?", USER));
        tx.executeWithoutResult(status -> first.release(isolated));
        assertEquals(402, second.next().provider());
    }

    private String insertLegacyTask() {
        String old = newId();
        var hash = TaskDispatcher.sha256("""
                {"modelId":"301","pricingVersion":1,"prompt":"legacy","width":768,"height":768}
                """.strip().getBytes(StandardCharsets.UTF_8));
        db.update("""
                INSERT INTO creation_task(task_id,user_id,request_id,payload_hash,model_id,pricing_version,params,cost_credits,status)
                VALUES (?,?,'legacy-key',?,301,1,'{}',10,'CANCELLED')
                """, id(old), USER, hash);
        return old;
    }

    private CreationAdmission admission(boolean enabled) {
        return new CreationAdmission(db, tx, events, credits, wan, json, 18, 3, 5, enabled, true);
    }

    private TaskQueue queue(int limit) {
        return new TaskQueue(db, tx, credits, new CostBudget(db, 2_800_000, 2_800_000, 20),
                new WanConcurrency(db,false,8,30), 300, wan, true, limit);
    }

    private BatchController.Input preview(String model, String... styles) {
        var fields = Map.of("subject", "白瓷杯");
        var input = new TemplateController.PreviewInput("1001", 2L, model, fields, List.of(styles), null);
        var quote = previews.preview(USER, input);
        return new BatchController.Input("1001", 2L, model, fields, List.of(styles), null,
                quote.pricingVersion(), quote.previewHash());
    }

    private void fund(long balance) {
        db.update("INSERT INTO credit_account(user_id,available,granted) VALUES (?,?,?)", USER, balance, balance);
        recordEvents(new AtomicInteger(), -1);
    }

    private void recordEvents(AtomicInteger calls, int failAt) {
        doAnswer(call -> {
            if (calls.incrementAndGet() == failAt) throw new IllegalStateException("Outbox write interrupted");
            String id = UUID.randomUUID().toString();
            db.update("INSERT INTO outbox_event(event_id,topic,biz_id,payload) VALUES (?,?,?,'{}')",
                    id, call.getArgument(0), call.getArgument(1));
            return id;
        }).when(events).append(eq(READY), anyString(), anyString(), any(TaskReady.class), isNull());
    }

    private void assertEmpty() {
        assertEquals(0, count("SELECT COUNT(*) FROM creation_task WHERE user_id=?", USER));
        assertEquals(0, count("SELECT COUNT(*) FROM creation_batch WHERE user_id=?", USER));
        assertEquals(0, count("SELECT COUNT(*) FROM credit_ledger WHERE user_id=?", USER));
        assertEquals(0, count("SELECT COUNT(*) FROM outbox_event WHERE topic=?", READY));
        assertEquals(0, count("SELECT accepted FROM wan_trial WHERE provider_id=402"));
    }

    private long count(String sql, Object... args) {
        return db.queryForObject(sql, Long.class, args);
    }

    private void balance(long available, long frozen, long consumed) {
        var row = db.queryForMap("SELECT available,frozen,consumed FROM credit_account WHERE user_id=?", USER);
        assertEquals(List.of(available, frozen, consumed), List.of(row.get("available"),row.get("frozen"),row.get("consumed")));
    }
}
