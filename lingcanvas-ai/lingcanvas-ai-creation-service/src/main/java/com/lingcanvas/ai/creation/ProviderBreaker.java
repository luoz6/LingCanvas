package com.lingcanvas.ai.creation;

import org.springframework.jdbc.core.JdbcTemplate;

/** The caller holds the task and channel slot locks for claim and feedback. */
final class ProviderBreaker {
    enum Feedback { SUCCESS, FAULT, NEUTRAL }

    record State(String state, long epoch, int failures, Long probe, boolean due) {
        boolean permitsClaim() { return "CLOSED".equals(state) || due; }
    }

    private static final int FAILURE_THRESHOLD = 5;
    private final JdbcTemplate db;

    ProviderBreaker(JdbcTemplate db) {
        this.db = db;
    }

    long claim(TaskQueue.Claim claim, State state) {
        if ("CLOSED".equals(state.state())) return state.epoch();

        long epoch = Math.addExact(state.epoch(), 1);
        db.update("""
                UPDATE provider_runtime SET breaker_state='HALF_OPEN',breaker_epoch=?,
                       probe_attempt_id=?,probe_lease_until=UTC_TIMESTAMP(3)+INTERVAL 5 MINUTE,open_until=NULL
                 WHERE provider_id=?
                """, epoch, claim.attempt(), claim.provider());
        return epoch;
    }

    void feedback(TaskQueue.Claim claim, Feedback outcome) {
        Long epoch=epoch(claim);
        if (epoch==null) return;
        if (db.update("""
                UPDATE route_decision SET provider_outcome=? WHERE attempt_id=? AND provider_outcome IS NULL
                """,outcome.name(),claim.attempt())!=1) return;
        State state = lock(claim.provider());
        if (state==null || state.epoch()!=epoch) return;
        boolean probe = "HALF_OPEN".equals(state.state()) && Long.valueOf(claim.attempt()).equals(state.probe());
        if (!probe && !"CLOSED".equals(state.state())) return;

        if (outcome==Feedback.SUCCESS) {
            if (probe) {
                db.update("""
                        UPDATE provider_runtime SET breaker_state='CLOSED',breaker_epoch=breaker_epoch+1,
                               failure_count=0,probe_attempt_id=NULL,probe_lease_until=NULL WHERE provider_id=?
                        """,claim.provider());
            } else if (state.failures()!=0) {
                db.update("UPDATE provider_runtime SET failure_count=0 WHERE provider_id=?",claim.provider());
            }
        } else if (outcome==Feedback.FAULT || probe) {
            int failures = state.failures()+(outcome==Feedback.FAULT ? 1 : 0);
            if (probe || failures>=FAILURE_THRESHOLD) {
                db.update("""
                        UPDATE provider_runtime SET breaker_state='OPEN',breaker_epoch=breaker_epoch+1,failure_count=?,
                               open_until=UTC_TIMESTAMP(3)+INTERVAL 60 SECOND,probe_attempt_id=NULL,probe_lease_until=NULL
                         WHERE provider_id=?
                        """,failures,claim.provider());
            } else {
                db.update("UPDATE provider_runtime SET failure_count=? WHERE provider_id=?",failures,claim.provider());
            }
        }
    }

    boolean permitsAuthorization(TaskQueue.Claim claim) {
        Long epoch=epoch(claim);
        if (epoch==null) return true;
        State state=lock(claim.provider());
        return state!=null && state.epoch()==epoch && ("CLOSED".equals(state.state())
                || ("HALF_OPEN".equals(state.state()) && !state.due() && Long.valueOf(claim.attempt()).equals(state.probe())));
    }

    private Long epoch(TaskQueue.Claim claim) {
        var epochs=db.query("SELECT breaker_epoch FROM route_decision WHERE attempt_id=?",
                (r,n) -> r.getObject(1,Long.class),claim.attempt());
        return epochs.isEmpty() ? null : epochs.get(0);
    }

    State lock(long provider) {
        var locked=db.queryForList("""
                SELECT provider_id FROM provider_runtime WHERE provider_id=? FOR UPDATE
                """,Long.class,provider);
        if (locked.isEmpty()) return null;
        return db.query("""
                SELECT breaker_state,breaker_epoch,failure_count,probe_attempt_id,
                       CASE breaker_state WHEN 'OPEN' THEN open_until<=UTC_TIMESTAMP(3)
                         WHEN 'HALF_OPEN' THEN probe_lease_until<=UTC_TIMESTAMP(3) ELSE FALSE END
                  FROM provider_runtime WHERE provider_id=? FOR UPDATE
                """,(r,n) -> new State(r.getString(1),r.getLong(2),r.getInt(3),r.getObject(4,Long.class),
                r.getBoolean(5)),provider).get(0);
    }
}
