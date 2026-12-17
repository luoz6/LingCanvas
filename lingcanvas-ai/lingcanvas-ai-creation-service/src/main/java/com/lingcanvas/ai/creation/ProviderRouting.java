package com.lingcanvas.ai.creation;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
class ProviderRouting {
    private enum Mode { FIXED, SHADOW, ACTIVE }
    private record Metric(int samples,long p50,double errorRate) {}
    private record Snapshot(Instant at,Map<Long,Metric> metrics) {}
    record Plan(Instant at, RoutingPolicy policy, List<RoutingPolicy.Candidate> candidates) {}
    private static final Logger LOG=LoggerFactory.getLogger(ProviderRouting.class);
    private static final int MIN_SAMPLES=20;
    private final JdbcTemplate db;
    private final JdbcTemplate sampling;
    private final ObjectMapper json;
    private final WanConcurrency wanWindow;
    private final WanClient wan;
    private final Mode mode;
    private final RoutingPolicy policy;
    private final String localProviders;
    private volatile Snapshot snapshot=new Snapshot(Instant.EPOCH,Map.of());

    ProviderRouting(JdbcTemplate db,DataSource source,ObjectMapper json,WanConcurrency wanWindow,WanClient wan,
                  String mode,String policy) {
        this(db,source,json,wanWindow,wan,mode,policy,"AUTO","",new DispatchScope(db,"PROVIDER"));
    }

    @Autowired
    ProviderRouting(JdbcTemplate db,DataSource source,ObjectMapper json,WanConcurrency wanWindow,WanClient wan,
                  @Value("${AI_ROUTING_MODE:FIXED}") String mode,
                  @Value("${AI_ROUTING_SHADOW_POLICY:AUTO}") String shadowPolicy,
                  @Value("${AI_ROUTING_ACTIVE_POLICY:AUTO}") String activePolicy,
                  @Value("${AI_ROUTING_DEMO_PROVIDERS:}") String demoProviders, DispatchScope scope) {
        this.db=db;
        this.sampling=new JdbcTemplate(source);
        sampling.setQueryTimeout(2);
        this.json=json;
        this.wanWindow=wanWindow;
        this.wan=wan;
        this.mode=Mode.valueOf(mode);
        if (active() && !scope.model()) throw new IllegalArgumentException("ACTIVE routing requires MODEL dispatch");
        this.policy=RoutingPolicy.valueOf(active() ? activePolicy : shadowPolicy);
        var configured=new TreeSet<Long>(Set.of(401L));
        if (!demoProviders.isBlank()) {
            for (String entry : demoProviders.split(",",-1)) {
                long provider=Long.parseLong(entry.strip());
                if (provider<=0 || provider==402) throw new IllegalArgumentException("Invalid demo provider ID");
                configured.add(provider);
            }
        }
        if (configured.size()>16) throw new IllegalArgumentException("Too many demo providers");
        this.localProviders=configured.stream().map(String::valueOf).collect(Collectors.joining(","));
    }

    boolean active() { return mode==Mode.ACTIVE; }
    String demoProviders() { return active() ? localProviders : "401"; }
    String configuredDemoProviders() { return localProviders; }

    private RoutingPolicy taskPolicy(long task) {
        String saved=db.queryForObject("SELECT routing_policy FROM creation_task WHERE task_id=?",String.class,task);
        // Queued tasks from earlier releases retain their server policy during rollout.
        return saved==null ? policy : RoutingPolicy.valueOf(saved);
    }

    boolean hasAlternate(TaskQueue.Claim claim) {
        if (taskPolicy(claim.task())==RoutingPolicy.FIXED) return false;
        return Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS (
                    SELECT 1 FROM ai_model_route r JOIN ai_provider p ON p.provider_id=r.provider_id
                    JOIN provider_runtime h ON h.provider_id=p.provider_id
                    WHERE r.model_id=(SELECT model_id FROM creation_task WHERE task_id=?)
                      AND r.provider_id<>? AND FIND_IN_SET(r.provider_id,?)>0
                      AND r.status='ACTIVE' AND r.upstream_model='demo-illustration-v1' AND p.status='ACTIVE'
                      AND EXISTS (SELECT 1 FROM provider_slot s WHERE s.provider_id=p.provider_id
                                       AND s.slot_no BETWEEN 1 AND p.concurrency_limit)
                )
                """,Boolean.class,claim.task(),claim.provider(),demoProviders()));
    }

    @Scheduled(fixedDelay=60_000)
    void updateStatistics() {
        if (mode==Mode.FIXED) return;
        try {
            var metrics=new HashMap<Long,Metric>();
            Instant at=sampling.queryForObject("SELECT UTC_TIMESTAMP(3)",
                    (r,n) -> r.getObject(1,LocalDateTime.class).toInstant(ZoneOffset.UTC));
            sampling.query("""
                    WITH durations AS (
                        SELECT a.provider_id,a.attempt_id,
                               GREATEST(1,TIMESTAMPDIFF(MICROSECOND,a.created_at,a.updated_at) DIV 1000) ms,
                               IF(d.breaker_epoch IS NOT NULL, IF(d.provider_outcome='FAULT',1,0),
                                  IF(a.status='FAILED' AND a.attempt_id=t.current_attempt_id
                                     AND t.failure_code IN ('PROVIDER_FAILED','PROVIDER_REJECTED','GENERATION_FAILED'),1,0)) fault
                          FROM provider_runtime p JOIN task_attempt a ON a.provider_id=p.provider_id
                          JOIN creation_task t ON t.task_id=a.task_id
                          LEFT JOIN route_decision d ON d.attempt_id=a.attempt_id
                         WHERE a.status IN ('SUCCEEDED','FAILED') AND a.updated_at>=? AND a.updated_at<?
                    ), ranked AS (
                        SELECT provider_id,ms,COUNT(*) OVER(PARTITION BY provider_id) samples,
                               AVG(fault) OVER(PARTITION BY provider_id) error_rate,
                               ROW_NUMBER() OVER(PARTITION BY provider_id ORDER BY ms,attempt_id) ordered
                          FROM durations
                    )
                    SELECT provider_id,ms,samples,error_rate FROM ranked WHERE ordered=CEIL(samples/2)
                    """,r -> {
                metrics.put(r.getLong(1),new Metric(r.getInt(3),r.getLong(2),r.getDouble(4)));
            },local(at.minus(Duration.ofMinutes(10))),local(at));
            snapshot=new Snapshot(at,Map.copyOf(metrics));
        } catch (DataAccessException unavailable) {
            LOG.warn("Routing statistics unavailable type={}",unavailable.getClass().getSimpleName());
        }
    }

    void record(TaskQueue.Claim claim) {
        long model=db.queryForObject("SELECT model_id FROM creation_task WHERE task_id=?",Long.class,claim.task());
        Long epoch=claim.provider()==402 ? db.queryForObject("SELECT throttle_epoch FROM wan_submission WHERE attempt_id=?",
                Long.class,claim.attempt()) : null;
        if (mode==Mode.FIXED) {
            insert(claim,model,epoch,null,RoutingPolicy.FIXED,Instant.now(),List.of(),null,"FIXED_ROUTE");
            return;
        }
        Plan plan;
        try {
            plan=plan(claim,model,false,policy);
        } catch (org.springframework.dao.QueryTimeoutException timeout) {
            insert(claim,model,epoch,null,policy,Instant.now(),List.of(),null,"SHADOW_UNAVAILABLE");
            return;
        }
        var recommended=policy.choose(plan.candidates());
        String reason=recommended==null ? "SHADOW_NO_CANDIDATE"
                : recommended.providerId()==claim.provider() ? "SHADOW_MATCH" : "SHADOW_DIFFERS";
        insert(claim,model,epoch,null,policy,plan.at(),plan.candidates(),recommended==null ? null : recommended.providerId(),reason);
    }

    void recordActive(TaskQueue.Claim claim,long model,Long throttleEpoch,long breakerEpoch,Plan plan) {
        insert(claim,model,throttleEpoch,breakerEpoch,plan.policy(),plan.at(),plan.candidates(),null,"ACTIVE_ROUTE");
    }

    Plan plan(TaskQueue.Claim claim,long model) {
        return plan(claim,model,true,taskPolicy(claim.task()));
    }

    private Plan plan(TaskQueue.Claim claim,long model,boolean beforeClaim,RoutingPolicy selected) {
        Snapshot sample=snapshot;
        Instant now=Instant.now();
        if (Duration.between(sample.at(),now).compareTo(Duration.ofMinutes(2))>0) sample=new Snapshot(now,Map.of());
        String providers=selected==RoutingPolicy.FIXED ? "401" : demoProviders();
        return new Plan(sample.at(),selected,candidates(claim,model,sample,beforeClaim,providers));
    }

    private List<RoutingPolicy.Candidate> candidates(TaskQueue.Claim claim,long model,Snapshot sample,
                                                     boolean beforeClaim,String providers) {
        long queued=sampling.queryForObject("""
                SELECT COUNT(*) FROM creation_task WHERE model_id=? AND status='QUEUED' AND next_run_at<=UTC_TIMESTAMP(3)
                """,Long.class,model);
        long demand=Math.max(1,queued+(beforeClaim ? 0 : 1));
        return sampling.query("""
                SELECT p.provider_id,r.priority,h.baseline_ms,h.estimated_micros,p.status,r.status route_status,
                       r.upstream_model,w.current_limit,
                       (h.breaker_state='CLOSED' OR (h.breaker_state='OPEN' AND h.open_until<=UTC_TIMESTAMP(3))
                           OR (h.breaker_state='HALF_OPEN' AND h.probe_lease_until<=UTC_TIMESTAMP(3))) breaker_ready,
                       EXISTS(SELECT 1 FROM task_attempt a WHERE a.task_id=? AND a.provider_id=p.provider_id) previously_tried,
                       (SELECT COUNT(*) FROM provider_slot WHERE provider_id=p.provider_id AND slot_no BETWEEN 1 AND p.concurrency_limit) cap,
                       (SELECT COUNT(*) FROM provider_slot WHERE provider_id=p.provider_id AND status<>'FREE'
                          AND (attempt_id IS NULL OR attempt_id<>?)) busy,
                       (SELECT COUNT(*) FROM provider_slot WHERE provider_id=p.provider_id AND slot_no BETWEEN 1 AND p.concurrency_limit
                          AND (status='FREE' OR attempt_id=?)) free
                  FROM ai_model_route r JOIN ai_provider p ON p.provider_id=r.provider_id
                  JOIN provider_runtime h ON h.provider_id=p.provider_id
                  LEFT JOIN wan_concurrency w ON w.provider_id=p.provider_id
                 WHERE r.model_id=? AND (NOT ? OR (? AND p.provider_id=402)
                       OR (NOT ? AND FIND_IN_SET(p.provider_id,?)>0))
                 ORDER BY (p.provider_id=?) DESC,r.priority,p.provider_id LIMIT 16
                """,(r,n) -> {
            long provider=r.getLong("provider_id");
            int cap=r.getInt("cap");
            Integer adaptive=r.getObject("current_limit",Integer.class);
            if (provider==402 && wanWindow.adaptive() && adaptive!=null) cap=Math.min(cap,adaptive);
            long available=Math.max(0,Math.min(r.getLong("free"),cap-r.getLong("busy")));
            boolean compatible=model==302
                    ? provider==402 && wan.user>0 && claim.user()==wan.user && WanClient.MODEL.equals(r.getString("upstream_model"))
                    : provider!=402 && "demo-illustration-v1".equals(r.getString("upstream_model"));
            String reason=!compatible ? "INCOMPATIBLE"
                    : !"ACTIVE".equals(r.getString("status")) || !"ACTIVE".equals(r.getString("route_status")) ? "DISABLED"
                    : beforeClaim && model!=302 && r.getBoolean("previously_tried") ? "PREVIOUSLY_TRIED"
                    : beforeClaim && !r.getBoolean("breaker_ready") ? "BREAKER_UNAVAILABLE"
                    : available==0 ? "NO_SLOT" : "ELIGIBLE";
            Metric observed=sample.metrics().get(provider);
            int count=observed==null ? 0 : observed.samples();
            long duration=count<MIN_SAMPLES ? r.getLong("baseline_ms") : observed.p50();
            long waves=cap==0 ? 0 : (demand-1)/cap+1;
            long eta=waves==0 || duration>Long.MAX_VALUE/waves ? Long.MAX_VALUE : duration*waves;
            return new RoutingPolicy.Candidate(provider,r.getInt("priority"),eta,r.getLong("estimated_micros"),
                    observed==null ? 0 : observed.errorRate(),count,cap,available,reason);
        },claim.task(),claim.attempt(),claim.attempt(),model,beforeClaim,model==302,model==302,providers,claim.provider());
    }

    private void insert(TaskQueue.Claim claim,long model,Long epoch,Long breakerEpoch,RoutingPolicy policy,Instant at,
                        List<RoutingPolicy.Candidate> candidates,Long alternate,String reason) {
        try {
            db.update("""
                    INSERT INTO route_decision(attempt_id,task_id,model_id,throttle_epoch,breaker_epoch,policy,stats_at,
                                               candidate_summary,chosen_provider,shadow_provider,reason_code)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?)
                    """,claim.attempt(),claim.task(),model,epoch,breakerEpoch,policy.name(),local(at),json.writeValueAsString(candidates),
                    claim.provider(),alternate,reason);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("Could not encode routing decision",error);
        }
    }

    private static LocalDateTime local(Instant at) { return LocalDateTime.ofInstant(at,ZoneOffset.UTC); }
}
