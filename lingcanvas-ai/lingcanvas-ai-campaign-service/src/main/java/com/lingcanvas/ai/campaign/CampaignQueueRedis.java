package com.lingcanvas.ai.campaign;

import io.micrometer.core.instrument.MeterRegistry;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.connection.ReturnType;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

@Component
class CampaignQueueRedis {
    enum Result { OK, CREATED, REPLAY, CONFLICT, ALREADY_HELD, ALREADY_PURCHASED, SOLD_OUT,
        BUSY, NOT_READY, NOT_OPEN, PRICE_CHANGED, CAPACITY, OPEN, PREPARING, PURCHASE_MISMATCH, OWNER_MISMATCH, INCOMPLETE_WRITE }

    record Hold(String purchase, String reservation) {}
    record Offer(String product, long version, long price, long credits, Instant start, Instant end, int total) {}

    private static final DefaultRedisScript<String> PREPARE = script("prepare");
    private static final DefaultRedisScript<String> ENABLE = script("enable");
    private static final DefaultRedisScript<String> USER = script("user");
    private static final DefaultRedisScript<String> RESERVE = script("reserve");
    private static final DefaultRedisScript<String> APPLY = script("result");
    private static final DefaultRedisScript<String> REBUILD = script("rebuild");
    @SuppressWarnings("rawtypes")
    private static final DefaultRedisScript<List> DUE = new DefaultRedisScript<>("""
            local time = redis.call('TIME')
            local now = time[1] * 1000 + math.floor(time[2] / 1000)
            return redis.call('ZRANGEBYSCORE',KEYS[1],'-inf',now,'LIMIT',0,16)
            """,List.class);

    private final StringRedisTemplate redis;
    private final MeterRegistry meters;
    private final String prefix;
    private final String rate;
    private final String burst;
    private final String maxHolds;
    private final AtomicLong maxHoldsObserved = new AtomicLong();
    private final AtomicLong maxRequestsObserved = new AtomicLong();
    private final AtomicLong maxUsersObserved = new AtomicLong();
    private final AtomicLong maxReleasedMappingsObserved = new AtomicLong();
    private final AtomicLong maxPendingObserved = new AtomicLong();
    private final AtomicLong footprintUpdatedEpochSeconds = new AtomicLong();

    CampaignQueueRedis(StringRedisTemplate redis, MeterRegistry meters, @Value("${AI_ENV:local}") String environment,
                       @Value("${AI_CAMPAIGN_RATE:50}") int rate, @Value("${AI_CAMPAIGN_BURST:100}") int burst,
                       @Value("${AI_CAMPAIGN_MAX_HOLDS:10000}") int maxHolds) {
        if (!environment.matches("[a-zA-Z0-9_-]{1,40}") || maxHolds < 1) {
            throw new IllegalArgumentException("Invalid Campaign Redis configuration");
        }
        this.redis = redis;
        this.meters = meters;
        this.prefix = "lc:"+environment+":flash:v1:";
        this.rate = Integer.toString(rate);
        this.burst = Integer.toString(burst);
        this.maxHolds = Integer.toString(maxHolds);
        meters.gauge("ai.campaign.redis.holds.max", maxHoldsObserved);
        meters.gauge("ai.campaign.redis.requests.max", maxRequestsObserved);
        meters.gauge("ai.campaign.redis.users.max", maxUsersObserved);
        meters.gauge("ai.campaign.redis.released.mappings.max", maxReleasedMappingsObserved);
        meters.gauge("ai.campaign.redis.pending.max", maxPendingObserved);
        meters.gauge("ai.campaign.redis.footprint.updated.epoch.seconds", footprintUpdatedEpochSeconds);
    }

    private static DefaultRedisScript<String> script(String name) {
        var script = new DefaultRedisScript<String>();
        script.setLocation(new ClassPathResource("campaign-queue-"+name+".lua"));
        script.setResultType(String.class);
        return script;
    }

    private String namespace(CampaignRuntime.Route route) { return prefix+"{"+route.campaign()+"}:"; }

    private List<String> keys(CampaignRuntime.Route route) {
        String namespace = namespace(route);
        String epoch = namespace+"e:"+route.epoch()+":";
        return List.of(namespace+"meta",epoch+"stock",epoch+"users",epoch+"requests",epoch+"holds",
                epoch+"pending",namespace+"gate",namespace+"publish-fence");
    }

    Result prepareDefault(CampaignRuntime.Route route,Offer offer) {
        return prepare(route,offer,"AUTO");
    }

    Result prepare(CampaignRuntime.Route route,Offer offer) {
        return prepare(route,offer,"MANUAL");
    }

    private Result prepare(CampaignRuntime.Route route,Offer offer,String source) {
        return run(PREPARE,keys(route),epoch(route),offer.product(),Long.toString(offer.version()),
                Long.toString(offer.price()),Long.toString(offer.credits()),Long.toString(offer.start().toEpochMilli()),
                Long.toString(offer.end().toEpochMilli()),Integer.toString(offer.total()),rate,burst,maxHolds,source);
    }

    Result enable(CampaignRuntime.Route route) { return run(ENABLE,keys(route),epoch(route)); }

    Result reserve(CampaignRuntime.Route route, PurchaseReplay.Key key, byte[] hash, Hold hold,
                   PurchaseController.Purchase quote) {
        var started = io.micrometer.core.instrument.Timer.start(meters);
        Result result = Result.NOT_READY;
        try {
            String user = Long.toString(key.user());
            String ns = namespace(route);
            result = run(USER,List.of(ns+"meta",ns+"urate:"+user),epoch(route));
            if (result == Result.OK) {
                result = run(RESERVE,keys(route),epoch(route),user,key.requestId(),HexFormat.of().formatHex(hash),
                        hold.purchase(),hold.reservation(),quote.packageId(),Long.toString(quote.packageVersion()),
                        Long.toString(quote.campaignPriceFen()),Integer.toString(route.divisor()));
            }
            return result;
        } finally {
            started.stop(meters.timer("ai.campaign.admission","mode","REDIS_MQ","outcome",result.name()));
        }
    }

    record Projection(long reservation,String target,Long purchase,Long user) {}
    record Fence(long campaign,long source,long version,long rebuild,long target,long deadline) {
        Fence withDeadline(long expires) { return new Fence(campaign,source,version,rebuild,target,expires); }
    }

    int maxHolds() { return Integer.parseInt(maxHolds); }

    Result rebuild(String operation,Fence fence,String... extra) {
        var arguments=new ArrayList<>(List.of(operation,Long.toString(fence.source()),Long.toString(fence.version()),
                Long.toString(fence.rebuild()),Long.toString(fence.target()),Long.toString(fence.deadline())));
        arguments.addAll(Arrays.asList(extra));
        var target=new CampaignRuntime.Route(fence.campaign(),CampaignRuntime.Mode.REDIS_MQ,fence.target(),"REBUILDING");
        return run(REBUILD,keys(target),arguments.toArray(String[]::new));
    }

    Result writeSnapshot(String operation,Fence fence,List<CampaignStockAudit.Hold> holds) {
        var arguments=new ArrayList<String>(holds.size()*6);
        for (var hold : holds) {
            arguments.addAll(List.of(Long.toString(hold.reservation()),Long.toString(hold.purchase()),
                    Long.toString(hold.user()),hold.request(),hold.hash(),hold.state()));
        }
        return rebuild(operation,fence,arguments.toArray(String[]::new));
    }

    Result publish(Fence fence,CampaignStockAudit.Snapshot stock) {
        var offer=stock.offer();
        return rebuild("publish",fence,Integer.toString(stock.available()),Integer.toString(stock.holds().size()),
                stock.ended() ? "ENDED" : "OPEN",offer.product(),Long.toString(offer.version()),
                Long.toString(offer.price()),Long.toString(offer.credits()),Long.toString(offer.start().toEpochMilli()),
                Long.toString(offer.end().toEpochMilli()),Integer.toString(offer.total()),rate,burst,maxHolds);
    }

    Result health(CampaignRuntime.Route route) {
        return rebuild("health",new Fence(route.campaign(),route.epoch(),0,0,route.epoch(),0));
    }

    Map<Long,Integer> available(List<CampaignRuntime.Route> routes) {
        if (routes.isEmpty()) return Map.of();
        byte[] script=REBUILD.getScriptAsString().getBytes(StandardCharsets.UTF_8);
        List<Object> stocks=redis.executePipelined((RedisCallback<Object>) connection -> {
            for (var route : routes) {
                var keys=keys(route);
                var arguments=new ArrayList<>(keys);
                arguments.addAll(List.of("stock",epoch(route),"0","0",epoch(route),"0"));
                byte[][] raw=arguments.stream().map(value -> value.getBytes(StandardCharsets.UTF_8)).toArray(byte[][]::new);
                connection.scriptingCommands().eval(script,ReturnType.VALUE,keys.size(),raw);
            }
            return null;
        });
        Map<Long,Integer> available=new LinkedHashMap<>();
        for (int i=0;i<routes.size();i++) {
            if (stocks.get(i) instanceof String stock && stock.matches("0|[1-9][0-9]{0,9}")) {
                available.put(routes.get(i).campaign(),Integer.valueOf(stock));
            }
        }
        return available;
    }

    record BatchApply(CampaignRuntime.Route route, Projection projection) {}

    List<Result> applyBatch(List<BatchApply> items) {
        if (items.isEmpty()) return List.of();
        if (items.size() == 1) {
            var single = items.get(0);
            return List.of(apply(single.route(), single.projection()));
        }
        byte[] script = APPLY.getScriptAsString().getBytes(StandardCharsets.UTF_8);
        List<Object> raw = redis.executePipelined((RedisCallback<Object>) connection -> {
            for (var item : items) {
                var k = keys(item.route());
                var arguments = new ArrayList<String>(k.size() + 5);
                arguments.addAll(k);
                arguments.add(epoch(item.route()));
                arguments.add(Long.toString(item.projection().reservation()));
                arguments.add(item.projection().target());
                arguments.add(item.projection().purchase() == null ? "" : item.projection().purchase().toString());
                arguments.add(item.projection().user() == null ? "" : item.projection().user().toString());
                byte[][] bytes = arguments.stream().map(v -> v.getBytes(StandardCharsets.UTF_8)).toArray(byte[][]::new);
                connection.scriptingCommands().eval(script, ReturnType.VALUE, k.size(), bytes);
            }
            return null;
        });
        var results = new ArrayList<Result>(items.size());
        for (int i = 0; i < items.size(); i++) {
            Object value = i < raw.size() ? raw.get(i) : null;
            if (value instanceof String s) {
                try {
                    results.add(Result.valueOf(s));
                } catch (IllegalArgumentException unknown) {
                    results.add(Result.NOT_READY);
                }
            } else {
                results.add(Result.NOT_READY);
            }
        }
        return results;
    }

    Result apply(CampaignRuntime.Route route,Projection projection) {
        return run(APPLY,keys(route),epoch(route),Long.toString(projection.reservation()),projection.target(),
                projection.purchase()==null ? "" : projection.purchase().toString(),
                projection.user()==null ? "" : projection.user().toString());
    }

    record Footprint(long users, long requests, long holds, long pending, long releasedMappings) {}

    Footprint sampleFootprint(CampaignRuntime.Route route) {
        return sampleFootprints(List.of(route)).get(0);
    }

    List<Footprint> sampleFootprints(List<CampaignRuntime.Route> routes) {
        if (routes == null || routes.isEmpty()) return List.of();
        List<Object> raw = redis.executePipelined((RedisCallback<Object>) connection -> {
            for (var route : routes) {
                var k = keys(route);
                connection.hashCommands().hLen(k.get(2).getBytes(StandardCharsets.UTF_8));
                connection.hashCommands().hLen(k.get(3).getBytes(StandardCharsets.UTF_8));
                connection.hashCommands().hLen(k.get(4).getBytes(StandardCharsets.UTF_8));
                connection.zSetCommands().zCard(k.get(5).getBytes(StandardCharsets.UTF_8));
            }
            return null;
        });
        int expected = routes.size() * 4;
        if (raw == null || raw.size() != expected) {
            throw new org.springframework.dao.DataRetrievalFailureException(
                    "Incomplete Redis footprint pipeline response: expected=" + expected
                            + " actual=" + (raw == null ? -1 : raw.size()));
        }
        var samples = new ArrayList<Footprint>(routes.size());
        for (int i = 0; i < routes.size(); i++) {
            int base = i * 4;
            long users = Math.max(0L, asCount(raw.get(base)) - 1L);
            long requests = Math.max(0L, asCount(raw.get(base + 1)) - 1L);
            long holds = Math.max(0L, asCount(raw.get(base + 2)) - 1L);
            long pending = Math.max(0L, asCount(raw.get(base + 3)) - 1L);
            long releasedMappings = Math.max(0L, requests - users);
            samples.add(new Footprint(users, requests, holds, pending, releasedMappings));
        }
        return samples;
    }

    private static long asCount(Object value) {
        if (value instanceof Number n) return n.longValue();
        throw new org.springframework.dao.DataRetrievalFailureException(
                "Unexpected Redis footprint pipeline value: " + (value == null ? "null" : value.getClass().getSimpleName()));
    }

    void recordFootprintSummary(List<Footprint> samples) {
        long maxH = 0L, maxR = 0L, maxU = 0L, maxRel = 0L, maxP = 0L;
        for (var s : samples) {
            if (s.holds() > maxH) maxH = s.holds();
            if (s.requests() > maxR) maxR = s.requests();
            if (s.users() > maxU) maxU = s.users();
            if (s.releasedMappings() > maxRel) maxRel = s.releasedMappings();
            if (s.pending() > maxP) maxP = s.pending();
        }
        maxHoldsObserved.set(maxH);
        maxRequestsObserved.set(maxR);
        maxUsersObserved.set(maxU);
        maxReleasedMappingsObserved.set(maxRel);
        maxPendingObserved.set(maxP);
        footprintUpdatedEpochSeconds.set(Instant.now().getEpochSecond());
    }

    void recordFootprintSampleOutcome(boolean ok) {
        meters.counter("ai.campaign.redis.footprint.sample", "outcome", ok ? "ok" : "error").increment();
    }

    List<String> due(CampaignRuntime.Route route) {
        List<?> rows = redis.execute(DUE,List.of(keys(route).get(5)));
        return rows == null ? List.of() : rows.stream().map(String.class::cast).toList();
    }

    private String epoch(CampaignRuntime.Route route) { return Long.toString(route.epoch()); }

    private Result run(DefaultRedisScript<String> script,List<String> keys,String... args) {
        String result = redis.execute(script,keys,(Object[]) args);
        if (result == null) return Result.NOT_READY;
        return Result.valueOf(result);
    }
}
