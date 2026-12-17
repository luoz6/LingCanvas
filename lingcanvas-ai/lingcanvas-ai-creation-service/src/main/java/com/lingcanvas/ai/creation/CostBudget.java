package com.lingcanvas.ai.creation;

import java.time.LocalDate;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import static com.lingcanvas.ai.creation.TaskQueue.requireOne;

/** Daily counters for paid model calls. Callers hold the task lock and own the transaction. */
@Component
class CostBudget {
    static final long WAN_ESTIMATE_MICROS = 140_000;
    private static final Logger LOG = LoggerFactory.getLogger(CostBudget.class);

    private final JdbcTemplate db;
    private final long platformLimit;
    private final long providerLimit;
    private final long userLimit;

    CostBudget(JdbcTemplate db,
               @Value("${AI_BUDGET_PLATFORM_DAILY_MICROS:280000}") long platformLimit,
               @Value("${AI_BUDGET_WAN_DAILY_MICROS:280000}") long providerLimit,
               @Value("${AI_BUDGET_USER_DAILY_CALLS:2}") long userLimit) {
        if (platformLimit < 0 || providerLimit < 0 || userLimit < 0) {
            throw new IllegalArgumentException("Daily budget limits must be nonnegative");
        }
        this.db = db;
        this.platformLimit = platformLimit;
        this.providerLimit = providerLimit;
        this.userLimit = userLimit;
    }

    private record Scope(String type, long id, long limit, boolean countsCalls) {
        long reservation(long estimate) {
            return countsCalls ? 1 : estimate;
        }
    }

    private record Balance(long reserved, long used) {
        boolean fits(long limit, long amount) {
            return used <= limit && reserved <= limit - used && amount <= limit - used - reserved;
        }
    }

    long remainingWanMicros() {
        long platform=platformLimit, provider=providerLimit;
        record Usage(String type,Balance balance) {}
        var used=db.query("""
                SELECT scope_type,reserved_value,used_value FROM budget_daily
                 WHERE biz_day=DATE(UTC_TIMESTAMP(3)+INTERVAL 8 HOUR)
                   AND ((scope_type='PLATFORM' AND scope_id=0) OR (scope_type='PROVIDER' AND scope_id=402))
                """,(r,n) -> new Usage(r.getString(1),new Balance(r.getLong(2),r.getLong(3))));
        for (var row : used) {
            if ("PLATFORM".equals(row.type())) platform=remaining(platform,row.balance());
            else provider=remaining(provider,row.balance());
        }
        return Math.min(platform,provider);
    }

    private static long remaining(long limit,Balance balance) {
        return balance.fits(limit,0) ? limit-balance.used()-balance.reserved() : 0;
    }

    private record Cost(LocalDate day, long estimate, boolean settled) {}

    private List<Scope> scopes(TaskQueue.Claim claim) {
        // Every transition acquires shared rows in platform -> provider -> user order.
        return List.of(new Scope("PLATFORM", 0, platformLimit, false),
                       new Scope("PROVIDER", claim.provider(), providerLimit, false),
                       new Scope("USER", claim.user(), userLimit, true));
    }

    boolean reserve(TaskQueue.Claim claim) {
        LocalDate day = db.queryForObject("SELECT DATE(UTC_TIMESTAMP(3) + INTERVAL 8 HOUR)", LocalDate.class);
        if (!reserve(claim, day, WAN_ESTIMATE_MICROS)) return false;
        requireOne(db.update("""
                INSERT INTO model_cost_ledger(attempt_id,provider_id,budget_day,estimated_cost,status)
                VALUES (?,?,?,?,'RESERVED')
                """, claim.attempt(), claim.provider(), day, WAN_ESTIMATE_MICROS));
        return true;
    }

    private boolean reserve(TaskQueue.Claim claim, LocalDate day, long estimate) {
        var scopes = scopes(claim);
        if (!fits(scopes, day, estimate)) return false;
        for (var scope : scopes) {
            requireOne(db.update("""
                    UPDATE budget_daily SET reserved_value=reserved_value+?
                     WHERE scope_type=? AND scope_id=? AND biz_day=?
                    """, scope.reservation(estimate), scope.type(), scope.id(), day));
        }
        return true;
    }

    private boolean fits(List<Scope> scopes, LocalDate day, Long newEstimate) {
        for (var scope : scopes) {
            db.update("""
                    INSERT INTO budget_daily(scope_type,scope_id,biz_day,limit_value)
                    VALUES (?,?,?,?) ON DUPLICATE KEY UPDATE limit_value=?
                    """, scope.type(), scope.id(), day, scope.limit(), scope.limit());
            var balance = db.queryForObject("""
                    SELECT reserved_value,used_value FROM budget_daily
                     WHERE scope_type=? AND scope_id=? AND biz_day=? FOR UPDATE
                    """, (row, i) -> new Balance(row.getLong(1), row.getLong(2)), scope.type(), scope.id(), day);
            long additional = newEstimate==null ? 0 : scope.reservation(newEstimate);
            if (!balance.fits(scope.limit(), additional)) {
                LOG.debug("Daily generation budget exhausted: {} on {}", scope.type(), day);
                return false;
            }
        }
        return true;
    }

    boolean authorize(TaskQueue.Claim claim) {
        var cost = lockCost(claim);
        if (cost.settled()) throw new IllegalStateException("Cost already settled");
        var day = db.queryForObject("""
                SELECT DATE(authorized_at + INTERVAL 8 HOUR) FROM wan_submission WHERE attempt_id=?
                """, (row, i) -> row.getObject(1, LocalDate.class), claim.attempt());
        if (day.equals(cost.day())) {
            // An earlier bill can consume more than its estimate between claim and authorization.
            return fits(scopes(claim), day, null);
        }
        // Two dates may be involved around midnight. Always acquire the earlier date first.
        if (day.isBefore(cost.day())) return false;
        for (var scope : scopes(claim)) {
            db.queryForObject("""
                    SELECT reserved_value FROM budget_daily
                     WHERE scope_type=? AND scope_id=? AND biz_day=? FOR UPDATE
                    """, Long.class, scope.type(), scope.id(), cost.day());
        }
        if (!reserve(claim, day, cost.estimate())) return false;
        applyUsage(claim, cost, 0, false);
        requireOne(db.update("UPDATE model_cost_ledger SET budget_day=? WHERE attempt_id=?", day, claim.attempt()));
        return true;
    }

    boolean notSent(TaskQueue.Claim claim) {
        return settle(claim, "NOT_SENT", 0, null);
    }

    boolean rateLimited(TaskQueue.Claim claim) {
        return settle(claim, "RATE_LIMITED", 0, null);
    }

    static boolean reserveWanTrial(JdbcTemplate db, WanClient wan) {
        return reserveWanTrial(db, wan, 1);
    }

    static boolean reserveWanTrial(JdbcTemplate db, WanClient wan, int count) {
        long estimateFen = Math.multiplyExact(WAN_ESTIMATE_MICROS / 10_000, count);
        return db.update("""
                UPDATE wan_trial SET accepted=accepted+?,estimated_fen=estimated_fen+?
                 WHERE provider_id=402 AND accepted<=? AND estimated_fen<=?
                """, count, estimateFen, (long) wan.maxTasks-count, wan.budgetFen-estimateFen)==1;
    }

    boolean confirm(TaskQueue.Claim claim, long amount, String billId) {
        return settle(claim, "CONFIRMED", amount, billId);
    }

    private Cost lockCost(TaskQueue.Claim claim) {
        return db.queryForObject("""
                SELECT budget_day,estimated_cost,actual_cost IS NOT NULL FROM model_cost_ledger
                 WHERE attempt_id=? AND provider_id=? FOR UPDATE
                """, (row, i) -> new Cost(row.getObject(1, LocalDate.class), row.getLong(2), row.getBoolean(3)),
                claim.attempt(), claim.provider());
    }

    private boolean settle(TaskQueue.Claim claim, String state, long amount, String billId) {
        var cost = lockCost(claim);
        if (cost.settled()) return false;
        applyUsage(claim, cost, amount, !"NOT_SENT".equals(state));
        requireOne(db.update("""
                UPDATE model_cost_ledger SET status=?,actual_cost=?,provider_bill_id=? WHERE attempt_id=?
                """, state, amount, billId, claim.attempt()));
        return true;
    }

    private void applyUsage(TaskQueue.Claim claim, Cost cost, long amount, boolean called) {
        for (var scope : scopes(claim)) {
            long reservation = scope.reservation(cost.estimate());
            long usage = scope.countsCalls() && called ? 1 : amount;
            requireOne(db.update("""
                    UPDATE budget_daily SET reserved_value=reserved_value-?,used_value=used_value+?
                     WHERE scope_type=? AND scope_id=? AND biz_day=? AND reserved_value>=?
                    """, reservation, usage, scope.type(), scope.id(), cost.day(), reservation));
            if (called && Boolean.TRUE.equals(db.queryForObject("""
                    SELECT used_value>limit_value OR reserved_value>limit_value-used_value
                      FROM budget_daily WHERE scope_type=? AND scope_id=? AND biz_day=?
                    """, Boolean.class, scope.type(), scope.id(), cost.day()))) {
                LOG.warn("Daily generation budget exceeded after settlement: {} on {}, attempt {}",
                        scope.type(), cost.day(), claim.attempt());
            }
        }
    }
}
