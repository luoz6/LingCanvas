package com.lingcanvas.ai.campaign;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.ArrayList;
import java.util.Collections;
import java.util.concurrent.RejectedExecutionException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.server.ResponseStatusException;

import static org.springframework.http.HttpStatus.NOT_FOUND;
import static org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE;
import static org.springframework.http.HttpStatus.TOO_MANY_REQUESTS;

@Component
class CampaignRuntime {
    enum Mode { MYSQL, REDIS_MQ }
    record Route(long campaign, Mode mode, long epoch, String state,boolean freezeTerminal,int divisor,boolean queueFull,int buckets) {
        Route(long campaign,Mode mode,long epoch,String state) {
            this(campaign,mode,epoch,state,false);
        }
        Route(long campaign,Mode mode,long epoch,String state,boolean freezeTerminal) {
            this(campaign,mode,epoch,state,freezeTerminal,1,false,1);
        }
        boolean open() { return "OPEN".equals(state) && divisor>0; }
        boolean matches(Route other) { return mode == other.mode && epoch == other.epoch; }
    }

    private final JdbcTemplate db;
    private final Cache<Long,Route> admissionRoutes;
    // A short tombstone also covers a SELECT that started just before T2 committed.
    private final Cache<Long,Boolean> completed=Caffeine.newBuilder().maximumSize(10_000)
            .expireAfterWrite(Duration.ofSeconds(1)).build();
    private final MeterRegistry meters;
    private final int backlogSeconds;
    private final CampaignPressure pressure;

    CampaignRuntime(JdbcTemplate db) {
        this(db,null,500,30,null);
    }

    CampaignRuntime(JdbcTemplate db,MeterRegistry meters,
                    long cacheMs,int backlogSeconds) {
        this(db,meters,cacheMs,backlogSeconds,null);
    }

    @Autowired
    CampaignRuntime(JdbcTemplate db,MeterRegistry meters,
                    @Value("${ai.campaign.runtime-cache-ms:500}") long cacheMs,
                    @Value("${ai.campaign.projection.block-after-seconds:30}") int backlogSeconds,CampaignPressure pressure) {
        if (cacheMs<0 || cacheMs>5000 || backlogSeconds<1) throw new IllegalArgumentException("Invalid Campaign runtime settings");
        this.db = db;
        this.meters = meters;
        this.backlogSeconds = backlogSeconds;
        this.pressure=pressure;
        admissionRoutes = Caffeine.newBuilder().maximumSize(10_000).expireAfterWrite(Duration.ofMillis(cacheMs)).build();
    }

    Route read(long campaign) { return admissionRoute(campaign,false); }
    Route cachedAdmission(long campaign,CampaignDbBudget budget) {
        return admissionRoutes.get(campaign,key -> budget.call(CampaignDbBudget.Work.ADMISSION,() -> {
            if (meters!=null) meters.counter("ai.campaign.runtime.reads").increment();
            return read(key);
        }));
    }
    Route share(long campaign) { return route(campaign," FOR SHARE"); }
    Route lock(long campaign) { return route(campaign," FOR UPDATE"); }
    Route tryLock(long campaign) {
        return routes(campaign," FOR UPDATE SKIP LOCKED").stream().findFirst().orElse(null);
    }

    private Route route(long campaign,String locking) {
        return routes(campaign,locking)
                .stream().findFirst().orElseThrow(() -> new ResponseStatusException(NOT_FOUND,"CAMPAIGN_UNAVAILABLE"));
    }

    private List<Route> routes(long campaign,String locking) {
        return db.query("SELECT mode,epoch,state,freeze_t3 FROM campaign_runtime WHERE campaign_id=?"+locking,
                (r,i) -> new Route(campaign,Mode.valueOf(r.getString(1)),r.getLong(2),r.getString(3),r.getBoolean(4)),campaign);
    }

    List<Route> redisRoutes(long after) {
        return db.query("""
                SELECT campaign_id,epoch,state FROM campaign_runtime
                 WHERE mode='REDIS_MQ' AND campaign_id>? ORDER BY campaign_id LIMIT 32
                """,(r,i) -> new Route(r.getLong(1),Mode.REDIS_MQ,r.getLong(2),r.getString(3)),after);
    }

    Route requireOpen(Route expected) {
        var current = admissionRoute(expected.campaign(),true);
        if (!current.open() || !current.matches(expected)) throw unavailable();
        if (current.queueFull()) throw new ResponseStatusException(TOO_MANY_REQUESTS,"CAMPAIGN_BUSY");
        return current;
    }

    void resetPressure(long campaign,long epoch) {
        if (pressure!=null) pressure.reset(campaign,epoch);
    }

    void reserveQueueSlot(Route route,long reservation) {
        if (pressure!=null) pressure.reserve(route.campaign(),route.epoch(),route.buckets(),reservation);
    }

    void releaseQueueSlot(Route route,long reservation,Integer bucket) {
        if (pressure!=null) pressure.release(route.campaign(),route.epoch(),bucket);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCommit() { completed.put(reservation,true); }
        });
    }

    void releaseQueueSlots(Route route, List<Long> reservations, java.util.Map<Integer, Integer> bucketCounts, int unbucketedCount) {
        if (pressure!=null) pressure.releaseBatch(route.campaign(),route.epoch(),bucketCounts,unbucketedCount);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCommit() {
                for (long reservation : reservations) completed.put(reservation,true);
            }
        });
    }

    boolean recentlyCompleted(long reservation) {
        return completed.getIfPresent(reservation)!=null;
    }

    boolean reconcileQueueCount(Route current,String operator,String reason) {
        return pressure!=null && pressure.reconcileCount(current.campaign(),current.epoch(),operator,reason);
    }

    boolean reconcileQueueCountAndPause(Route current,String operator,String reason) {
        if (!reconcileQueueCount(current,operator,reason)) return false;
        // The exclusive runtime lock covers both the corrected count and the operator version.
        CampaignReservations.requireOne(db.update("""
                UPDATE campaign_runtime SET state=IF(state='OPEN','PAUSED',state),lease_version=lease_version+1
                 WHERE campaign_id=? AND epoch=?
                """,current.campaign(),current.epoch()));
        invalidateAfterCommit(current.campaign());
        return true;
    }

    Route terminal(long campaign) {
        var current = share(campaign);
        if (current.freezeTerminal()) {
            if (meters!=null) meters.counter("ai.campaign.rebuild.terminal.deferred").increment();
            throw new RejectedExecutionException("Campaign terminal processing is frozen");
        }
        return current;
    }

    private Route admissionRoute(long campaign,boolean locking) {
        return admissionRoutes(List.of(campaign),locking).stream().findFirst()
                .orElseThrow(() -> new ResponseStatusException(NOT_FOUND,"CAMPAIGN_UNAVAILABLE"));
    }

    List<Route> admissionRoutes(List<Long> ids,boolean locking) {
        if (ids.isEmpty()) return List.of();
        var args=new ArrayList<Object>(List.of(backlogSeconds,pressure!=null,CampaignPressure.STALE_SECONDS,
                pressure!=null ? pressure.maximumQueued() : Integer.MAX_VALUE));
        args.addAll(ids);
        return db.query("""
                SELECT c.campaign_id,c.mode,c.epoch,
                       CASE WHEN c.mode='REDIS_MQ' AND c.state='OPEN' AND (EXISTS(
                           SELECT 1 FROM campaign_intent i WHERE i.campaign_id=c.campaign_id AND i.epoch=c.epoch
                             AND i.state='REJECTED' AND i.reason='CAMPAIGN_SOLD_OUT'
                       ) OR EXISTS(
                           SELECT 1 FROM campaign_projection_task t
                            WHERE t.campaign_id=c.campaign_id AND t.epoch=c.epoch AND t.state IN ('PENDING','RUNNING')
                              AND t.created_at<=TIMESTAMPADD(SECOND,-?,UTC_TIMESTAMP(3))
                       )) THEN 'PAUSED' ELSE c.state END,
                       c.freeze_t3,
                       CASE WHEN c.mode='REDIS_MQ' AND ? THEN
                           IF(a.sampled_at>TIMESTAMPADD(SECOND,-?,UTC_TIMESTAMP(3)),a.divisor,0) ELSE 1 END,
                       COALESCE(IF(a.bucket_count>1,(SELECT SUM(b.queued) FROM campaign_queue_bucket b
                           WHERE b.campaign_id=c.campaign_id AND b.epoch=c.epoch),a.queued)>=?,FALSE),
                       COALESCE(a.bucket_count,1)
                  FROM campaign_runtime c LEFT JOIN campaign_admission_control a USING(campaign_id,epoch)
                 WHERE c.campaign_id IN (
                """+String.join(",",Collections.nCopies(ids.size(),"?"))+")"+(locking ? " FOR SHARE OF c" : ""),
                (r,i) -> new Route(r.getLong(1),Mode.valueOf(r.getString(2)),r.getLong(3),r.getString(4),
                        r.getBoolean(5),r.getInt(6),r.getBoolean(7),r.getInt(8)),args.toArray());
    }

    void invalidateAfterCommit(long campaign) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() { admissionRoutes.invalidate(campaign); }
            });
        } else {
            admissionRoutes.invalidate(campaign);
        }
    }

    void pause(Route route) {
        int changed=db.update("""
                UPDATE campaign_runtime SET state='PAUSED',lease_version=lease_version+1
                 WHERE campaign_id=? AND mode='REDIS_MQ' AND epoch=? AND state='OPEN'
                """,route.campaign(),route.epoch());
        if (changed==1) invalidateAfterCommit(route.campaign());
    }

    static ResponseStatusException unavailable() {
        return new ResponseStatusException(SERVICE_UNAVAILABLE,"CAMPAIGN_ADMISSION_UNAVAILABLE");
    }
}
