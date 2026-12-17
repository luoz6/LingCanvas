package com.lingcanvas.ai.creation;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import static com.lingcanvas.ai.creation.TaskQueue.requireOne;

/** All mutations run inside the attempt transaction, after locking its slot. */
@Component
class WanConcurrency {
    private final JdbcTemplate db;
    private final boolean enabled;
    private final int successesPerIncrease;
    private final int cooldownSeconds;

    WanConcurrency(JdbcTemplate db, @Value("${AI_WAN_AIMD_ENABLED:false}") boolean enabled,
                   @Value("${AI_WAN_AIMD_SUCCESSES:8}") int successesPerIncrease,
                   @Value("${AI_WAN_AIMD_COOLDOWN_SECONDS:30}") int cooldownSeconds) {
        if (successesPerIncrease<=0 || cooldownSeconds<=0) {
            throw new IllegalArgumentException("AIMD success threshold and cooldown must be positive");
        }
        this.db=db;
        this.enabled=enabled;
        this.successesPerIncrease=successesPerIncrease;
        this.cooldownSeconds=cooldownSeconds;
    }

    record Window(int limit,Long epoch) {}
    private record State(int limit,int successes,long epoch,boolean cooling) {}

    private State lock() {
        // Evaluate the clock after acquiring the row lock.
        db.queryForObject("SELECT provider_id FROM wan_concurrency WHERE provider_id=402 FOR UPDATE",Long.class);
        return db.queryForObject("""
                SELECT current_limit,success_count,throttle_epoch,COALESCE(cooldown_until>UTC_TIMESTAMP(3),FALSE)
                  FROM wan_concurrency WHERE provider_id=402 FOR UPDATE
                """,(r,i)->new State(r.getInt(1),r.getInt(2),r.getLong(3),r.getBoolean(4)));
    }

    Window window(int hardLimit) {
        if (!enabled) return new Window(hardLimit,null);
        var state=lock();
        return new Window(Math.min(hardLimit,state.limit()),state.epoch());
    }

    boolean adaptive() { return enabled; }

    void succeeded(long attempt) {
        Long epoch=attemptEpoch(attempt);
        if (epoch==null) return;
        var state=lock();
        if (epoch!=state.epoch() || state.cooling()) return;
        int ceiling=ceiling();
        // An administrative cap (including a pause) limits admission, not the learned window.
        if (state.limit()>=ceiling) return;
        int limit=state.limit();
        int successes=state.successes()+1;
        if (successes>=successesPerIncrease) {
            limit++;
            successes=0;
        }
        requireOne(db.update("UPDATE wan_concurrency SET current_limit=?,success_count=? WHERE provider_id=402",
                limit,successes));
    }

    void throttled(long attempt) {
        Long epoch=attemptEpoch(attempt);
        if (epoch==null) return;
        var state=lock();
        // Several in-flight attempts can hit the same upstream throttle. Reduce once per epoch.
        if (epoch!=state.epoch()) return;
        requireOne(db.update("""
                UPDATE wan_concurrency SET current_limit=?,success_count=0,throttle_epoch=throttle_epoch+1,
                       cooldown_until=TIMESTAMPADD(SECOND,?,UTC_TIMESTAMP(3)) WHERE provider_id=402
                """,Math.max(1,Math.min(state.limit(),ceiling())/2),cooldownSeconds));
    }

    private int ceiling() {
        // Feedback transactions use READ COMMITTED so this does not lock provider rows after slots.
        return db.queryForObject("""
                SELECT IF(p.status='ACTIVE', (SELECT COUNT(*) FROM provider_slot s
                         WHERE s.provider_id=p.provider_id AND s.slot_no BETWEEN 1 AND p.concurrency_limit), 0)
                  FROM ai_provider p WHERE p.provider_id=402
                """,Integer.class);
    }

    private Long attemptEpoch(long attempt) {
        if (!enabled) return null;
        return db.queryForObject("SELECT throttle_epoch FROM wan_submission WHERE attempt_id=?",
                Long.class,attempt);
    }
}
