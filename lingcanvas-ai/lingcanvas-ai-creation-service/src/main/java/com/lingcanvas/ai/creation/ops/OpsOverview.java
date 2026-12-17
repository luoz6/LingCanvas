package com.lingcanvas.ai.creation.ops;

import com.lingcanvas.ai.creation.api.ApiException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Semaphore;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import static org.springframework.http.HttpStatus.BAD_REQUEST;
import static org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE;

@Component
class OpsOverview {
    private static final Logger LOG = LoggerFactory.getLogger(OpsOverview.class);
    private static final ZoneOffset BUDGET_ZONE = OpsTimeRange.ZONE;
    private static final ZoneOffset UTC = ZoneOffset.UTC;
    private static final String ACTIVE = "('QUEUED','SUBMITTING','RUNNING','DELIVERING','UNKNOWN')";
    private record Scope(Long provider, Long model) {}
    private record Period(Instant from, Instant to, LocalDate costFrom, LocalDate costTo) {}
    private record Volume(Long accepted, Long succeeded, Long failed, Long unclaimed, Long missingTerminalTime) {}
    private record Queue(Long queued, Long frozenCredits) {}
    private record Wait(Long p95, long samples) {}
    private record Cost(Long confirmed, Long reserved) {}
    record Option(String id,String name) {}
    record Filters(List<Option> models,List<Option> providers) {}
    record Channel(Long attempts,Long succeeded,Long failed,Long executionP95Ms,String breaker) {}

    record Report(Instant asOf, String timezone, Instant from, Instant to, LocalDate costFromDay,
                  LocalDate costToDayExclusive, Long accepted, Long succeeded, Long failed, Long queued,
                  Long waitP95Ms, Long waitSamples, Long unclaimed, Long missingTerminalTime,
                  Long frozenCredits, Long confirmedCostMicros, Long reservedCostMicros,
                  List<String> unavailableMetrics,Channel channel) {}

    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate db;
    private final TransactionTemplate read;
    private final Semaphore running = new Semaphore(1);

    OpsOverview(DataSource dataSource, PlatformTransactionManager manager) {
        this.jdbc = new JdbcTemplate(dataSource);
        jdbc.setQueryTimeout(2);
        this.db = new NamedParameterJdbcTemplate(jdbc);
        this.read = new TransactionTemplate(manager);
        read.setReadOnly(true);
        read.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    }

    Report snapshot(String from, String to, String provider) {
        return snapshot(from,to,provider,null);
    }

    Report snapshot(String from,String to,String provider,String model) {
        Scope scope=scope(provider,model);
        if (!running.tryAcquire()) {
            throw new ApiException(SERVICE_UNAVAILABLE, "OPS_OVERVIEW_BUSY", "看板正在查询，请稍后刷新。", null);
        }
        try {
            return read.execute(status -> {
                var now = jdbc.queryForObject("SELECT UTC_TIMESTAMP(3)",
                        (row, i) -> row.getObject(1, LocalDateTime.class).toInstant(UTC));
                return measure(now, period(now, from, to), scope);
            });
        } finally {
            running.release();
        }
    }

    private Report measure(Instant now, Period period, Scope scope) {
        var params = new MapSqlParameterSource()
                .addValue("from", LocalDateTime.ofInstant(period.from(), UTC))
                .addValue("to", LocalDateTime.ofInstant(period.to(), UTC))
                .addValue("model", scope.model(), java.sql.Types.BIGINT)
                .addValue("provider", scope.provider(), java.sql.Types.BIGINT)
                .addValue("costFrom", period.costFrom()).addValue("costTo", period.costTo());
        var unavailable = new ArrayList<String>();
        var noVolume=new Volume(null,null,null,null,null);
        Volume volume = scope.provider()!=null ? noVolume : metric(unavailable, () -> volume(params), noVolume,
                "accepted","succeeded","failed","unclaimed","missingTerminalTime");
        Queue queue = scope.provider()!=null ? new Queue(null,null)
                : metric(unavailable, () -> queue(params, scope), new Queue(null,null), "queued","frozenCredits");
        Wait wait = metric(unavailable, () -> waitTime(params), null, "waitP95Ms","waitSamples");
        Cost cost = metric(unavailable, () -> cost(params), new Cost(null,null), "confirmedCostMicros","reservedCostMicros");
        Channel attempts=scope.provider()==null ? null : metric(unavailable,() -> channel(params),null,"channel");
        return new Report(now, "UTC+08:00", period.from(), period.to(), period.costFrom(), period.costTo(),
                volume.accepted(), volume.succeeded(), volume.failed(), queue.queued(), wait == null ? null : wait.p95(),
                wait == null ? null : wait.samples(), volume.unclaimed(), volume.missingTerminalTime(), queue.frozenCredits(),
                cost.confirmed(), cost.reserved(), List.copyOf(unavailable),attempts);
    }

    private Volume volume(MapSqlParameterSource params) {
        return db.queryForObject("""
                SELECT
                  (SELECT COUNT(*) FROM creation_task WHERE created_at>=:from AND created_at<:to
                    AND (:model IS NULL OR model_id=:model)) accepted,
                  (SELECT COUNT(*) FROM creation_task WHERE status='SUCCEEDED' AND terminal_at>=:from AND terminal_at<:to
                    AND (:model IS NULL OR model_id=:model)) succeeded,
                  (SELECT COUNT(*) FROM creation_task WHERE status='FAILED' AND terminal_at>=:from AND terminal_at<:to
                    AND (:model IS NULL OR model_id=:model)) failed,
                  (SELECT COUNT(*) FROM creation_task t WHERE t.created_at>=:from AND t.created_at<:to
                    AND (:model IS NULL OR t.model_id=:model) AND NOT EXISTS
                      (SELECT 1 FROM task_attempt a WHERE a.task_id=t.task_id AND a.attempt_no=1)) unclaimed,
                  (SELECT COUNT(*) FROM creation_task WHERE status IN ('SUCCEEDED','FAILED','CANCELLED')
                    AND terminal_at IS NULL AND (:model IS NULL OR model_id=:model)) missing_terminal
                """, params, (row, i) -> new Volume(row.getLong(1), row.getLong(2), row.getLong(3),
                row.getLong(4), row.getLong(5)));
    }

    private Queue queue(MapSqlParameterSource params, Scope scope) {
        if (scope.model() == null) {
            return db.queryForObject("""
                    SELECT (SELECT COUNT(*) FROM creation_task WHERE status='QUEUED'),
                           (SELECT COALESCE(SUM(frozen),0) FROM credit_account)
                    """, params, (row, i) -> new Queue(row.getLong(1), row.getLong(2)));
        }
        return db.queryForObject("""
                SELECT COUNT(CASE WHEN status='QUEUED' THEN 1 END), COALESCE(SUM(cost_credits),0)
                  FROM creation_task WHERE model_id=:model AND status IN
                """ + ACTIVE, params, (row, i) -> new Queue(row.getLong(1), row.getLong(2)));
    }

    private Wait waitTime(MapSqlParameterSource params) {
        return db.query("""
                WITH samples AS (
                    SELECT a.task_id,TIMESTAMPDIFF(MICROSECOND,t.created_at,a.created_at) DIV 1000 wait_ms
                      FROM task_attempt a JOIN creation_task t ON t.task_id=a.task_id
                     WHERE a.attempt_no=1 AND a.created_at>=:from AND a.created_at<:to
                       AND a.created_at>=t.created_at AND (:provider IS NULL OR a.provider_id=:provider)
                       AND (:model IS NULL OR t.model_id=:model)
                ), ranked AS (
                    SELECT wait_ms,COUNT(*) OVER() sample_count,
                           ROW_NUMBER() OVER(ORDER BY wait_ms,task_id) sample_rank FROM samples
                )
                SELECT wait_ms,sample_count FROM ranked WHERE sample_rank=CEIL(0.95*sample_count)
                """, params, (row, i) -> new Wait(row.getLong(1), row.getLong(2)))
                .stream().findFirst().orElse(new Wait(null,0));
    }

    private Cost cost(MapSqlParameterSource params) {
        return db.queryForObject("""
                SELECT SUM(COALESCE(actual_cost,0)),
                       SUM(CASE WHEN actual_cost IS NULL THEN estimated_cost ELSE 0 END)
                  FROM model_cost_ledger l WHERE budget_day>=:costFrom AND budget_day<:costTo
                   AND (:provider IS NULL OR l.provider_id=:provider)
                   AND (:model IS NULL OR EXISTS (SELECT 1 FROM task_attempt a JOIN creation_task t ON t.task_id=a.task_id
                         WHERE a.attempt_id=l.attempt_id AND t.model_id=:model))
                """, params, (row, i) -> new Cost(row.getObject(1, Long.class), row.getObject(2, Long.class)));
    }

    Filters filters() {
        return new Filters(
                jdbc.query("SELECT model_id,name FROM ai_model ORDER BY model_id",(r,n) -> new Option(r.getString(1),r.getString(2))),
                jdbc.query("SELECT provider_id,name FROM ai_provider ORDER BY provider_id",(r,n) -> new Option(r.getString(1),r.getString(2))));
    }

    private Scope scope(String provider,String model) {
        Long channel=provider==null ? null : identifier(provider,"INVALID_PROVIDER","请选择有效的渠道。");
        if (channel!=null && jdbc.queryForList("SELECT provider_id FROM ai_provider WHERE provider_id=?",Long.class,channel).isEmpty()) {
            throw new ApiException(BAD_REQUEST,"INVALID_PROVIDER","请选择有效的渠道。",null);
        }
        Long selectedModel=model==null ? null : identifier(model,"INVALID_MODEL","请选择有效的模型。");
        if (selectedModel!=null && jdbc.queryForList("SELECT model_id FROM ai_model WHERE model_id=?",Long.class,selectedModel).isEmpty()) {
            throw new ApiException(BAD_REQUEST,"INVALID_MODEL","请选择有效的模型。",null);
        }
        return new Scope(channel,selectedModel);
    }

    private static long identifier(String value,String code,String message) {
        try { return com.lingcanvas.ai.trade.Trade.id(value); }
        catch (IllegalArgumentException invalid) { throw new ApiException(BAD_REQUEST,code,message,null); }
    }

    private Channel channel(MapSqlParameterSource params) {
        return db.queryForObject("""
                WITH finished AS (
                    SELECT a.attempt_id,a.status,TIMESTAMPDIFF(MICROSECOND,a.created_at,a.updated_at) DIV 1000 elapsed
                      FROM task_attempt a JOIN creation_task t ON t.task_id=a.task_id
                     WHERE a.provider_id=:provider AND a.status IN ('SUCCEEDED','FAILED')
                       AND a.updated_at>=:from AND a.updated_at<:to AND (:model IS NULL OR t.model_id=:model)
                ), ranked AS (
                    SELECT elapsed,ROW_NUMBER() OVER(ORDER BY elapsed,attempt_id) sample_rank,COUNT(*) OVER() samples
                      FROM finished WHERE elapsed>=0
                )
                SELECT (SELECT COUNT(*) FROM task_attempt a JOIN creation_task t ON t.task_id=a.task_id
                         WHERE a.provider_id=:provider AND a.created_at>=:from AND a.created_at<:to
                           AND (:model IS NULL OR t.model_id=:model)),
                       (SELECT COUNT(*) FROM finished WHERE status='SUCCEEDED'),
                       (SELECT COUNT(*) FROM finished WHERE status='FAILED'),
                       (SELECT elapsed FROM ranked WHERE sample_rank=CEIL(0.95*samples)),
                       (SELECT breaker_state FROM provider_runtime WHERE provider_id=:provider)
                """,params,(r,n) -> new Channel(r.getLong(1),r.getLong(2),r.getLong(3),
                r.getObject(4,Long.class),r.getString(5)));
    }

    private static Period period(Instant now, String from, String to) {
        var range = OpsTimeRange.parse(now, from, to);
        var budgetEnd = range.to().atOffset(BUDGET_ZONE);
        LocalDate endDay = budgetEnd.toLocalDate();
        if (!budgetEnd.toLocalTime().equals(java.time.LocalTime.MIDNIGHT)) endDay = endDay.plusDays(1);
        return new Period(range.from(), range.to(), range.from().atOffset(BUDGET_ZONE).toLocalDate(), endDay);
    }

    private static <T> T metric(List<String> unavailable, Supplier<T> query, T fallback, String... fields) {
        try {
            return query.get();
        } catch (TransientDataAccessException | DataAccessResourceFailureException trouble) {
            LOG.warn("Ops metrics unavailable group={} type={}", fields[0], trouble.getClass().getSimpleName());
            unavailable.addAll(List.of(fields));
            return fallback;
        }
    }
}
