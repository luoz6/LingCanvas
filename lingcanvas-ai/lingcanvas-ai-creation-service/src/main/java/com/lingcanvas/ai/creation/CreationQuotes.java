package com.lingcanvas.ai.creation;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import static com.lingcanvas.ai.trade.Trade.id;
import static org.springframework.http.HttpStatus.NOT_FOUND;

@Component
class CreationQuotes {
    static final int SIZE = 768;
    static final int DEMO_BATCH_LIMIT = 6;
    static final int WAN_BATCH_LIMIT = 2;
    static final int DEMO_PROMPT_LIMIT = 2000;
    static final int WAN_PROMPT_LIMIT = 500;
    record Quote(String modelId, long pricingVersion, long costCredits) {}
    record Size(int width,int height) {}
    record Capabilities(String modelId,String mode,List<Size> sizes,int maxPromptLength,
                        List<RoutingPolicy> strategies,int maxBatchSize,String capabilityVersion) {}
    record Access(Quote quote,Capabilities capabilities) {}
    private record Route(Quote quote,long provider,int priority) {}

    private final JdbcTemplate db;
    private final WanClient wan;
    private final ProviderRouting routing;

    CreationQuotes(JdbcTemplate db, WanClient wan) {
        this(db,wan,null);
    }

    @Autowired
    CreationQuotes(JdbcTemplate db, WanClient wan, ProviderRouting routing) {
        this.db = db;
        this.wan = wan;
        this.routing = routing;
    }

    Quote required(long user, String modelId, boolean lock) {
        return find(user, modelId, lock)
                .orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "MODEL_UNAVAILABLE"));
    }

    Optional<Quote> find(long user, String modelId, boolean lock) {
        return access(user,modelId,lock).map(Access::quote);
    }

    Access requiredAccess(long user,String modelId,boolean lock) {
        return access(user,modelId,lock)
                .orElseThrow(() -> new ResponseStatusException(NOT_FOUND,"MODEL_UNAVAILABLE"));
    }

    Optional<Access> access(long user,String modelId,boolean lock) {
        boolean remote = "302".equals(modelId);
        if (remote && (wan.user <= 0 || user != wan.user)) return Optional.empty();
        boolean active=routing!=null && routing.active();
        String sql = """
                SELECT m.model_id,m.current_pricing_version,p.cost_credits,a.provider_id,r.priority
                  FROM ai_model m JOIN ai_model_pricing p
                    ON p.model_id=m.model_id AND p.pricing_version=m.current_pricing_version
                  JOIN ai_model_route r ON r.model_id=m.model_id AND FIND_IN_SET(r.provider_id,?)>0
                  JOIN ai_provider a ON a.provider_id=r.provider_id
                 WHERE m.model_id=? AND m.status='ACTIVE' AND p.effective_at<=UTC_TIMESTAMP(3)
                   AND r.upstream_model=? AND r.status='ACTIVE' AND a.status='ACTIVE'
                   AND a.concurrency_limit>0
                   AND (NOT ? OR EXISTS (SELECT 1 FROM provider_runtime h WHERE h.provider_id=a.provider_id))
                   AND EXISTS (SELECT 1 FROM provider_slot s WHERE s.provider_id=a.provider_id
                               AND s.slot_no BETWEEN 1 AND a.concurrency_limit)
                 ORDER BY r.priority,a.provider_id
                """;
        var routes=db.query(sql+(lock ? " FOR SHARE" : ""), (r,i) ->
                        new Route(new Quote(r.getString(1),r.getLong(2),r.getLong(3)),r.getLong(4),r.getInt(5)),
                remote ? "402" : active ? routing.configuredDemoProviders() : "401",
                id(modelId),remote ? WanClient.MODEL : "demo-illustration-v1",active);
        var strategies=new ArrayList<RoutingPolicy>();
        if (routes.stream().anyMatch(route -> route.provider()==(remote ? 402 : 401))) strategies.add(RoutingPolicy.FIXED);
        if (active && routes.size()>1) strategies.addAll(List.of(RoutingPolicy.AUTO,RoutingPolicy.FAST,RoutingPolicy.ECONOMY));
        else if (active && strategies.isEmpty() && !routes.isEmpty()) strategies.add(RoutingPolicy.AUTO);
        if (strategies.isEmpty()) return Optional.empty();
        int maxPrompt=remote ? WAN_PROMPT_LIMIT : DEMO_PROMPT_LIMIT;
        int maxBatch=remote ? remainingWanBatch() : DEMO_BATCH_LIMIT;
        // Transient slot occupancy, breaker transitions and trial usage do not invalidate a preview.
        String basis=modelId+"|"+SIZE+"|"+maxPrompt+"|"+strategies+"|"
                +routes.stream().map(r -> r.provider()+":"+r.priority()).toList();
        String version=HexFormat.of().formatHex(TaskDispatcher.sha256(basis.getBytes(StandardCharsets.UTF_8)));
        var capabilities=new Capabilities(modelId,remote ? "LIVE" : "DEMO",List.of(new Size(SIZE,SIZE)),
                maxPrompt,List.copyOf(strategies),maxBatch,version);
        return Optional.of(new Access(routes.get(0).quote(),capabilities));
    }

    private int remainingWanBatch() {
        return db.queryForObject("""
                SELECT GREATEST(0, LEAST(?, ?-accepted, FLOOR((?-estimated_fen)/?)))
                  FROM wan_trial WHERE provider_id=402
                """,Integer.class,WAN_BATCH_LIMIT,wan.maxTasks,wan.budgetFen,CostBudget.WAN_ESTIMATE_MICROS/10_000);
    }
}
