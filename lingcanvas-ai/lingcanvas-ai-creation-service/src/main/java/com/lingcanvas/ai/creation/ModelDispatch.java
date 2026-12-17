package com.lingcanvas.ai.creation;

import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import static com.lingcanvas.ai.creation.TaskQueue.requireOne;
import static com.lingcanvas.ai.trade.Trade.*;

/** Locks a model first. Slot, attempt and fairness mutations share the caller's transaction. */
@Component
class ModelDispatch {
    private record Clock(long position,Long scanPosition,LocalDateTime scanReady,Long scanUser) {}
    private record User(long id,long position,LocalDateTime ready) {}
    private record Task(TaskQueue.Claim claim,long arrival) {}
    private record Progress(long next,int weight) {}
    private final JdbcTemplate db;
    private final AtomicInteger nextModel=new AtomicInteger();

    ModelDispatch(JdbcTemplate db) { this.db=db; }

    List<Long> readyModels(int maxWait,boolean wan,String demoProviders) {
        var ready=db.queryForList("""
                SELECT DISTINCT t.model_id
                  FROM creation_task t JOIN ai_model_route r ON r.model_id=t.model_id
                  JOIN ai_provider p ON p.provider_id=r.provider_id
                 WHERE t.status='QUEUED' AND t.next_run_at<=UTC_TIMESTAMP(3)
                   AND t.created_at>TIMESTAMPADD(SECOND,?,UTC_TIMESTAMP(3))
                   AND p.status='ACTIVE' AND p.concurrency_limit>0 AND r.status='ACTIVE'
                   AND ((t.model_id<>302 AND FIND_IN_SET(r.provider_id,?)>0 AND r.upstream_model='demo-illustration-v1')
                     OR (? AND t.model_id=302 AND r.provider_id=402 AND r.upstream_model=?))
                 ORDER BY t.model_id
                """,Long.class,-maxWait,demoProviders,wan,WanClient.MODEL);
        if (ready.size()<2) return ready;
        int first=Math.floorMod(nextModel.getAndIncrement(),ready.size());
        var order=new java.util.ArrayList<>(ready);
        java.util.Collections.rotate(order,-first);
        return order.subList(0,Math.min(order.size(),16));
    }

    TaskQueue.Claim reserve(long model,int limit,int maxWait,WanClient wan,BiFunction<Long,TaskQueue.Claim,TaskQueue.Claim> reserveSlot) {
        if (db.queryForList("SELECT model_id FROM model_dispatch_clock WHERE model_id=?",Long.class,model).isEmpty()) {
            db.update("INSERT INTO model_dispatch_clock(model_id) VALUES (?) ON DUPLICATE KEY UPDATE model_id=model_dispatch_clock.model_id",model);
        }
        var clock=db.query("""
                SELECT virtual_position,scan_position,scan_ready_at,scan_user_id
                  FROM model_dispatch_clock WHERE model_id=? FOR UPDATE SKIP LOCKED
                """,(r,n) -> new Clock(r.getLong(1),r.getObject(2,Long.class),r.getObject(3,LocalDateTime.class),
                r.getObject(4,Long.class)),model).stream().findFirst().orElse(null);
        if (clock==null) return null;
        boolean live=model==302;
        long provider=live ? 402 : 401;
        var users=users(model,limit,maxWait,clock,live,wan);
        for (var user : users) {
            var jobs=db.query("""
                    SELECT t.task_id,t.user_id,t.cost_credits,t.lease_version,t.params->>'$.prompt',t.dispatch_arrival
                      FROM creation_task t FORCE INDEX(ix_dispatch_user)
                     WHERE t.model_id=? AND t.user_id=? AND t.status='QUEUED' AND t.next_run_at<=UTC_TIMESTAMP(3)
                       AND t.created_at>TIMESTAMPADD(SECOND,?,UTC_TIMESTAMP(3))
                       AND (NOT ? OR t.params->>'$.workspace'=?)
                     ORDER BY t.next_run_at,t.task_id LIMIT 1 FOR UPDATE SKIP LOCKED
                    """,(r,n) -> new Task(new TaskQueue.Claim(r.getLong(1),r.getLong(2),r.getLong(3),id(newId()),r.getLong(4)+1,
                    r.getString(5),false,provider,null),r.getLong(6)),model,user.id(),-maxWait,live,wan.workspace);
            if (jobs.isEmpty()) continue;
            var job=jobs.get(0);
            // Different users may contend on the same channel. Only a committed slot advances the clock.
            var claimed=reserveSlot.apply(model,job.claim());
            if (claimed!=null) {
                advance(model,clock.position(),job.arrival(),user.id());
                return claimed;
            }
        }
        User after=users.size()==limit ? users.get(users.size()-1) : null;
        if (after!=null || clock.scanUser()!=null) {
            db.update("""
                    UPDATE model_dispatch_clock SET scan_position=?,scan_ready_at=?,scan_user_id=? WHERE model_id=?
                    """,after==null ? null : after.position(),after==null ? null : after.ready(),
                    after==null ? null : after.id(),model);
        }
        return null;
    }

    private List<User> users(long model,int limit,int maxWait,Clock clock,boolean live,WanClient wan) {
        String seek=clock.scanUser()==null ? "" : """
                WHERE (position>? OR (position=? AND (ready_at>? OR (ready_at=? AND user_id>?))))
                """;
        Object[] args=clock.scanUser()==null
                ? new Object[]{model,-maxWait,live,wan.user,clock.position(),model,limit}
                : new Object[]{model,-maxWait,live,wan.user,clock.position(),model,
                    clock.scanPosition(),clock.scanPosition(),clock.scanReady(),clock.scanReady(),clock.scanUser(),limit};
        return db.query("""
                WITH queued AS (
                    SELECT user_id,MIN(dispatch_arrival) arrival,MIN(next_run_at) ready_at
                      FROM creation_task WHERE model_id=? AND status='QUEUED' AND next_run_at<=UTC_TIMESTAMP(3)
                       AND created_at>TIMESTAMPADD(SECOND,?,UTC_TIMESTAMP(3))
                       AND (NOT ? OR user_id=?) GROUP BY user_id
                ), ranked AS (
                    SELECT q.user_id,GREATEST(COALESCE(u.next_position,0),q.arrival,?) position,q.ready_at
                      FROM queued q LEFT JOIN model_dispatch_user u ON u.model_id=? AND u.user_id=q.user_id
                )
                SELECT user_id,position,ready_at FROM ranked
                """+seek+" ORDER BY position,ready_at,user_id LIMIT ?",
                (r,n) -> new User(r.getLong(1),r.getLong(2),r.getObject(3,LocalDateTime.class)),args);
    }

    private void advance(long model,long clock,long arrival,long user) {
        db.update("""
                INSERT INTO model_dispatch_user(model_id,user_id) VALUES (?,?)
                ON DUPLICATE KEY UPDATE user_id=model_dispatch_user.user_id
                """,model,user);
        var position=db.queryForObject("""
                SELECT next_position,dispatch_weight FROM model_dispatch_user WHERE model_id=? AND user_id=? FOR UPDATE
                """,(r,n) -> new Progress(r.getLong(1),r.getInt(2)),model,user);
        long start=Math.max(Math.max(clock,arrival),position.next());
        requireOne(db.update("UPDATE model_dispatch_user SET next_position=? WHERE model_id=? AND user_id=?",
                Math.addExact(start,TaskQueue.DISPATCH_STRIDE/position.weight()),model,user));
        requireOne(db.update("""
                UPDATE model_dispatch_clock SET virtual_position=?,scan_position=NULL,scan_ready_at=NULL,scan_user_id=NULL
                 WHERE model_id=?
                """,start,model));
    }
}
