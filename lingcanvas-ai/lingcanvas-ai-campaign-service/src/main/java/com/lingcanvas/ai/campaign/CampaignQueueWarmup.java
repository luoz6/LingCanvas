package com.lingcanvas.ai.campaign;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import static com.lingcanvas.ai.campaign.CampaignRuntime.unavailable;
import static com.lingcanvas.ai.trade.Trade.id;
import static com.lingcanvas.ai.trade.Trade.newId;
import static org.springframework.http.HttpStatus.CONFLICT;
import static org.springframework.http.HttpStatus.FORBIDDEN;

@RestController
class CampaignQueueWarmup {
    private static final Logger LOG=LoggerFactory.getLogger(CampaignQueueWarmup.class);
    private long cursor;
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final CampaignDbBudget budget;
    private final CampaignRuntime runtime;
    private final CampaignQueue queue;
    private final CampaignQueueRedis redis;
    private final byte[] opsKey;

    CampaignQueueWarmup(JdbcTemplate db,TransactionTemplate tx,CampaignDbBudget budget,CampaignRuntime runtime,
                        CampaignQueue queue,CampaignQueueRedis redis,@Value("${AI_CAMPAIGN_QUEUE_TEST_KEY:}") String opsKey) {
        this.db = db;
        this.tx = tx;
        this.budget = budget;
        this.runtime = runtime;
        this.queue = queue;
        this.redis = redis;
        this.opsKey = opsKey.getBytes(StandardCharsets.UTF_8);
    }

    record Warmup(String campaignId,String epoch,String state) {}
    private record Preparation(CampaignRuntime.Route route,CampaignQueueRedis.Offer offer) {}

    @Scheduled(fixedDelayString="${ai.campaign.warmup.scan-ms:1000}",scheduler="campaignQueueScheduler")
    void warmDefaults() {
        var pending=budget.call(CampaignDbBudget.Work.QUEUE,() -> db.query("""
                SELECT r.campaign_id FROM campaign_runtime r JOIN campaign c USING(campaign_id)
                 WHERE r.mode='REDIS_MQ' AND r.state='PREPARING' AND r.lease_version=0
                   AND c.initial_mode='REDIS_MQ' AND c.status='ACTIVE' AND c.end_at>UTC_TIMESTAMP(3)
                   AND r.campaign_id>? ORDER BY r.campaign_id LIMIT 16
                """,(rs,i) -> rs.getLong(1),cursor));
        cursor=pending.size()==16 ? pending.get(pending.size()-1) : 0;
        for (long campaign : pending) {
            try {
                budget.call(CampaignDbBudget.Work.QUEUE,() -> tx.execute(status -> {
                    var route=runtime.tryLock(campaign);
                    if (route==null || route.mode()!=CampaignRuntime.Mode.REDIS_MQ
                            || !"PREPARING".equals(route.state()) || route.epoch()!=campaign) return null;
                    // Serialize initialization with opening. Never retry against a live epoch.
                    var offer=freshOffer(campaign,true);
                    if (redis.prepareDefault(route,offer)!=CampaignQueueRedis.Result.PREPARING
                            || redis.enable(route)!=CampaignQueueRedis.Result.OPEN) throw unavailable();
                    runtime.resetPressure(campaign,route.epoch());
                    CampaignReservations.requireOne(db.update("""
                            UPDATE campaign_runtime SET state='OPEN',lease_version=lease_version+1
                             WHERE campaign_id=? AND state='PREPARING' AND lease_version=0 AND epoch=?
                            """,campaign,route.epoch()));
                    runtime.invalidateAfterCommit(campaign);
                    return null;
                }));
            } catch (RuntimeException deferred) {
                LOG.warn("Default Redis warmup deferred campaign={} type={}",campaign,deferred.getClass().getSimpleName());
            }
        }
    }

    @PostMapping("/internal/campaign-queue/{campaignId}/prepare")
    Warmup initialize(@PathVariable("campaignId") String campaignId,
                      @RequestHeader(name="X-Campaign-Ops-Key",defaultValue="") String supplied) {
        if (!queue.testWarmupEnabled() || opsKey.length==0 || !MessageDigest.isEqual(opsKey,supplied.getBytes(StandardCharsets.UTF_8))) {
            throw new ResponseStatusException(FORBIDDEN,"CAMPAIGN_QUEUE_TEST_DISABLED");
        }
        long campaign = id(campaignId);
        var preparation = budget.call(CampaignDbBudget.Work.QUEUE,() -> tx.execute(status -> {
            var current = runtime.lock(campaign);
            if (current.mode()!=CampaignRuntime.Mode.MYSQL || !current.open() || current.epoch()!=0) throw notFresh();
            var offer = freshOffer(campaign,false);
            long epoch = id(newId());
            db.update("""
                    UPDATE campaign_runtime SET mode='REDIS_MQ',epoch=?,state='PREPARING',lease_version=lease_version+1
                     WHERE campaign_id=?
                    """,epoch,campaign);
            runtime.resetPressure(campaign,epoch);
            runtime.invalidateAfterCommit(campaign);
            return new Preparation(new CampaignRuntime.Route(campaign,CampaignRuntime.Mode.REDIS_MQ,epoch,"PREPARING"),offer);
        }));
        var route = preparation.route();
        try {
            if (redis.prepare(route,preparation.offer()) != CampaignQueueRedis.Result.PREPARING
                    || redis.enable(route) != CampaignQueueRedis.Result.OPEN) throw unavailable();
        } catch (DataAccessException failure) {
            throw new ResponseStatusException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,
                    "CAMPAIGN_ADMISSION_UNAVAILABLE",failure);
        }

        return budget.call(CampaignDbBudget.Work.QUEUE,() -> tx.execute(status -> {
            var current = runtime.lock(campaign);
            if (!current.matches(route) || !"PREPARING".equals(current.state())) throw unavailable();
            if (!preparation.offer().equals(freshOffer(campaign,false))) throw notFresh();
            db.update("UPDATE campaign_runtime SET state='OPEN',lease_version=lease_version+1 WHERE campaign_id=?",campaign);
            runtime.invalidateAfterCommit(campaign);
            return new Warmup(campaignId,Long.toString(route.epoch()),"OPEN");
        }));
    }

    private CampaignQueueRedis.Offer freshOffer(long campaign,boolean automatic) {
        return db.query("""
                SELECT c.package_id,p.version,c.price_fen,p.credits,c.start_at,c.end_at,c.total
                  FROM campaign c JOIN credit_package p ON p.package_id=c.package_id AND p.version=c.package_version
                 WHERE c.campaign_id=? AND c.status='ACTIVE' AND p.status='ACTIVE' AND c.available=c.total
                   AND c.end_at>UTC_TIMESTAMP(3) AND (IF(?,c.initial_mode='REDIS_MQ',c.start_at>UTC_TIMESTAMP(3)))
                   AND NOT EXISTS (SELECT 1 FROM campaign_reservation WHERE campaign_id=c.campaign_id)
                   AND NOT EXISTS (SELECT 1 FROM campaign_user_quota WHERE campaign_id=c.campaign_id)
                   AND NOT EXISTS (SELECT 1 FROM campaign_intent WHERE campaign_id=c.campaign_id)
                 FOR SHARE
                """,(r,i) -> new CampaignQueueRedis.Offer(r.getString(1),r.getLong(2),r.getLong(3),r.getLong(4),
                r.getObject(5,LocalDateTime.class).toInstant(ZoneOffset.UTC),
                r.getObject(6,LocalDateTime.class).toInstant(ZoneOffset.UTC),r.getInt(7)),campaign,automatic)
                .stream().findFirst().orElseThrow(CampaignQueueWarmup::notFresh);
    }

    private static ResponseStatusException notFresh() {
        return new ResponseStatusException(CONFLICT,"CAMPAIGN_NOT_FRESH");
    }
}
