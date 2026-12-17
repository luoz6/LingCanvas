package com.lingcanvas.ai.creation.ops;

import com.lingcanvas.ai.creation.api.ApiException;
import com.lingcanvas.ai.creation.api.CreationApiErrors;
import java.time.LocalDate;
import java.time.LocalDateTime;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static com.lingcanvas.ai.trade.Trade.USER;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@EnabledIfEnvironmentVariable(named = "AI_CREATION_TEST_PORT", matches = "[0-9]+")
class OpsOverviewTest {
    private static final long VIEWER = 9007199254748421L, REVIEWER = VIEWER + 1, OTHER = VIEWER + 2;
    private static final long TASK = VIEWER + 100;
    private static final long ATTEMPT = TASK + 100;
    private static final LocalDateTime START = LocalDateTime.parse("2026-03-01T16:00:00");
    private static final LocalDateTime END = START.plusDays(1);
    private static final String FROM = START + ":00Z", TO = END + ":00Z";
    private final DriverManagerDataSource source = new DriverManagerDataSource(
            "jdbc:mysql://127.0.0.1:" + System.getenv("AI_CREATION_TEST_PORT")
                    + "/ai_creation_db?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true",
            "task_test", System.getenv("AI_CREATION_TEST_PASSWORD"));
    private final JdbcTemplate db = new JdbcTemplate(source);
    private final OpsRoles roles = new OpsRoles(db);
    private final OpsOverview overview = new OpsOverview(source, new DataSourceTransactionManager(source));

    @AfterEach
    void cleanup() {
        db.update("DELETE FROM ops_role WHERE user_id IN (?,?,?)", VIEWER,REVIEWER,OTHER);
        db.update("DELETE FROM model_cost_ledger WHERE attempt_id BETWEEN ? AND ?", ATTEMPT, ATTEMPT + 30);
        db.update("DELETE FROM task_attempt WHERE task_id BETWEEN ? AND ?", TASK, TASK + 30);
        db.update("DELETE FROM creation_task WHERE user_id=?", VIEWER);
        db.update("DELETE FROM credit_account WHERE user_id=?", VIEWER);
    }

    @Test
    void requiresIndependentLiveGrantsOnEveryRead() throws Exception {
        var mvc = MockMvcBuilders.standaloneSetup(new OpsController(roles, overview))
                .setControllerAdvice(new CreationApiErrors()).build();
        String actor = Long.toString(VIEWER);
        mvc.perform(get("/api/ops/me")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/ops/me").header(USER, actor)).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("OPS_FORBIDDEN"));
        db.update("INSERT INTO ops_role(user_id,role,expires_at) VALUES (?,'VIEWER',UTC_TIMESTAMP(3)+INTERVAL 1 DAY)", VIEWER);
        db.update("INSERT INTO ops_role(user_id,role) VALUES (?,'REVIEWER')", REVIEWER);
        mvc.perform(get("/api/ops/me").header(USER, actor)).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control","no-store"))
                .andExpect(jsonPath("$.roles[0].role").value("VIEWER"))
                .andExpect(jsonPath("$.roles[0].expiresAt").exists());
        mvc.perform(get("/api/ops/overview").header(USER, REVIEWER)).andExpect(status().isForbidden());
        mvc.perform(get("/api/ops/overview").header(USER, actor).param("from",FROM).param("to",TO))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control","no-store"))
                .andExpect(jsonPath("$.timezone").value("UTC+08:00"))
                .andExpect(jsonPath("$.waitP95Ms").doesNotExist());
        db.update("UPDATE ops_role SET expires_at=UTC_TIMESTAMP(3) WHERE user_id=?", VIEWER);
        mvc.perform(get("/api/ops/overview").header(USER, actor)).andExpect(status().isForbidden());
        db.update("UPDATE ops_role SET revoked_at=UTC_TIMESTAMP(3) WHERE user_id=?", REVIEWER);
        mvc.perform(get("/api/ops/me").header(USER, REVIEWER)).andExpect(status().isForbidden());
    }

    @Test
    void computesNearestRankFromFirstClaimsAndUsesTheRightWindowForEachMetric() {
        for (int n=1; n<=20; n++) {
            long model = n == 20 ? 302 : 301;
            var created = n == 1 ? START.minusSeconds(1) : START;
            String state = n == 3 ? "FAILED" : n == 4 ? "CANCELLED" : "SUCCEEDED";
            task(n, model, state, created, n == 2 ? END : START.plusHours(1));
            attempt(n, n, 1, model == 301 ? 401 : 402, created.plusSeconds(n == 20 ? 100 : n));
        }
        // The second attempt must never add a sample.
        attempt(21, 3, 2, 401,START.plusHours(2));
        task(22,302,"QUEUED",START.minusDays(2),null);
        task(23,301,"FAILED",START,null);
        task(24,301,"CANCELLED",START,START.plusHours(2));
        db.update("INSERT INTO credit_account(user_id,frozen,granted) VALUES (?,7,7)",VIEWER);
        cost(1,401,"2026-03-02",10,8L);
        cost(2,402,"2026-03-02",14,null);
        cost(3,402,"2026-03-03",100,100L);

        var all = overview.snapshot(FROM, TO, null);
        assertEquals(LocalDate.parse("2026-03-02"),all.costFromDay());
        assertEquals(LocalDate.parse("2026-03-03"),all.costToDayExclusive());
        assertEquals(21L,all.accepted());
        assertEquals(17L,all.succeeded());
        assertEquals(1L,all.failed());
        assertEquals(1L,all.queued());
        assertEquals(7L,all.frozenCredits());
        assertEquals(20L,all.waitSamples());
        assertEquals(19_000L,all.waitP95Ms());
        assertEquals(2L,all.unclaimed());
        assertEquals(1L,all.missingTerminalTime());
        assertEquals(8L,all.confirmedCostMicros());
        assertEquals(14L,all.reservedCostMicros());
        assertTrue(all.unavailableMetrics().isEmpty());

        var wan = overview.snapshot(FROM,TO,"402");
        assertNull(wan.accepted());
        assertNull(wan.frozenCredits());
        assertEquals(1L,wan.channel().attempts());
        assertEquals(100_000L,wan.waitP95Ms());
        assertEquals(0L,wan.confirmedCostMicros());
        assertEquals(14L,wan.reservedCostMicros());
    }

    @Test
    void attributesActualAttemptsToTheirChannelAndFinalDeliveryToTheModel() {
        db.update("INSERT INTO ai_provider(provider_id,name,status,concurrency_limit) VALUES (403,'备用演示','ACTIVE',1)");
        try {
            task(1,301,"SUCCEEDED",START,START.plusSeconds(5));
            attempt(1,1,1,403,START.plusSeconds(2));
            db.update("UPDATE task_attempt SET updated_at=? WHERE attempt_id=?",START.plusSeconds(5),ATTEMPT+1);
            var primary=overview.snapshot(FROM,TO,"401");
            assertEquals(0L,primary.channel().succeeded());
            assertEquals(0L,primary.waitSamples());
            assertNull(primary.succeeded());
            var backup=overview.snapshot(FROM,TO,"403");
            assertEquals(1L,backup.channel().succeeded());
            assertEquals(3000L,backup.channel().executionP95Ms());
            assertEquals(1L,overview.snapshot(FROM,TO,null,"301").succeeded());
            assertTrue(overview.filters().providers().stream().anyMatch(option -> option.id().equals("403")));
        } finally {
            db.update("DELETE FROM ai_provider WHERE provider_id=403");
        }
    }

    @Test
    void distinguishesEmptySamplesAndRejectsInvalidWindows() {
        var empty = overview.snapshot(FROM, TO, "401");
        assertNull(empty.waitP95Ms());
        assertEquals(0L,empty.waitSamples());
        assertNull(empty.confirmedCostMicros());
        assertTrue(empty.unavailableMetrics().isEmpty());
        assertEquals("INVALID_TIME_RANGE",assertThrows(ApiException.class,
                () -> overview.snapshot(FROM,FROM,null)).code());
        assertEquals("INVALID_TIME_RANGE",assertThrows(ApiException.class,
                () -> overview.snapshot(FROM,"2026-04-02T16:00:00Z",null)).code());
        assertEquals("INVALID_PROVIDER",assertThrows(ApiException.class,
                () -> overview.snapshot(FROM,TO,"404")).code());
    }

    private void task(int n, long model, String state, LocalDateTime created, LocalDateTime terminal) {
        db.update("""
                INSERT INTO creation_task(task_id,user_id,request_id,payload_hash,model_id,pricing_version,
                                          params,cost_credits,status,created_at,terminal_at)
                VALUES (?,?,?,UNHEX(REPEAT('00',32)),?,1,JSON_OBJECT(),7,?,?,?)
                """, TASK + n, VIEWER, "ops-" + n, model, state, created, terminal);
    }

    private void attempt(int n, int task, int number, long provider, LocalDateTime created) {
        db.update("""
                INSERT INTO task_attempt(attempt_id,task_id,attempt_no,provider_id,status,created_at)
                VALUES (?,?,?,?,'SUCCEEDED',?)
                """, ATTEMPT + n, TASK + task, number, provider, created);
    }

    private void cost(int n, long provider, String day, long estimate, Long actual) {
        db.update("""
                INSERT INTO model_cost_ledger(attempt_id,provider_id,budget_day,estimated_cost,actual_cost,status)
                VALUES (?,?,?,?,?,?)
                """, ATTEMPT + n, provider, day, estimate, actual, actual == null ? "PENDING_REVIEW" : "CONFIRMED");
    }
}
