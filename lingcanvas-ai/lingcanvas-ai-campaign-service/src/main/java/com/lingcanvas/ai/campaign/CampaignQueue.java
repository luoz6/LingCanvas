package com.lingcanvas.ai.campaign;

import java.time.LocalDateTime;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import static com.lingcanvas.ai.campaign.CampaignRuntime.unavailable;
import static com.lingcanvas.ai.trade.Trade.id;
import static com.lingcanvas.ai.trade.Trade.newId;
import static org.springframework.http.HttpStatus.*;

@Component
class CampaignQueue {
    private static final Logger LOG = LoggerFactory.getLogger(CampaignQueue.class);
    private final JdbcTemplate db;
    private final CampaignQueueRedis redis;
    private final CampaignQueueTasks tasks;
    private final boolean enabled;

    CampaignQueue(JdbcTemplate db,CampaignQueueRedis redis,CampaignQueueTasks tasks,
                  @Value("${AI_ENV:local}") String environment,
                  @Value("${AI_CAMPAIGN_QUEUE_TEST_ENABLED:false}") boolean enabled) {
        this.db = db;
        this.redis = redis;
        this.tasks = tasks;
        this.enabled = enabled && "local".equals(environment);
    }

    boolean testWarmupEnabled() { return enabled; }

    static ResponseStatusException unknown() {
        return new ResponseStatusException(SERVICE_UNAVAILABLE,"PURCHASE_RESULT_UNKNOWN");
    }

    record Admission(CampaignQueueRedis.Hold hold, boolean replay, boolean conflict) {
        Admission(CampaignQueueRedis.Hold hold, boolean replay) {
            this(hold, replay, false);
        }
    }

    Admission admit(CampaignRuntime.Route route,PurchaseReplay.Key key,byte[] hash,PurchaseController.Purchase quote) {
        if (!route.open()) throw unavailable();
        var hold = new CampaignQueueRedis.Hold(newId(),newId());
        CampaignQueueRedis.Result result;
        try {
            result = redis.reserve(route,key,hash,hold,quote);
        } catch (DataAccessException failure) {
            pause(route,failure.getClass().getSimpleName());
            throw unknown();
        }
        return switch (result) {
            case CREATED -> new Admission(hold,false,false);
            case REPLAY -> new Admission(null,true,false);
            case CONFLICT -> new Admission(null,true,true);
            case ALREADY_HELD -> throw new ResponseStatusException(CONFLICT,"ALREADY_RESERVED");
            case ALREADY_PURCHASED -> throw new ResponseStatusException(CONFLICT,"ALREADY_PURCHASED");
            case SOLD_OUT -> throw new ResponseStatusException(CONFLICT,"CAMPAIGN_SOLD_OUT");
            case NOT_OPEN -> throw new ResponseStatusException(CONFLICT,"CAMPAIGN_NOT_OPEN");
            case PRICE_CHANGED -> throw new ResponseStatusException(CONFLICT,"PRICE_CHANGED");
            case BUSY -> throw new ResponseStatusException(TOO_MANY_REQUESTS,"CAMPAIGN_BUSY");
            default -> {
                pause(route,result.name());
                throw unavailable();
            }
        };
    }

    void guard(CampaignRuntime.Route route,CampaignQueueRedis.Hold hold) {
        db.update("""
                INSERT INTO campaign_hold_guard(reservation_id,campaign_id,epoch,decision) VALUES (?,?,?,'COMMITTED')
                """,id(hold.reservation()),route.campaign(),route.epoch());
    }

    void enqueue(CampaignRuntime.Route route,CampaignQueueRedis.Hold hold,long user,LocalDateTime now) {
        db.update("""
                INSERT INTO campaign_intent(reservation_id,purchase_no,campaign_id,user_id,epoch,state,
                                            accepted_at,confirm_by,create_by,next_check_at,queue_bucket)
                VALUES (?,?,?,?,?,'QUEUED',?,?,?,?,?)
                """,id(hold.reservation()),id(hold.purchase()),route.campaign(),user,route.epoch(),now,
                now.plusSeconds(30),now.plusSeconds(120),now.plusSeconds(5),
                route.buckets()==1 ? null : Math.floorMod(id(hold.reservation()),route.buckets()));
    }

    void reclaim(CampaignRuntime.Route route,CampaignQueueRedis.Hold hold) {
        try {
            tasks.recover(route,id(hold.reservation()));
        } catch (RuntimeException failure) {
            LOG.warn("Campaign quick reclaim deferred campaign={} reservation={} type={}",route.campaign(),
                    hold.reservation(),failure.getClass().getSimpleName());
        }
    }

    private void pause(CampaignRuntime.Route route,String reason) {
        LOG.warn("Campaign Redis admission stopped campaign={} epoch={} reason={}",route.campaign(),route.epoch(),reason);
        try {
            tasks.pause(route);
        } catch (RuntimeException failure) {
            LOG.error("Could not persist Campaign pause campaign={} epoch={}",route.campaign(),route.epoch(),failure);
        }
    }
}
