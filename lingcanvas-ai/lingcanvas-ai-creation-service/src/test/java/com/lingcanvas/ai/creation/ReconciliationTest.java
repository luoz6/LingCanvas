package com.lingcanvas.ai.creation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lingcanvas.ai.creation.api.ApiException;
import com.lingcanvas.ai.creation.ops.OpsRoles;
import com.lingcanvas.ai.trade.OutboxInspection;
import com.lingcanvas.ai.trade.ReconciliationOrders;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.ResourceAccessException;

import static com.lingcanvas.ai.creation.ReconciliationCases.*;
import static com.lingcanvas.ai.creation.ReconciliationCases.Kind.*;
import static com.lingcanvas.ai.creation.ReconciliationCases.Status.*;
import static com.lingcanvas.ai.creation.ReconciliationSources.Service.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@EnabledIfEnvironmentVariable(named="AI_CREATION_TEST_PORT",matches="[0-9]+")
class ReconciliationTest {
    private static final long ACTOR=930011;
    private static final long ORDER_START=9_007_199_254_741_100L;
    private final JdbcTemplate creation=new JdbcTemplate(source("ai_creation_db"));
    private final JdbcTemplate order=new JdbcTemplate(source("ai_order_db"));
    private final TransactionTemplate tx=new TransactionTemplate(new DataSourceTransactionManager(creation.getDataSource()));
    private final ObjectMapper json=new ObjectMapper().findAndRegisterModules();
    private final OpsRoles roles=new OpsRoles(creation);
    private final OpsWrites writes=new OpsWrites(creation,tx,json,roles,true);
    private final ReconciliationCases cases=new ReconciliationCases(creation,json,tx,new CreationHistory(creation,"isolated"),writes,true);
    private final ReconciliationFacts facts=new ReconciliationFacts(creation,300,86400);
    private final ReconciliationSources remote=mock(ReconciliationSources.class);

    private static DriverManagerDataSource source(String schema) {
        return new DriverManagerDataSource("jdbc:mysql://127.0.0.1:"+System.getenv("AI_CREATION_TEST_PORT")+"/"+schema
                +"?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&allowPublicKeyRetrieval=true&useSSL=false",
                "task_test",System.getenv("AI_CREATION_TEST_PASSWORD"));
    }

    @AfterEach
    void cleanup() {
        order.update("DELETE FROM orders WHERE order_no BETWEEN ? AND ?",ORDER_START,ORDER_START+100);
        creation.update("DELETE FROM reconcile_history");
        creation.update("DELETE FROM reconcile_case");
        creation.update("DELETE FROM reconcile_checkpoint");
        creation.update("DELETE FROM ops_audit WHERE actor_id=?",ACTOR);
        creation.update("DELETE FROM ops_command WHERE actor_id=?",ACTOR);
        creation.update("DELETE FROM ops_role WHERE user_id=?",ACTOR);
    }

    @Test
    void resumesInTheMiddleOfOneMillisecondAndDoesNotAdvanceAfterTimeout() {
        var now=now();
        var updated=now.minusMinutes(8);
        for (int i=0;i<101;i++) {
            order.update("""
                    INSERT INTO orders(order_no,purchase_no,user_id,order_type,snapshot,amount_fen,credits,
                                       status,fulfillment_status,expire_at,paid_at,updated_at)
                    VALUES (?,?,?,'NORMAL',JSON_OBJECT(),100,10,'PAID','PENDING',?,?,?)
                    """,ORDER_START+i,ORDER_START+i,ACTOR,now.plusHours(1),updated,updated);
        }
        var orderFacts=new ReconciliationOrders(order,true);
        when(remote.changes(eq(ORDER),any(),anyString(),any())).thenAnswer(call ->
                orderFacts.changes(call.getArgument(1),Long.parseLong(call.getArgument(2)),call.getArgument(3)));
        when(remote.changes(eq(PAY),any(),anyString(),any())).thenReturn(new ReconciliationOrders.Page(List.of(),false));
        when(remote.orders(eq(PAY),anyList())).thenAnswer(call -> {
            List<String> ids=call.getArgument(1);
            return ids.stream().map(id -> new ReconciliationOrders.Fact(id,100,"PAID",updated,null,null,null,null)).toList();
        });
        when(remote.outbox(any(),any(),any())).thenAnswer(call ->
                new OutboxInspection.Page(List.of(),null,call.getArgument(1)));
        var one=new ReconciliationScanner(creation,tx,remote,facts,cases,false);
        one.scan();
        assertEquals(100,size("reconcile_case"));
        var checkpoint=creation.queryForMap("SELECT scan_until,cursor_at,cursor_id,watermark FROM reconcile_checkpoint WHERE source='ORDER'");
        assertEquals(Long.toString(ORDER_START+99),checkpoint.get("cursor_id"));
        assertNull(checkpoint.get("watermark"));
        doThrow(new ResourceAccessException("Timed out")).when(remote).changes(eq(ORDER),any(),anyString(),any());
        var restart=new ReconciliationScanner(creation,tx,remote,facts,cases,false);
        restart.scan();
        assertEquals(100,size("reconcile_case"));
        assertEquals(checkpoint,creation.queryForMap("SELECT scan_until,cursor_at,cursor_id,watermark FROM reconcile_checkpoint WHERE source='ORDER'"));
        assertNotNull(creation.queryForObject("SELECT watermark FROM reconcile_checkpoint WHERE source='CREATION_FAILED'",LocalDateTime.class));
        doAnswer(call -> orderFacts.changes(call.getArgument(1),Long.parseLong(call.getArgument(2)),call.getArgument(3)))
                .when(remote).changes(eq(ORDER),any(),anyString(),any());
        readyOrder();
        restart.scan();
        assertEquals(101,size("reconcile_case"));
        assertEquals(checkpoint.get("scan_until"),creation.queryForMap("SELECT watermark FROM reconcile_checkpoint WHERE source='ORDER'").get("watermark"));
        readyOrder();
        restart.scan();
        restart.scan();
        assertEquals(101,size("reconcile_case"));
        assertEquals(101,size("reconcile_history"));
        assertEquals(0,creation.queryForObject("SELECT COUNT(*) FROM credit_ledger WHERE user_id=?",Integer.class,ACTOR));
    }

    @Test
    void recordsOnlyDueOutboxAndRequiresTwoConsistentChecksAfterLeaseRecovery() {
        var inspection=new OutboxInspection(creation);
        var time=now();
        String failed="bd0ff111-0000-0000-0000-000000000001";
        String pending="bd0ff111-0000-0000-0000-000000000002";
        String sending="bd0ff111-0000-0000-0000-000000000003";
        String future="bd0ff111-0000-0000-0000-000000000004";
        try {
            insertEvent(failed,"FAILED",time,null);
            insertEvent(pending,"PENDING",time.minusMinutes(11),null);
            insertEvent(sending,"SENDING",time.minusHours(1),time.minusMinutes(10));
            insertEvent(future,"PENDING",time.plusHours(1),null);
            for (var state : OutboxInspection.State.values()) {
                var page=inspection.anomalies(time,state,time.minusDays(2),"");
                assertEquals(1,page.items().size());
                assertFalse(encode(page).contains("private fixture"));
                observe(facts.outbox("CREATION",page.items().get(0),time),time);
            }
            assertEquals(3,size("reconcile_case"));
            long id=creation.queryForObject("SELECT case_id FROM reconcile_case WHERE biz_id=?",Long.class,failed);
            creation.update("INSERT INTO ops_role(user_id,role) VALUES (?,'FINANCE')",ACTOR);
            var input=new Command(1L,"核对投递样本");
            assertEquals(403,assertThrows(ApiException.class,() -> cases.command(ACTOR+1,id,"recheck",input,false)).status().value());
            var requested=cases.command(ACTOR,id,"recheck",input,false);
            assertEquals("CHECKING",requested.status());
            assertEquals(requested,cases.command(ACTOR,id,"recheck",input,false));
            assertEquals(1,creation.queryForObject("SELECT COUNT(*) FROM ops_audit WHERE actor_id=?",Integer.class,ACTOR));
            var stale=cases.claimDue().get(0);
            creation.update("UPDATE reconcile_case SET lease_until=UTC_TIMESTAMP(3)-INTERVAL 1 SECOND WHERE case_id=?",id);
            var active=cases.claimDue().get(0);
            cases.checked(stale,null,true,time.plusSeconds(1),time.plusSeconds(1));
            assertEquals(CHECKING,cases.detail(id).item().status());
            cases.checked(active,null,false,time.plusSeconds(2),time.plusSeconds(2));
            assertEquals(OPEN,cases.detail(id).item().status());
            assertEquals("SOURCE_UNAVAILABLE",cases.detail(id).history().get(0).evidence().get("checkResult"));
            creation.update("UPDATE outbox_event SET state='SENT' WHERE event_id=?",failed);
            var sent=inspection.lookup(new OutboxInspection.Lookup(List.of(failed))).get(0);
            assertNull(facts.outbox("CREATION",sent,time));
            due(id);
            check(time.plusMinutes(1));
            assertEquals(OPEN,cases.detail(id).item().status());
            due(id);
            check(time.plusMinutes(2));
            assertEquals(RESOLVED,cases.detail(id).item().status());
            observe(facts.outbox("CREATION",new OutboxInspection.Event(failed,"fixture","biz","FAILED",1,time,null,time),
                    time),time.plusMinutes(3));
            assertEquals(OPEN,cases.detail(id).item().status());
        } finally {
            creation.update("DELETE FROM outbox_event WHERE event_id IN (?,?,?,?)",failed,pending,sending,future);
        }
    }

    @Test
    void tracksGracePeriodAndClassifiesPaymentAndLocalEvidence() {
        var time=now();
        var order=new ReconciliationOrders.Fact("17",100,"PAID",time,"42",10L,"PENDING",time.minusMinutes(1));
        var payment=new ReconciliationOrders.Fact("17",100,"PAID",time,null,null,null,null);
        var waiting=facts.payment(PAID_NO_GRANT,"17",order,payment,null,time);
        assertTrue(waiting.pending());
        assertEquals(time.plusMinutes(4),waiting.next());
        observe(waiting,time);
        assertTrue(cases.list(ACTOR,null,null,null,null,null,20).items().isEmpty());
        var mismatched=new ReconciliationOrders.Fact("17",101,"PAID",time,null,null,null,null);
        assertEquals(MANUAL,facts.payment(PAYMENT_MISMATCH,"17",order,mismatched,null,time).status());
        var terminal=new ReconciliationFacts.Task("20","SUCCEEDED",10,time,null,null,10,0,0);
        assertEquals(MANUAL,facts.task(TASK_LEDGER,terminal,time).status());
        var queued=new ReconciliationFacts.Task("21","QUEUED",10,time.minusMinutes(6),null,null,10,0,0);
        assertEquals(OPEN,facts.task(FROZEN_OVERDUE,queued,time).status());
        var cost=new ReconciliationFacts.Cost("22","21","402",140000,null,"PENDING_REVIEW",time.minusDays(2));
        assertEquals("140000",facts.cost(cost,time).evidence().get("estimatedMicros"));
    }

    @Test
    void identicalAnomalyBreaksHealthyStreakAndOlderEvidenceCannotReopenCase() {
        var time=now();
        var finding=new Finding(new Key(OUTBOX_FAILED,"CREATION","fixture"),OPEN,Map.of("eventState","FAILED"),time);
        observe(finding,time);
        long id=creation.queryForObject("SELECT case_id FROM reconcile_case WHERE biz_id='fixture'",Long.class);
        check(time.plusMinutes(1));
        long version=cases.detail(id).item().version();
        observe(finding,time.plusMinutes(2));
        assertEquals(version,cases.detail(id).item().version());
        due(id);
        check(time.plusMinutes(3));
        assertEquals(OPEN,cases.detail(id).item().status());
        due(id);
        check(time.plusMinutes(4));
        observe(finding,time.plusMinutes(3));
        assertEquals(RESOLVED,cases.detail(id).item().status());
    }

    @Test
    void replaysHistoricalDigestsWhileDisabledAndProjectsAuditStates() throws Exception {
        var time=now();
        observe(new Finding(new Key(OUTBOX_FAILED,"CREATION","fixture"),OPEN,Map.of("eventState","FAILED"),time),time);
        long id=creation.queryForObject("SELECT case_id FROM reconcile_case WHERE biz_id='fixture'",Long.class);
        creation.update("INSERT INTO ops_role(user_id,role) VALUES (?,'FINANCE'),(?,'AUDITOR')",ACTOR,ACTOR);
        var input=new Command(1L,"检查旧摘要");
        var snapshot=new CommandSnapshot(id,1,input.reason());
        assertEquals("{\"caseId\":"+id+",\"version\":1,\"reason\":\"检查旧摘要\"}",json.writeValueAsString(snapshot));
        var disabled=new ReconciliationCases(creation,json,tx,new CreationHistory(creation,"isolated"),writes,false);
        assertFalse(disabled.rechecksEnabled());
        assertEquals("RECHECK_DISABLED",assertThrows(ApiException.class,() -> disabled.command(ACTOR,id,"disabled",input,false)).code());
        assertEquals(OPEN,disabled.detail(id).item().status());
        assertEquals(0,creation.queryForObject("SELECT COUNT(*) FROM ops_command WHERE actor_id=?",Integer.class,ACTOR));
        var result=cases.command(ACTOR,id,"legacy",input,false);
        for (var legacy : snapshot.legacyRequests()) {
            creation.update("UPDATE ops_command SET request_hash=? WHERE actor_id=? AND request_id='legacy'",
                    TaskDispatcher.sha256(json.writeValueAsBytes(legacy)),ACTOR);
            assertEquals(result,disabled.command(ACTOR,id,"legacy",input,false));
        }
        assertEquals("IDEMPOTENCY_CONFLICT",assertThrows(ApiException.class,
                () -> cases.command(ACTOR,id,"legacy",new Command(1L,"不同操作"),false)).code());
        var diagnostics=new OpsDiagnostics(creation,new CreationHistory(creation,"isolated"),json);
        var resultPage=diagnostics.audit(ACTOR,new OpsDiagnostics.AuditFilter(Long.toString(ACTOR),
                "RECONCILIATION_RECHECK",null,null,null),null,20);
        assertEquals(1,resultPage.items().size());
        assertEquals("OPEN",resultPage.items().get(0).before().status());
        assertEquals("CHECKING",resultPage.items().get(0).after().status());
    }

    private void observe(Finding finding,LocalDateTime time) {
        tx.executeWithoutResult(status -> cases.observe(finding,time));
    }

    private void check(LocalDateTime time) {
        cases.checked(cases.claimDue().get(0),null,true,time,time);
    }

    private void insertEvent(String id,String state,LocalDateTime next,LocalDateTime lease) {
        creation.update("""
                INSERT INTO outbox_event(event_id,topic,biz_id,payload,state,next_send_at,lease_until,last_error)
                VALUES (?,'fixture','biz',JSON_OBJECT('secret','private fixture'),?,?,?,'private fixture')
                """,id,state,next,lease);
    }

    private void due(long id) {
        creation.update("UPDATE reconcile_case SET next_check_at=UTC_TIMESTAMP(3)-INTERVAL 1 SECOND WHERE case_id=?",id);
    }

    private void readyOrder() {
        creation.update("UPDATE reconcile_checkpoint SET next_run_at=UTC_TIMESTAMP(3) WHERE source='ORDER'");
    }

    private int size(String table) { return creation.queryForObject("SELECT COUNT(*) FROM "+table,Integer.class); }

    private String encode(Object value) {
        return json.valueToTree(value).toString();
    }

    private LocalDateTime now() {
        return creation.queryForObject("SELECT UTC_TIMESTAMP(3)",(row,n) -> row.getObject(1,LocalDateTime.class));
    }
}
