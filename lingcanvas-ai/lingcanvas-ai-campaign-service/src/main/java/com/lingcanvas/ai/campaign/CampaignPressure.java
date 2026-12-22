package com.lingcanvas.ai.campaign;

import io.micrometer.core.instrument.MeterRegistry;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import static com.lingcanvas.ai.campaign.CampaignDbBudget.Work.PRESSURE;
import static org.springframework.http.HttpStatus.TOO_MANY_REQUESTS;

@Component
class CampaignPressure {
    private static final Logger LOG=LoggerFactory.getLogger(CampaignPressure.class);
    static final int WINDOW_SECONDS=10;
    static final int STALE_SECONDS=40;
    private static final int PAGE=64;
    private static final int MAX_PAGES=16;

    record Level(int divisor,int healthyWindows) {}
    private record Sample(long campaign,long epoch,int divisor,int healthy,int queueAge,int orderAge,LocalDateTime sampled) {}

    private final JdbcTemplate db;
    private final CampaignDbBudget budget;
    private final MeterRegistry meters;
    private final int maximumQueued;
    private final AtomicLong oldestSample=new AtomicLong();
    private final AtomicLong staleActivities=new AtomicLong();

    static final class QueueCountMismatch extends IllegalStateException {
        QueueCountMismatch() { super("Campaign admission counter is missing or empty"); }
    }

    CampaignPressure(JdbcTemplate db,CampaignDbBudget budget,MeterRegistry meters,
                     @Value("${ai.campaign.admission.max-queued:256}") int maximumQueued) {
        if (maximumQueued<1 || maximumQueued>10000) throw new IllegalArgumentException("Invalid Campaign queue limit");
        this.db=db;
        this.budget=budget;
        this.meters=meters;
        this.maximumQueued=maximumQueued;
        meters.gauge("ai.campaign.admission.sample.oldest.seconds",oldestSample);
        meters.gauge("ai.campaign.admission.sample.stale",staleActivities);
    }

    int maximumQueued() { return maximumQueued; }

    void reset(long campaign,long epoch) {
        db.update("""
                INSERT INTO campaign_admission_control(campaign_id,epoch) VALUES (?,?) AS next_epoch
                ON DUPLICATE KEY UPDATE epoch=next_epoch.epoch,queued=0,divisor=1,healthy_windows=0,sampled_at=UTC_TIMESTAMP(3)
                """,campaign,epoch);
    }

    void reserve(long campaign,long epoch) {
        int changed=db.update("""
                UPDATE campaign_admission_control SET queued=queued+1
                 WHERE campaign_id=? AND epoch=? AND queued<? AND divisor>0
                   AND sampled_at>TIMESTAMPADD(SECOND,-?,UTC_TIMESTAMP(3))
                """,campaign,epoch,maximumQueued,STALE_SECONDS);
        if (changed==1) return;
        var available=db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM campaign_admission_control WHERE campaign_id=? AND epoch=? AND divisor>0
                  AND sampled_at>TIMESTAMPADD(SECOND,-?,UTC_TIMESTAMP(3)))
                """,Boolean.class,campaign,epoch,STALE_SECONDS);
        if (Boolean.TRUE.equals(available)) throw new ResponseStatusException(TOO_MANY_REQUESTS,"CAMPAIGN_BUSY");
        throw CampaignRuntime.unavailable();
    }

    void release(long campaign,long epoch) {
        if (db.update("""
                UPDATE campaign_admission_control SET queued=queued-1 WHERE campaign_id=? AND epoch=? AND queued>0
                """,campaign,epoch)!=1) throw new QueueCountMismatch();
    }

    // The caller locks the current runtime row exclusively before inspecting or changing the counter.
    boolean reconcileCount(long campaign,long epoch,String operator,String reason) {
        record Count(Long epoch,Integer queued,int actual) {}
        var count=db.queryForObject("""
                SELECT a.epoch,a.queued,(SELECT COUNT(*) FROM campaign_intent i
                    WHERE i.campaign_id=c.campaign_id AND i.epoch=c.epoch AND i.state='QUEUED')
                  FROM campaign_runtime c LEFT JOIN campaign_admission_control a USING(campaign_id)
                 WHERE c.campaign_id=? AND c.epoch=?
                """,(r,i) -> new Count(r.getObject(1,Long.class),r.getObject(2,Integer.class),r.getInt(3)),campaign,epoch);
        if (count.epoch()!=null && count.epoch()==epoch && count.queued()==count.actual()) return false;
        if (count.epoch()==null || count.epoch()!=epoch) reset(campaign,epoch);
        CampaignReservations.requireOne(db.update("""
                UPDATE campaign_admission_control SET queued=? WHERE campaign_id=? AND epoch=?
                """,count.actual(),campaign,epoch));
        db.update("""
                INSERT INTO campaign_queue_count_audit(campaign_id,epoch,previous_epoch,previous_count,actual_count,operator_name,reason)
                VALUES (?,?,?,?,?,?,?)
                """,campaign,epoch,count.epoch(),count.queued(),count.actual(),operator,reason);
        return true;
    }

    @Scheduled(fixedDelayString="${ai.campaign.admission.scan-ms:10000}",scheduler="campaignAdmissionScheduler")
    void scan() {
        try {
            for (int page=0;page<MAX_PAGES;page++) {
                var samples=budget.runWithPermit(PRESSURE,() -> db.query("""
                    WITH due AS (
                        SELECT a.campaign_id,a.epoch,a.divisor,a.healthy_windows,a.sampled_at
                          FROM campaign_admission_control a JOIN campaign_runtime c USING(campaign_id,epoch)
                          JOIN campaign s USING(campaign_id)
                         WHERE c.mode='REDIS_MQ' AND c.state='OPEN' AND s.status='ACTIVE' AND s.end_at>UTC_TIMESTAMP(3)
                           AND a.sampled_at<=TIMESTAMPADD(SECOND,-?,UTC_TIMESTAMP(3))
                         ORDER BY a.sampled_at,a.campaign_id LIMIT ?
                    )
                    SELECT a.campaign_id,a.epoch,a.divisor,a.healthy_windows,a.sampled_at,
                           COALESCE((SELECT TIMESTAMPDIFF(SECOND,MIN(i.accepted_at),UTC_TIMESTAMP(3)) FROM campaign_intent i
                                WHERE i.campaign_id=a.campaign_id AND i.epoch=a.epoch AND i.state='QUEUED'),0),
                           COALESCE((SELECT MAX(GREATEST(
                               IF(r.order_missing OR r.created_at<=TIMESTAMPADD(SECOND,-30,UTC_TIMESTAMP(3)),
                                   TIMESTAMPDIFF(SECOND,r.created_at,UTC_TIMESTAMP(3)),0),
                               IF(e.state IN ('PENDING','SENDING','FAILED'),TIMESTAMPDIFF(SECOND,e.created_at,UTC_TIMESTAMP(3)),0)))
                             FROM campaign_reservation r LEFT JOIN outbox_event e
                               ON e.topic='ai-order-create' AND e.biz_id=CAST(r.purchase_no AS CHAR)
                            WHERE r.campaign_id=a.campaign_id AND r.status='RESERVED' AND r.order_no IS NULL),0)
                      FROM due a ORDER BY a.sampled_at,a.campaign_id
                    """,(r,i) -> new Sample(r.getLong(1),r.getLong(2),r.getInt(3),r.getInt(4),r.getInt(6),r.getInt(7),
                    r.getObject(5,LocalDateTime.class)),WINDOW_SECONDS,PAGE));
                if (samples.isEmpty()) break;
                var changes=new ArrayList<Object[]>(samples.size());
                for (var sample : samples) {
                    var next=nextLevel(sample.divisor(),sample.healthy(),sample.queueAge(),sample.orderAge());
                    changes.add(new Object[]{next.divisor(),next.healthyWindows(),sample.campaign(),sample.epoch(),sample.sampled()});
                }
                int[] updated=budget.runWithPermit(PRESSURE,() -> db.batchUpdate("""
                        UPDATE campaign_admission_control SET divisor=?,healthy_windows=?,sampled_at=UTC_TIMESTAMP(3)
                         WHERE campaign_id=? AND epoch=? AND sampled_at=?
                        """,changes));
                for (int i=0;i<updated.length;i++) {
                    var sample=samples.get(i);
                    int divisor=(int) changes.get(i)[0];
                    if (updated[i]==1 && divisor!=sample.divisor()) {
                        LOG.info("Campaign admission changed campaign={} previousDivisor={} divisor={} queueAge={} orderAge={}",
                                sample.campaign(),sample.divisor(),divisor,sample.queueAge(),sample.orderAge());
                        meters.counter("ai.campaign.admission.pressure","level",Integer.toString(divisor)).increment();
                    }
                }
                if (samples.size()<PAGE) break;
            }
            budget.runWithPermit(PRESSURE,() -> db.query("""
                    SELECT COALESCE(TIMESTAMPDIFF(SECOND,MIN(a.sampled_at),UTC_TIMESTAMP(3)),0),
                           COUNT(CASE WHEN a.sampled_at IS NULL OR a.sampled_at<=TIMESTAMPADD(SECOND,-?,UTC_TIMESTAMP(3)) THEN 1 END)
                      FROM campaign_runtime c JOIN campaign s USING(campaign_id)
                      LEFT JOIN campaign_admission_control a USING(campaign_id,epoch)
                     WHERE c.mode='REDIS_MQ' AND c.state='OPEN' AND s.status='ACTIVE' AND s.end_at>UTC_TIMESTAMP(3)
                    """,rs -> {
                if (rs.next()) {
                    oldestSample.set(Math.max(0,rs.getLong(1)));
                    staleActivities.set(rs.getLong(2));
                }
                return null;
            },STALE_SECONDS));
        } catch (RejectedExecutionException | DataAccessException unavailable) {
            LOG.warn("Campaign admission sampling deferred type={}",unavailable.getClass().getSimpleName());
        }
    }

    static Level nextLevel(int divisor,int healthy,int queueAge,int orderAge) {
        if (queueAge>=15 || orderAge>=30) return new Level(0,0);
        if (queueAge>=5) return new Level(divisor==1 ? 2 : divisor,0);
        if (queueAge>=2 || orderAge>=5 || divisor==1) return new Level(divisor,0);
        if (healthy<2) return new Level(divisor,healthy+1);
        return new Level(divisor==0 ? 4 : divisor/2,0);
    }
}
