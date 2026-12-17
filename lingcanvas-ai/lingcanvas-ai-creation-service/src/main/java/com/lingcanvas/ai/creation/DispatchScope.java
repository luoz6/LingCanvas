package com.lingcanvas.ai.creation;

import com.lingcanvas.ai.creation.api.ApiException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import static org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE;

@Component
class DispatchScope {
    enum Scope { PROVIDER, MODEL }
    private final JdbcTemplate db;
    private final Scope scope;

    DispatchScope(JdbcTemplate db,@Value("${AI_DISPATCH_SCOPE:PROVIDER}") String scope) {
        this.db=db;
        this.scope=Scope.valueOf(scope);
    }

    boolean model() { return scope==Scope.MODEL; }

    boolean permitsNewWork() {
        // Shared lock drains admissions and claims before the switch can take the exclusive lock.
        return Boolean.TRUE.equals(db.queryForObject("""
                SELECT NOT paused AND dispatch_scope=? FROM model_dispatch_control WHERE control_id=1 FOR SHARE
                """,Boolean.class,scope.name()));
    }

    void requireAdmission() {
        if (!permitsNewWork()) {
            throw new ApiException(SERVICE_UNAVAILABLE,"DISPATCH_PAUSED","创作队列正在切换，请稍后重试。",null);
        }
    }

    long arrival(long model) {
        if (!model()) return model==302 ? 0 : TaskQueue.localArrival(db);
        long position=db.queryForObject("""
                SELECT COALESCE((SELECT virtual_position FROM model_dispatch_clock WHERE model_id=?),0)
                """,Long.class,model);
        return Math.addExact(position,TaskQueue.DISPATCH_STRIDE);
    }
}
