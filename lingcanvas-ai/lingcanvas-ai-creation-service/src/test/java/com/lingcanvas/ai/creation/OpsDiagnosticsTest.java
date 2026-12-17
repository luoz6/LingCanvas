package com.lingcanvas.ai.creation;

import com.lingcanvas.ai.creation.api.CreationApiErrors;
import com.lingcanvas.ai.creation.ops.OpsRoles;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static com.lingcanvas.ai.trade.Trade.USER;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@EnabledIfEnvironmentVariable(named="AI_CREATION_TEST_PORT",matches="[0-9]+")
class OpsDiagnosticsTest {
    private static final String VIEWER="9007199254749931", AUDITOR="9007199254749933", OTHER="9007199254749935";
    private static final long FIRST=9007199254749951L, SECOND=FIRST+2, BATCH=FIRST+10, ATTEMPT=FIRST+100;
    private static final String FROM="2026-03-01T16:00:00Z", TO="2026-03-02T16:00:00Z";
    private static final String TASKS="/api/ops/tasks", AUDIT="/api/ops/audit";
    private final JdbcTemplate db = new JdbcTemplate(new DriverManagerDataSource(
            "jdbc:mysql://127.0.0.1:"+System.getenv("AI_CREATION_TEST_PORT")+
                    "/ai_creation_db?allowPublicKeyRetrieval=true&useSSL=false","task_test",System.getenv("AI_CREATION_TEST_PASSWORD")));
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new OpsDiagnosticsController(
            new OpsDiagnostics(db,new CreationHistory(db,"local-test-key"),new com.fasterxml.jackson.databind.ObjectMapper()),new OpsRoles(db)))
            .setControllerAdvice(new CreationApiErrors()).build();

    @BeforeEach
    void seed() {
        for (String id : List.of(VIEWER,AUDITOR,OTHER)) {
            db.update("INSERT INTO ops_role(user_id,role) VALUES (?,?)",Long.parseLong(id),
                    id.equals(AUDITOR) ? "AUDITOR" : "VIEWER");
        }
        for (long task : new long[]{FIRST,SECOND}) {
            db.update("""
                    INSERT INTO creation_task(task_id,user_id,request_id,payload_hash,model_id,pricing_version,params,
                                              cost_credits,status,created_at,terminal_at,failure_code)
                    VALUES (?,? ,?,UNHEX(REPEAT('00',32)),302,1,JSON_OBJECT('prompt','fixture-private-prompt'),
                            7,'FAILED','2026-03-02 03:00:00.555','2026-03-02 03:01:00','DELIVERY_FAILED')
                    """,task,Long.parseLong(OTHER),"ops-"+task);
        }
        db.update("""
                INSERT INTO creation_batch(batch_id,user_id,request_id,payload_hash,template_id,template_version,
                                           model_id,pricing_version,fields_json,item_count,total_credits)
                VALUES (?,?,'ops-batch',UNHEX(REPEAT('00',32)),1001,1,302,1,
                        JSON_OBJECT('subject','fixture-private-template'),2,14)
                """,BATCH,Long.parseLong(OTHER));
        db.update("INSERT INTO creation_batch_item VALUES (?,0,?,'warm'),(?,1,?,'warm')",BATCH,FIRST,BATCH,SECOND);
        db.update("""
                INSERT INTO task_attempt(attempt_id,task_id,attempt_no,provider_id,status,upstream_task_id,created_at)
                VALUES (?,?,1,402,'FAILED','fixture-private-upstream','2026-03-02 03:00:02'),
                       (?,?,2,401,'FAILED',NULL,'2026-03-02 03:00:04')
                """,ATTEMPT,SECOND,ATTEMPT+1,SECOND);
        db.update("UPDATE creation_task SET current_attempt_id=? WHERE task_id=?",ATTEMPT+1,SECOND);
        db.update("""
                INSERT INTO wan_submission(attempt_id,workspace,authorized_at,result_url)
                VALUES (?,'private-workspace','2026-03-02 03:00:03','https://invalid.example/fixture-private-url')
                """,ATTEMPT);
        db.update("""
                INSERT INTO model_cost_ledger(attempt_id,provider_id,budget_day,estimated_cost,status)
                VALUES (?,402,'2026-03-02',140000,'PENDING_REVIEW')
                """,ATTEMPT);
        db.update("""
                INSERT INTO credit_ledger(ledger_id,user_id,biz_type,biz_id,action,delta_available,delta_frozen,delta_consumed,created_at)
                VALUES (?,?,'TASK',?,'FREEZE',-7,7,0,'2026-03-02 03:00:00'),
                       (?,?,'TASK',?,'RELEASE',7,-7,0,'2026-03-02 03:01:00')
                """,ATTEMPT,Long.parseLong(OTHER),SECOND,ATTEMPT+1,Long.parseLong(OTHER),SECOND);
        db.update("""
                INSERT INTO ops_audit(actor_id,action,target,reason,before_json,after_json,trace_id,result,created_at)
                 VALUES (?,'REVIEW_BLOCK','ASSET:37','审核理由',
                         JSON_OBJECT('status','APPROVED','version',1,'secret','fixture-private-audit'),
                         JSON_OBJECT('status','BLOCKED','version',2,'requestBody','fixture-private-request'),
                         '00000000-aaaa-4444-8888-000000000001','SUCCESS','2026-03-02 04:00:00'),
                        (?,'ROLE_GRANT','USER:37:VIEWER','授权理由',NULL,
                         JSON_OBJECT('role','VIEWER','expiresAt','2027-01-01 00:00:00.000'),
                         '00000000-aaaa-4444-8888-000000000002','SUCCESS','2026-03-02 04:00:00')
                """,Long.parseLong(AUDITOR),Long.parseLong(AUDITOR));
    }

    @AfterEach
    void cleanup() {
        db.update("DELETE FROM ops_role WHERE user_id IN (?,?,?)",VIEWER,AUDITOR,OTHER);
        db.update("DELETE FROM ops_audit WHERE actor_id=?",AUDITOR);
        db.update("DELETE FROM creation_batch_item WHERE batch_id=?",BATCH);
        db.update("DELETE FROM creation_batch WHERE batch_id=?",BATCH);
        db.update("DELETE FROM credit_ledger WHERE biz_type='TASK' AND biz_id=?",SECOND);
        db.update("DELETE FROM model_cost_ledger WHERE attempt_id=?",ATTEMPT);
        db.update("DELETE FROM wan_submission WHERE attempt_id=?",ATTEMPT);
        db.update("DELETE FROM task_attempt WHERE task_id=?",SECOND);
        db.update("DELETE FROM creation_task WHERE task_id IN (?,?)",FIRST,SECOND);
    }

    @Test
    void scopesTasksToViewerAndPaginatesBatchByExactIdAndFilters() throws Exception {
        mvc.perform(get(TASKS)).andExpect(status().isUnauthorized());
        mvc.perform(get(TASKS).header(USER,AUDITOR)).andExpect(status().isForbidden());
        var request=get(TASKS).header(USER,VIEWER).param("from",FROM).param("to",TO).param("batchId",""+BATCH).param("limit","1");
        var response=mvc.perform(request).andExpect(status().isOk()).andExpect(header().string("Cache-Control","no-store"))
                .andExpect(jsonPath("$.items[0].taskId").value(""+SECOND)).andReturn().getResponse();
        String cursor=com.jayway.jsonpath.JsonPath.read(response.getContentAsString(),"$.nextCursor");
        mvc.perform(get(TASKS).header(USER,VIEWER).param("from",FROM).param("to",TO).param("batchId",""+BATCH).param("cursor",cursor))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].taskId").value(""+FIRST));
        mvc.perform(get(TASKS).header(USER,OTHER).param("from",FROM).param("to",TO).param("batchId",""+BATCH).param("cursor",cursor))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_CURSOR"));
        mvc.perform(get(TASKS).header(USER,VIEWER).param("from",FROM).param("to",TO).param("cursor",cursor))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_CURSOR"));
        mvc.perform(get(TASKS).header(USER,VIEWER).param("from",FROM).param("to",TO).param("providerId","402"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].taskId").value(""+SECOND));
    }

    @Test
    void usesAllowlistedAttemptAndLedgerFieldsAndRechecksRoles() throws Exception {
        String path=TASKS+"/"+SECOND;
        mvc.perform(get(path).header(USER,VIEWER))
                .andExpect(status().isOk()).andExpect(content().string(not(containsString("fixture-private"))))
                .andExpect(jsonPath("$.task.publicFailureCode").value("DELIVERY_FAILED"))
                .andExpect(jsonPath("$.attempts[0].providerId").value("402"))
                .andExpect(jsonPath("$.attempts[0].costStatus").value("PENDING_REVIEW"))
                .andExpect(jsonPath("$.attempts[0].actualCostMicros").doesNotExist())
                .andExpect(jsonPath("$.attempts[1].providerId").value("401"))
                .andExpect(jsonPath("$.ledgerActions[0].action").value("FREEZE"))
                .andExpect(jsonPath("$.ledgerActions[1].action").value("RELEASE"))
                .andExpect(jsonPath("$.decision").doesNotExist());
        db.update("UPDATE ops_role SET revoked_at=UTC_TIMESTAMP(3) WHERE user_id=?",VIEWER);
        mvc.perform(get(path).header(USER,VIEWER)).andExpect(status().isForbidden());
    }

    @Test
    void isolatesAuditorAndReturnsOnlyApprovedSnapshotFields() throws Exception {
        mvc.perform(get(AUDIT).header(USER,VIEWER)).andExpect(status().isForbidden());
        var response=mvc.perform(get(AUDIT).header(USER,AUDITOR).param("from",FROM).param("to",TO)
                .param("targetId","37").param("actorId",AUDITOR).param("limit","1"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].action").value("ROLE_GRANT"))
                .andExpect(jsonPath("$.items[0].after.expiresAt").value("2027-01-01T00:00:00Z")).andReturn().getResponse();
        String cursor=com.jayway.jsonpath.JsonPath.read(response.getContentAsString(),"$.nextCursor");
        mvc.perform(get(AUDIT).header(USER,AUDITOR).param("from",FROM).param("to",TO)
                .param("targetId","37").param("actorId",AUDITOR).param("cursor",cursor))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].after.version").value(2))
                .andExpect(jsonPath("$.items[0].traceId").value("00000000-aaaa-4444-8888-000000000001"))
                .andExpect(content().string(not(containsString("fixture-private"))));
    }
}
