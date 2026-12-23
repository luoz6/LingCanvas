package com.lingcanvas.ai.campaign;

import io.micrometer.core.instrument.MeterRegistry;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;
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
    private final int buckets;
    private final TransactionTemplate tx;
    private final AtomicLong oldestSample=new AtomicLong();
    private final AtomicLong staleActivities=new AtomicLong();

    static final class QueueCountMismatch extends IllegalStateException {
        QueueCountMismatch() { super("Campaign admission counter is missing or empty"); }
    }

    @Autowired
    CampaignPressure(JdbcTemplate db,CampaignDbBudget budget,MeterRegistry meters,TransactionTemplate tx,
                     @Value("${ai.campaign.admission.max-queued:256}") int maximumQueued,
                     @Value("${ai.campaign.admission.buckets:16}") int buckets) {
        if (buckets<1 || buckets>32) throw new IllegalArgumentException("Invalid Campaign queue bucket count");
        this.buckets=Math.min(buckets,maximumQueued);
        if (maximumQueued<1 || maximumQueued>10000) throw new IllegalArgumentException("Invalid Campaign queue limit");
        this.db=db;
        this.tx=tx;
        this.budget=budget;
        this.meters=meters;
        this.maximumQueued=maximumQueued;
        meters.gauge("ai.campaign.admission.sample.oldest.seconds",oldestSample);
        meters.gauge("ai.campaign.admission.sample.stale",staleActivities);
    }

    int maximumQueued() { return maximumQueued; }

    void reset(long campaign,long epoch) {
        db.update("""
                INSERT INTO campaign_admission_control(campaign_id,epoch,bucket_count) VALUES (?,?,?) AS next_epoch
                ON DUPLICATE KEY UPDATE epoch=next_epoch.epoch,bucket_count=next_epoch.bucket_count,
                    queued=0,divisor=1,healthy_windows=0,sampled_at=UTC_TIMESTAMP(3)
                """,campaign,epoch,buckets);
        db.update("DELETE FROM campaign_queue_bucket WHERE campaign_id=?",campaign);
        if (buckets>1) {
            var rows=new ArrayList<Object[]>();
            for (int i=0;i<buckets;i++) rows.add(new Object[]{campaign,epoch,i});
            db.batchUpdate("INSERT INTO campaign_queue_bucket(campaign_id,epoch,bucket_no) VALUES (?,?,?)",rows);
        }
    }

    // The runtime share lock pins the epoch and its layout throughout T1.
    void reserve(long campaign,long epoch,int count,long reservation) {
        if (count==1) {
            reserve(campaign,epoch);
            return;
        }
        int base=maximumQueued/count, extra=maximumQueued%count;
        int preferred=Math.floorMod(reservation,count);
        if (db.update("""
                UPDATE campaign_queue_bucket SET queued=queued+1
                 WHERE campaign_id=? AND epoch=? AND bucket_no=? AND queued<?
                   AND EXISTS(SELECT 1 FROM campaign_admission_control a WHERE a.campaign_id=? AND a.epoch=?
                       AND a.bucket_count=? AND a.divisor>0 AND a.sampled_at>TIMESTAMPADD(SECOND,-?,UTC_TIMESTAMP(3)))
                """,campaign,epoch,preferred,base+(preferred<extra ? 1 : 0),campaign,epoch,count,STALE_SECONDS)==1) return;
        if (db.query("""
                SELECT campaign_id FROM campaign_admission_control WHERE campaign_id=? AND epoch=? AND bucket_count=?
                   AND divisor>0 AND sampled_at>TIMESTAMPADD(SECOND,-?,UTC_TIMESTAMP(3)) FOR SHARE
                """,(r,i) -> r.getLong(1),campaign,epoch,count,STALE_SECONDS).isEmpty()) throw CampaignRuntime.unavailable();
        // A hot/full bucket must not strand capacity in other buckets. Never wait in reverse lock order.
        int selected=db.query("""
                SELECT bucket_no FROM campaign_queue_bucket WHERE campaign_id=? AND epoch=? AND bucket_no<?
                  AND queued < ? + (bucket_no < ?) ORDER BY bucket_no LIMIT 1 FOR UPDATE SKIP LOCKED
                """,(r,i) -> r.getInt(1),campaign,epoch,count,base,extra).stream().findFirst()
                .orElseThrow(() -> new ResponseStatusException(TOO_MANY_REQUESTS,"CAMPAIGN_BUSY"));
        CampaignReservations.requireOne(db.update("""
                UPDATE campaign_queue_bucket SET queued=queued+1 WHERE campaign_id=? AND epoch=? AND bucket_no=?
                """,campaign,epoch,selected));
        CampaignReservations.requireOne(db.update("""
                UPDATE campaign_intent SET queue_bucket=? WHERE reservation_id=? AND campaign_id=? AND epoch=? AND state='QUEUED'
                """,selected,reservation,campaign,epoch));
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

    void release(long campaign,long epoch,Integer bucket) {
        if (bucket==null) release(campaign,epoch);
        else if (db.update("""
                UPDATE campaign_queue_bucket SET queued=queued-1
                 WHERE campaign_id=? AND epoch=? AND bucket_no=? AND queued>0
                """,campaign,epoch,bucket)!=1) throw new QueueCountMismatch();
    }

    void release(long campaign,long epoch) {
        if (db.update("""
                UPDATE campaign_admission_control SET queued=queued-1 WHERE campaign_id=? AND epoch=? AND queued>0
                """,campaign,epoch)!=1) throw new QueueCountMismatch();
    }

    void releaseBatch(long campaign, long epoch, java.util.Map<Integer, Integer> bucketCounts, int unbucketedCount) {
        if (unbucketedCount > 0) {
            if (db.update("""
                    UPDATE campaign_admission_control SET queued=queued-? WHERE campaign_id=? AND epoch=? AND queued>=?
                    """, unbucketedCount, campaign, epoch, unbucketedCount) != 1) throw new QueueCountMismatch();
        }
        if (bucketCounts != null && !bucketCounts.isEmpty()) {
            // Update in sorted bucket_no order to prevent lock-order deadlocks.
            var sortedBuckets = new ArrayList<>(bucketCounts.keySet());
            java.util.Collections.sort(sortedBuckets);
            for (int bucket : sortedBuckets) {
                int count = bucketCounts.get(bucket);
                if (count <= 0) continue;
                if (db.update("""
                        UPDATE campaign_queue_bucket SET queued=queued-?
                         WHERE campaign_id=? AND epoch=? AND bucket_no=? AND queued>=?
                        """, count, campaign, epoch, bucket, count) != 1) throw new QueueCountMismatch();
            }
        }
    }

    // The caller locks the current runtime row exclusively before inspecting or changing the counter.
    boolean reconcileCount(long campaign,long epoch,String operator,String reason) {
        record Count(Long epoch,Integer queued,int actual,int buckets) {}
        var count=db.queryForObject("""
                SELECT a.epoch,a.queued+COALESCE((SELECT SUM(b.queued) FROM campaign_queue_bucket b
                        WHERE b.campaign_id=a.campaign_id AND b.epoch=a.epoch),0),
                       (SELECT COUNT(*) FROM campaign_intent i
                    WHERE i.campaign_id=c.campaign_id AND i.epoch=c.epoch AND i.state='QUEUED'),a.bucket_count
                  FROM campaign_runtime c LEFT JOIN campaign_admission_control a USING(campaign_id)
                 WHERE c.campaign_id=? AND c.epoch=?
                """,(r,i) -> new Count(r.getObject(1,Long.class),r.getObject(2,Integer.class),r.getInt(3),r.getInt(4)),campaign,epoch);
        if (count.epoch()!=null && count.epoch()==epoch && count.queued()==count.actual()) {
            if (count.buckets()==1) return false;
            var matching=db.queryForObject("""
                    SELECT COUNT(*) FROM campaign_queue_bucket b WHERE b.campaign_id=? AND b.epoch=?
                      AND b.bucket_no<? AND b.queued=(SELECT COUNT(*) FROM campaign_intent i
                          WHERE i.campaign_id=b.campaign_id AND i.epoch=b.epoch AND i.state='QUEUED'
                            AND i.queue_bucket=b.bucket_no)
                    """,Integer.class,campaign,epoch,count.buckets());
            if (matching==count.buckets()) return false;
        }
        if (count.epoch()==null || count.epoch()!=epoch) reset(campaign,epoch);
        // Repair under the exclusive runtime lock, including missing layout metadata.
        // Keep a single authoritative counter until the next epoch.
        db.update("DELETE FROM campaign_queue_bucket WHERE campaign_id=?",campaign);
        db.update("""
                UPDATE campaign_intent SET queue_bucket=NULL WHERE campaign_id=? AND epoch=? AND state='QUEUED'
                """,campaign,epoch);
        CampaignReservations.requireOne(db.update("""
                UPDATE campaign_admission_control SET queued=?,bucket_count=1 WHERE campaign_id=? AND epoch=?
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
                // JDBC batching alone still commits each update when autocommit is enabled.
                // Bound the transaction to one page and keep sampling outside the write locks.
                int[] updated=budget.runWithPermit(PRESSURE,() -> tx.execute(status -> db.batchUpdate("""
                        UPDATE campaign_admission_control SET divisor=?,healthy_windows=?,sampled_at=UTC_TIMESTAMP(3)
                         WHERE campaign_id=? AND epoch=? AND sampled_at=?
                        """,changes)));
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
        } catch (RejectedExecutionException | DataAccessException | TransactionException unavailable) {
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
