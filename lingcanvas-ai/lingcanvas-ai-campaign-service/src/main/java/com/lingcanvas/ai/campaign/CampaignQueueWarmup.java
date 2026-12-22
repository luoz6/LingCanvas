package com.lingcanvas.ai.campaign;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import org.springframework.beans.factory.annotation.Value;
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

    @PostMapping("/internal/campaign-queue/{campaignId}/prepare")
    Warmup initialize(@PathVariable("campaignId") String campaignId,
                      @RequestHeader(name="X-Campaign-Ops-Key",defaultValue="") String supplied) {
        if (!queue.enabled() || opsKey.length==0 || !MessageDigest.isEqual(opsKey,supplied.getBytes(StandardCharsets.UTF_8))) {
            throw new ResponseStatusException(FORBIDDEN,"CAMPAIGN_QUEUE_TEST_DISABLED");
        }
        long campaign = id(campaignId);
        var preparation = budget.call(CampaignDbBudget.Work.QUEUE,() -> tx.execute(status -> {
            var current = runtime.lock(campaign);
            if (current.mode()!=CampaignRuntime.Mode.MYSQL || !current.open() || current.epoch()!=0) throw notFresh();
            var offer = freshOffer(campaign);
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
            if (!preparation.offer().equals(freshOffer(campaign))) throw notFresh();
            db.update("UPDATE campaign_runtime SET state='OPEN',lease_version=lease_version+1 WHERE campaign_id=?",campaign);
            runtime.invalidateAfterCommit(campaign);
            return new Warmup(campaignId,Long.toString(route.epoch()),"OPEN");
        }));
    }

    private CampaignQueueRedis.Offer freshOffer(long campaign) {
        return db.query("""
                SELECT c.package_id,p.version,c.price_fen,p.credits,c.start_at,c.end_at,c.total
                  FROM campaign c JOIN credit_package p ON p.package_id=c.package_id AND p.version=c.package_version
                 WHERE c.campaign_id=? AND c.status='ACTIVE' AND p.status='ACTIVE' AND c.available=c.total
                   AND c.start_at>UTC_TIMESTAMP(3)
                   AND NOT EXISTS (SELECT 1 FROM campaign_reservation WHERE campaign_id=c.campaign_id)
                   AND NOT EXISTS (SELECT 1 FROM campaign_user_quota WHERE campaign_id=c.campaign_id)
                   AND NOT EXISTS (SELECT 1 FROM campaign_intent WHERE campaign_id=c.campaign_id)
                """,(r,i) -> new CampaignQueueRedis.Offer(r.getString(1),r.getLong(2),r.getLong(3),r.getLong(4),
                r.getObject(5,LocalDateTime.class).toInstant(ZoneOffset.UTC),
                r.getObject(6,LocalDateTime.class).toInstant(ZoneOffset.UTC),r.getInt(7)),campaign)
                .stream().findFirst().orElseThrow(CampaignQueueWarmup::notFresh);
    }

    private static ResponseStatusException notFresh() {
        return new ResponseStatusException(CONFLICT,"CAMPAIGN_NOT_FRESH");
    }
}
