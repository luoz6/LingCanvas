package com.lingcanvas.ai.creation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.lingcanvas.ai.creation.api.ApiException;
import com.lingcanvas.ai.creation.ops.OpsRoles;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import static com.lingcanvas.ai.creation.ops.OpsRoles.Role.OPERATOR;
import static org.springframework.http.HttpStatus.*;

@Service
class OpsChannels {
    // Batch totals contain up to six images and are represented as safe integers in the Web client.
    static final long MAX_COST_CREDITS=1_501_199_875_790_165L;
    record Channel(String providerId,String name,String status,long version,int physicalSlots,int hardLimit,int currentLimit,
                   long occupied,long isolated,boolean adapterAvailable,boolean adaptive,String breaker,Instant cooldownUntil,
                   Long remainingBudgetMicros,Instant lastSampleAt,Instant breakerOpenUntil) {}
    record Price(String modelId,String name,long version,long costCredits) {}
    record Listing(List<Channel> items,List<Price> models,boolean writesEnabled) {}
    record ChannelInput(Long version, @JsonDeserialize(using=CreationTaskController.StrictText.class) String reason,
                        JsonNode enabled, Integer hardLimit) {}
    record PriceInput(Long version, @JsonDeserialize(using=CreationTaskController.StrictText.class) String reason, Long costCredits) {}
    private record ChannelRequest(long id,long version,String reason,boolean enabled,int hardLimit) {}
    private record PriceRequest(long id,long version,String reason,long costCredits) {}
    private record ChannelConfig(String status,long version,int hardLimit) {
        Map<String,?> audit() { return Map.of("status",status,"version",version,"hardLimit",hardLimit); }
    }

    private final JdbcTemplate db;
    private final OpsWrites writes;
    private final OpsRoles roles;
    private final WanConcurrency window;
    private final WanClient wan;
    private final CostBudget budget;
    private final ProviderRouting routing;

    OpsChannels(JdbcTemplate db,OpsWrites writes,OpsRoles roles,WanConcurrency window,WanClient wan,CostBudget budget) {
        this(db,writes,roles,window,wan,budget,null);
    }

    @Autowired
    OpsChannels(JdbcTemplate db,OpsWrites writes,OpsRoles roles,WanConcurrency window,WanClient wan,CostBudget budget,
                ProviderRouting routing) {
        this.db=db;
        this.writes=writes;
        this.roles=roles;
        this.window=window;
        this.wan=wan;
        this.budget=budget;
        this.routing=routing;
    }

    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ,timeout=5)
    public Listing list() {
        long remaining=budget.remainingWanMicros();
        List<Channel> channels=db.query("""
                SELECT p.provider_id,p.name,p.status,p.ops_version,p.concurrency_limit,w.current_limit,w.cooldown_until,
                       h.breaker_state,h.open_until,
                       (SELECT COUNT(*) FROM provider_slot WHERE provider_id=p.provider_id) physical,
                       (SELECT COUNT(*) FROM provider_slot WHERE provider_id=p.provider_id AND slot_no BETWEEN 1 AND p.concurrency_limit) usable,
                       (SELECT COUNT(*) FROM provider_slot WHERE provider_id=p.provider_id AND status='OCCUPIED') occupied,
                       (SELECT COUNT(*) FROM provider_slot WHERE provider_id=p.provider_id AND status='ISOLATED') isolated,
                       (SELECT MAX(updated_at) FROM task_attempt WHERE provider_id=p.provider_id
                         AND status IN ('SUCCEEDED','FAILED','CANCELLED')) last_sample
                  FROM ai_provider p LEFT JOIN wan_concurrency w ON w.provider_id=p.provider_id
                  LEFT JOIN provider_runtime h ON h.provider_id=p.provider_id
                 WHERE p.provider_id=402 OR FIND_IN_SET(p.provider_id,?)>0 ORDER BY p.provider_id
                """,(r,n) -> {
            boolean remote=r.getLong("provider_id")==402;
            boolean adapter=!remote || wan.user>0;
            boolean adaptive=remote && window.adaptive();
            int availableSlots=r.getInt("usable");
            Integer learned=r.getObject("current_limit",Integer.class);
            String status=r.getString("status");
            int current="ACTIVE".equals(status) && adapter ? availableSlots : 0;
            if (adaptive && learned!=null) current=Math.min(current,learned);
            return new Channel(r.getString("provider_id"),r.getString("name"),status,r.getLong("ops_version"),
                    r.getInt("physical"),r.getInt("concurrency_limit"),current,r.getLong("occupied"),r.getLong("isolated"),
                    adapter,adaptive,r.getString("breaker_state"),adaptive ? instant(r.getObject("cooldown_until",LocalDateTime.class)) : null,
                    remote ? remaining : null,instant(r.getObject("last_sample",LocalDateTime.class)),
                    instant(r.getObject("open_until",LocalDateTime.class)));
        },routing==null ? "401" : routing.configuredDemoProviders());
        List<Price> prices=db.query("""
                SELECT m.model_id,m.name,m.current_pricing_version,p.cost_credits
                  FROM ai_model m JOIN ai_model_pricing p
                    ON p.model_id=m.model_id AND p.pricing_version=m.current_pricing_version
                 WHERE m.status='ACTIVE' ORDER BY m.model_id
                """,OpsChannels::price);
        return new Listing(channels,prices,writes.enabled());
    }

    OpsWrites.Result configure(long actor,long provider,String key,ChannelInput input) {
        roles.require(actor,OPERATOR);
        String reason=OpsWrites.requireReason(key,input.version(),input.reason());
        if (input.enabled()==null || !input.enabled().isBoolean() || input.hardLimit()==null || input.hardLimit()<1) {
            throw new ApiException(BAD_REQUEST,"INVALID_CHANNEL_LIMIT","请输入有效的开关和并发上限。",null);
        }
        var request=new ChannelRequest(provider,input.version(),reason,input.enabled().booleanValue(),input.hardLimit());
        return writes.execute(actor,OPERATOR,"CHANNEL_UPDATE",key,reason,request,() -> configure(request));
    }

    OpsWrites.Result price(long actor,long model,String key,PriceInput input) {
        roles.require(actor,OPERATOR);
        String reason=OpsWrites.requireReason(key,input.version(),input.reason());
        if (input.costCredits()==null || input.costCredits()<1 || input.costCredits()>MAX_COST_CREDITS) {
            throw new ApiException(BAD_REQUEST,"INVALID_MODEL_PRICE","点数超出允许范围。",null);
        }
        var request=new PriceRequest(model,input.version(),reason,input.costCredits());
        return writes.execute(actor,OPERATOR,"MODEL_PRICE",key,reason,request,() -> price(request));
    }

    private OpsWrites.Change configure(ChannelRequest input) {
        var current=db.query("""
                SELECT status,ops_version,concurrency_limit FROM ai_provider
                 WHERE provider_id=? AND (provider_id=402 OR FIND_IN_SET(provider_id,?)>0) FOR UPDATE
                """,(r,n) -> new ChannelConfig(r.getString(1),r.getLong(2),r.getInt(3)),input.id(),
                routing==null ? "401" : routing.configuredDemoProviders()).stream().findFirst()
                .orElseThrow(() -> new ApiException(NOT_FOUND,"CHANNEL_NOT_FOUND","未找到该渠道。",null));
        requireVersion(input.version(),current.version());
        int slots=db.queryForObject("SELECT COUNT(*) FROM provider_slot WHERE provider_id=?",Integer.class,input.id());
        if (input.hardLimit()>slots) {
            throw new ApiException(BAD_REQUEST,"INVALID_CHANNEL_LIMIT","并发上限不得超过配置的物理槽位数。",Map.of("physicalSlots",slots));
        }
        var next=new ChannelConfig(input.enabled() ? "ACTIVE" : "PAUSED",current.version()+1,input.hardLimit());
        TaskQueue.requireOne(db.update("""
                UPDATE ai_provider SET status=?,concurrency_limit=?,ops_version=? WHERE provider_id=? AND ops_version=?
                """,next.status(),next.hardLimit(),next.version(),input.id(),current.version()));
        return new OpsWrites.Change("CHANNEL_UPDATE","PROVIDER:"+input.id(),current.audit(),next.audit(),
                new OpsWrites.Result(next.status(),next.version()));
    }

    private OpsWrites.Change price(PriceRequest input) {
        // Admission holds a shared lock on this model until the quoted task and freeze commit.
        var current=db.query("""
                SELECT m.model_id,m.name,m.current_pricing_version,p.cost_credits
                  FROM ai_model m JOIN ai_model_pricing p ON p.model_id=m.model_id AND p.pricing_version=m.current_pricing_version
                 WHERE m.model_id=? AND m.status='ACTIVE' FOR UPDATE OF m
                """,OpsChannels::price,input.id()).stream().findFirst()
                .orElseThrow(() -> new ApiException(NOT_FOUND,"MODEL_UNAVAILABLE","该模型当前不可用。",null));
        requireVersion(input.version(),current.version());
        long next=Math.addExact(current.version(),1);
        TaskQueue.requireOne(db.update("""
                INSERT INTO ai_model_pricing(model_id,pricing_version,cost_credits,effective_at)
                VALUES (?,?,?,UTC_TIMESTAMP(3))
                """,input.id(),next,input.costCredits()));
        TaskQueue.requireOne(db.update("""
                UPDATE ai_model SET current_pricing_version=? WHERE model_id=? AND current_pricing_version=?
                """,next,input.id(),current.version()));
        return new OpsWrites.Change("MODEL_PRICE","MODEL:"+input.id(),
                Map.of("version",current.version(),"costCredits",current.costCredits()),
                Map.of("version",next,"costCredits",input.costCredits()),new OpsWrites.Result("ACTIVE",next));
    }

    private static Price price(java.sql.ResultSet row,int n) throws java.sql.SQLException {
        return new Price(row.getString(1),row.getString(2),row.getLong(3),row.getLong(4));
    }

    private static void requireVersion(long expected,long current) {
        if (expected!=current) throw new ApiException(CONFLICT,"VERSION_CONFLICT","配置已更新，请重新读取并确认。",null);
    }

    private static Instant instant(LocalDateTime value) {
        return value==null ? null : value.toInstant(ZoneOffset.UTC);
    }
}
