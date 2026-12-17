package com.lingcanvas.ai.creation;

import com.lingcanvas.ai.creation.api.ApiException;
import com.lingcanvas.ai.creation.ops.OpsTimeRange;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import static com.lingcanvas.ai.trade.Trade.id;
import static org.springframework.http.HttpStatus.BAD_REQUEST;
import static org.springframework.http.HttpStatus.NOT_FOUND;

@Service
class OpsDiagnostics {
    record TaskFilter(String status, String batchId, String taskId, String providerId, String from, String to) {}
    record AuditFilter(String actorId, String action, String targetId, String from, String to) {}
    record Task(String taskId, String batchId, String modelId, String providerId, String status, long costCredits,
                Instant createdAt, Instant terminalAt, String publicFailureCode, String deliveryStatus)
            implements CreationHistory.Entry {
        @Override public String id() { return taskId; }
    }
    record Attempt(String attemptId, int attemptNo, String providerId, String status, Instant createdAt,
                   Instant authorizedAt, Instant updatedAt, Instant nextCheckAt, String slotStatus,
                   String costStatus, LocalDate budgetDay, Long estimatedCostMicros, Long actualCostMicros,
                   RouteDecision decision) {}
    record LedgerAction(String action, long deltaAvailable, long deltaFrozen, long deltaConsumed, Instant createdAt) {}
    record Detail(Task task, List<Attempt> attempts, List<LedgerAction> ledgerActions, RouteDecision decision) {}
    record RouteDecision(String policy,String chosenProvider,String shadowProvider,String reasonCode,Instant statsAt,
                         List<RouteCandidate> candidates) {}
    record RouteCandidate(String providerId,int priority,long etaMs,long estimatedMicros,double errorRate,int sampleCount,
                          int currentLimit,long availableSlots,String reason) {}
    private static final TypeReference<List<RoutingPolicy.Candidate>> CANDIDATES=new TypeReference<>() {};
    record AuditState(String status, Long version, String role, String expiresAt, String revokedAt,
                      Long hardLimit, Long costCredits) {}
    record Audit(String auditId, String actorId, String action, String target, String reason, AuditState before,
                 AuditState after, String result, String traceId, Instant createdAt) implements CreationHistory.Entry {
        @Override public String id() { return auditId; }
    }

    private static final Set<String> STATES = Set.of("QUEUED","SUBMITTING","RUNNING","UNKNOWN","DELIVERING",
            "SUCCEEDED","FAILED","CANCELLED");
    private static final String TASKS = """
            SELECT t.task_id,b.batch_id,t.model_id,a.provider_id,t.status,t.cost_credits,t.created_at,t.terminal_at,
                   t.failure_code,
                   CASE WHEN t.status='SUCCEEDED' THEN 'DELIVERED'
                        WHEN t.failure_code='DELIVERY_FAILED' THEN 'DELIVERY_FAILED'
                        WHEN t.status='DELIVERING' THEN 'DELIVERING' ELSE 'NOT_DELIVERED' END delivery_status
              FROM creation_task t
              LEFT JOIN creation_batch_item b ON b.task_id=t.task_id
              LEFT JOIN task_attempt a ON a.attempt_id=t.current_attempt_id AND a.task_id=t.task_id
            """;
    // Only these scalar fields are projected from snapshots. Future fields stay private by default.
    private static final String AUDIT = """
            SELECT audit_id,actor_id,action,target,reason,result,trace_id,created_at,
                   NULLIF(before_json->>'$.status','null'),NULLIF(before_json->>'$.version','null'),
                   NULLIF(before_json->>'$.role','null'),NULLIF(before_json->>'$.expiresAt','null'),
                   NULLIF(before_json->>'$.revokedAt','null'),NULLIF(before_json->>'$.hardLimit','null'),
                   NULLIF(before_json->>'$.costCredits','null'),
                   NULLIF(after_json->>'$.status','null'),NULLIF(after_json->>'$.version','null'),
                   NULLIF(after_json->>'$.role','null'),NULLIF(after_json->>'$.expiresAt','null'),
                   NULLIF(after_json->>'$.revokedAt','null'),NULLIF(after_json->>'$.hardLimit','null'),
                   NULLIF(after_json->>'$.costCredits','null')
              FROM ops_audit
            """;
    private static final Set<String> AUDIT_STATUSES = Set.of("PENDING","APPROVED","REJECTED","LIVE","HIDDEN","BLOCKED",
            "ACTIVE","PAUSED","OPEN","CHECKING","RESOLVED","MANUAL");
    private static final Set<String> AUDIT_ROLES = Set.of("VIEWER","REVIEWER","OPERATOR","FINANCE","AUDITOR");
    private static final String DATETIME = "[0-9]{4}-[0-9]{2}-[0-9]{2}[ T][0-9]{2}:[0-9]{2}:[0-9]{2}(\\.[0-9]{1,9})?Z?";

    private final NamedParameterJdbcTemplate db;
    private final CreationHistory cursors;
    private final ObjectMapper json;

    OpsDiagnostics(JdbcTemplate jdbc, CreationHistory cursors,ObjectMapper json) {
        this.db = new NamedParameterJdbcTemplate(jdbc);
        this.cursors = cursors;
        this.json=json;
    }

    @Transactional(readOnly = true, timeout = 5)
    public CreationHistory.Page<Task> tasks(long actor, TaskFilter filter, String cursor, int limit) {
        if (filter.status()!=null && !STATES.contains(filter.status())) throw invalid();
        var window = OpsTimeRange.parse(Instant.now(),filter.from(),filter.to());
        var query = new StringBuilder(TASKS).append(" WHERE t.created_at>=:from AND t.created_at<:to");
        var values = bounds(window);
        filter(query, values,"t.status","status",filter.status());
        filter(query, values,"b.batch_id","batch",optionalId(filter.batchId()));
        filter(query, values,"t.task_id","task",optionalId(filter.taskId()));
        if (filter.providerId()!=null) {
            query.append("""
                     AND EXISTS (SELECT 1 FROM task_attempt match_attempt
                                  WHERE match_attempt.task_id=t.task_id AND match_attempt.provider_id=:provider)
                    """);
            values.addValue("provider",id(filter.providerId()));
        }
        String scope = "ops:tasks:v1:"+window.from()+":"+window.to()+":"+filter.status()+":"
                +filter.batchId()+":"+filter.taskId()+":"+filter.providerId();
        pageQuery(actor,scope,cursor,limit,query,values,"t.created_at","t.task_id");
        return cursors.page(actor,scope,db.query(query.toString(),values,OpsDiagnostics::task),limit);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ, timeout = 5)
    public Detail task(long taskId) {
        var values = new MapSqlParameterSource("id",taskId);
        var task = db.query(TASKS+" WHERE t.task_id=:id",values,OpsDiagnostics::task)
                .stream().findFirst().orElseThrow(() -> new ApiException(NOT_FOUND,"TASK_NOT_FOUND","未找到该任务。",null));
        var attempts = db.query("""
                SELECT a.attempt_id,a.attempt_no,a.provider_id,a.status,a.created_at,w.authorized_at,a.updated_at,
                       a.next_check_at,s.status slot_status,c.status cost_status,c.budget_day,c.estimated_cost,c.actual_cost,
                       d.policy,d.chosen_provider,d.shadow_provider,d.reason_code,d.stats_at,d.candidate_summary
                  FROM task_attempt a
                  LEFT JOIN wan_submission w ON w.attempt_id=a.attempt_id
                  LEFT JOIN provider_slot s ON s.attempt_id=a.attempt_id
                  LEFT JOIN model_cost_ledger c ON c.attempt_id=a.attempt_id AND c.provider_id=a.provider_id
                  LEFT JOIN route_decision d ON d.attempt_id=a.attempt_id AND d.task_id=a.task_id
                 WHERE a.task_id=:id ORDER BY a.created_at,a.attempt_no
                """,values,(r,n) -> new Attempt(r.getString(1),r.getInt(2),r.getString(3),r.getString(4),instant(r,5),
                instant(r,6),instant(r,7),instant(r,8),r.getString(9),r.getString(10),r.getObject(11,LocalDate.class),
                r.getObject(12,Long.class),r.getObject(13,Long.class),decision(r)));
        var ledger = db.query("""
                SELECT l.action,l.delta_available,l.delta_frozen,l.delta_consumed,l.created_at
                  FROM credit_ledger l JOIN creation_task t ON t.task_id=l.biz_id AND t.user_id=l.user_id
                 WHERE l.biz_type='TASK' AND l.biz_id=:id ORDER BY l.created_at,l.ledger_id
                """,values,(r,n) -> new LedgerAction(r.getString(1),r.getLong(2),r.getLong(3),r.getLong(4),instant(r,5)));
        return new Detail(task,attempts,ledger,attempts.isEmpty() ? null : attempts.get(attempts.size()-1).decision());
    }

    private RouteDecision decision(ResultSet row) throws SQLException {
        String policy=row.getString("policy");
        if (policy==null) return null;
        try {
            var candidates=json.readValue(row.getString("candidate_summary"),CANDIDATES).stream()
                    .map(c -> new RouteCandidate(Long.toString(c.providerId()),c.priority(),c.etaMs(),c.estimatedMicros(),
                            c.errorRate(),c.sampleCount(),c.currentLimit(),c.availableSlots(),c.reason())).toList();
            return new RouteDecision(policy,row.getString("chosen_provider"),row.getString("shadow_provider"),
                    row.getString("reason_code"),row.getObject("stats_at",LocalDateTime.class).toInstant(ZoneOffset.UTC),candidates);
        } catch (java.io.IOException malformed) {
            throw new IllegalStateException("Could not read route decision",malformed);
        }
    }

    @Transactional(readOnly = true, timeout = 5)
    public CreationHistory.Page<Audit> audit(long actor, AuditFilter filter, String cursor, int limit) {
        if (filter.action()!=null && !filter.action().matches("[A-Z][A-Z0-9_]{0,47}")) throw invalid();
        var window = OpsTimeRange.parse(Instant.now(),filter.from(),filter.to());
        var query = new StringBuilder(AUDIT).append(" WHERE created_at>=:from AND created_at<:to");
        var values = bounds(window);
        filter(query,values,"actor_id","actor",optionalId(filter.actorId()));
        filter(query,values,"action","action",filter.action());
        if (filter.targetId()!=null) {
            String target = filter.targetId();
            if (target.matches("[1-9][0-9]{0,18}")) {
                query.append(" AND SUBSTRING_INDEX(SUBSTRING_INDEX(target,':',2),':',-1)=:target");
            } else if (target.matches("[A-Z][A-Z0-9_]{0,31}:[1-9][0-9]{0,18}(:[A-Z_]{1,16})?")) {
                query.append(" AND target=:target");
            } else {
                throw invalid();
            }
            values.addValue("target",target);
        }
        String scope = "ops:audit:v1:"+window.from()+":"+window.to()+":"+filter.actorId()+":"+filter.action()+":"+filter.targetId();
        pageQuery(actor,scope,cursor,limit,query,values,"created_at","audit_id");
        return cursors.page(actor,scope,db.query(query.toString(),values,(r,n) -> new Audit(
                r.getString(1),r.getString(2),r.getString(3),r.getString(4),r.getString(5),
                auditState(r,9),auditState(r,16),r.getString(6),r.getString(7),instant(r,8))),limit);
    }

    private void pageQuery(long user,String scope,String cursor,int limit,StringBuilder query,MapSqlParameterSource values,
                           String time,String key) {
        var position = cursors.position(user,scope,cursor,limit);
        if (cursor!=null) {
            query.append(" AND (").append(time).append("<:at OR (").append(time).append("=:at AND ")
                    .append(key).append("<:id))");
            values.addValue("at",position.at()).addValue("id",position.id());
        }
        query.append(" ORDER BY ").append(time).append(" DESC,").append(key).append(" DESC LIMIT :limit");
        values.addValue("limit",limit+1);
    }

    private static void filter(StringBuilder query,MapSqlParameterSource values,String column,String param,Object value) {
        if (value==null) return;
        query.append(" AND ").append(column).append("=:").append(param);
        values.addValue(param,value);
    }

    private static MapSqlParameterSource bounds(OpsTimeRange window) {
        return new MapSqlParameterSource("from",LocalDateTime.ofInstant(window.from(),ZoneOffset.UTC))
                .addValue("to",LocalDateTime.ofInstant(window.to(),ZoneOffset.UTC));
    }

    private static Long optionalId(String value) {
        return value==null ? null : id(value);
    }

    private static Task task(ResultSet r,int n) throws SQLException {
        String status = r.getString("status");
        var failure = TaskFailure.forTask(status,r.getString("failure_code"));
        return new Task(r.getString("task_id"),r.getString("batch_id"),r.getString("model_id"),r.getString("provider_id"),
                status,r.getLong("cost_credits"),instant(r,7),instant(r,8),failure==null ? null : failure.name(),
                r.getString("delivery_status"));
    }

    private static AuditState auditState(ResultSet r,int start) throws SQLException {
        String status = allowed(r.getString(start),AUDIT_STATUSES);
        String role = allowed(r.getString(start+2),AUDIT_ROLES);
        Long version = version(r.getString(start+1));
        String expires = date(r.getString(start+3)), revoked = date(r.getString(start+4));
        Long hardLimit=version(r.getString(start+5)), cost=version(r.getString(start+6));
        if (status==null && role==null && version==null && expires==null && revoked==null && hardLimit==null && cost==null) return null;
        return new AuditState(status,version,role,expires,revoked,hardLimit,cost);
    }

    private static Long version(String raw) {
        if (raw==null || !raw.matches("[0-9]{1,19}")) return null;
        try { return Long.valueOf(raw); }
        catch (NumberFormatException bad) { return null; }
    }

    private static String allowed(String raw,Set<String> allowed) {
        return raw!=null && allowed.contains(raw) ? raw : null;
    }

    private static String date(String raw) {
        if (raw==null || !raw.matches(DATETIME)) return null;
        try {
            return LocalDateTime.parse(raw.replace(' ','T').replace("Z","")).toInstant(ZoneOffset.UTC).toString();
        } catch (java.time.DateTimeException bad) {
            return null;
        }
    }

    private static Instant instant(ResultSet row,int column) throws SQLException {
        var value = row.getObject(column,LocalDateTime.class);
        return value==null ? null : value.toInstant(ZoneOffset.UTC);
    }

    private static ApiException invalid() {
        return new ApiException(BAD_REQUEST,"INVALID_ARGUMENT","请检查查询条件。",null);
    }
}
