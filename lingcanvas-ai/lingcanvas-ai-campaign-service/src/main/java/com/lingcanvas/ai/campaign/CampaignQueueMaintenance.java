package com.lingcanvas.ai.campaign;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import static com.lingcanvas.ai.trade.Trade.*;

@Component
class CampaignQueueMaintenance {
    private static final Logger LOG = LoggerFactory.getLogger(CampaignQueueMaintenance.class);
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final ObjectMapper json;
    private final CampaignRuntime runtime;
    private final CampaignQueueRedis redis;
    private final CampaignQueueTasks tasks;
    private final CampaignDbBudget budget;
    private final MeterRegistry meters;
    private final CampaignConfirmationExceptions exceptions;
    private final int batchSize;
    private final int maxBatches;
    private long scanAfter;

    CampaignQueueMaintenance(JdbcTemplate db,TransactionTemplate transaction,ObjectMapper json,CampaignRuntime runtime,
                             CampaignQueueRedis redis,CampaignQueueTasks tasks,CampaignDbBudget budget,
                             int batchSize,int maxBatches) {
        this(db,transaction,json,runtime,redis,tasks,budget,(MeterRegistry) null,
                new CampaignConfirmationExceptions(db,transaction,json,(MeterRegistry) null,"campaign-ops-quarantine"),
                batchSize,maxBatches);
    }

    @Autowired
    CampaignQueueMaintenance(JdbcTemplate db,TransactionTemplate transaction,ObjectMapper json,CampaignRuntime runtime,
                             CampaignQueueRedis redis,CampaignQueueTasks tasks,CampaignDbBudget budget,
                             ObjectProvider<MeterRegistry> meters,
                             ObjectProvider<CampaignConfirmationExceptions> exceptions,
                             @Value("${ai.campaign.queue.batch-size:64}") int batchSize,
                             @Value("${ai.campaign.queue.max-batches:8}") int maxBatches) {
        this(db,transaction,json,runtime,redis,tasks,budget,
                meters == null ? null : meters.getIfAvailable(),
                exceptions == null ? null : exceptions.getIfAvailable(),
                batchSize,maxBatches);
    }

    private CampaignQueueMaintenance(JdbcTemplate db,TransactionTemplate transaction,ObjectMapper json,CampaignRuntime runtime,
                                     CampaignQueueRedis redis,CampaignQueueTasks tasks,CampaignDbBudget budget,
                                     MeterRegistry meters,CampaignConfirmationExceptions exceptions,
                                     int batchSize,int maxBatches) {
        if (batchSize<1 || batchSize>256 || maxBatches<1 || maxBatches>32) {
            throw new IllegalArgumentException("Invalid Campaign queue scan settings");
        }
        this.db = db;
        this.tx = new TransactionTemplate(transaction.getTransactionManager());
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        tx.setTimeout(3);
        this.json = json;
        this.runtime = runtime;
        this.redis = redis;
        this.tasks = tasks;
        this.budget = budget;
        this.meters = meters;
        this.exceptions = exceptions;
        this.batchSize = batchSize;
        this.maxBatches = maxBatches;
    }

    @Scheduled(fixedDelayString="${ai.campaign.queue.scan-ms:${ai.campaign.queue-scan-ms:500}}",scheduler="campaignQueueScheduler")
    void scan() {
        long intentStart = System.nanoTime();
        try {
            scanIntents();
        } catch (RejectedExecutionException | DataAccessException unavailable) {
            LOG.debug("Campaign intent scan deferred",unavailable);
        } finally {
            recordScanDuration("intents", intentStart);
        }
        long orphanStart = System.nanoTime();
        try {
            findOrphans();
        } catch (RejectedExecutionException | DataAccessException unavailable) {
            LOG.debug("Campaign orphan scan deferred",unavailable);
        } finally {
            recordScanDuration("orphans", orphanStart);
        }
    }

    private void recordScanDuration(String kind, long startNanos) {
        if (meters != null) {
            meters.timer("ai.campaign.queue.scan.duration", "kind", kind)
                    .record(System.nanoTime() - startNanos, TimeUnit.NANOSECONDS);
        }
    }

    private void countReplay(String outcome) {
        if (meters != null) {
            meters.counter("ai.campaign.confirm.replay", "outcome", outcome).increment();
        }
    }

    void findOrphans() {
        var routes = budget.runWithPermit(CampaignDbBudget.Work.QUEUE,() -> runtime.redisRoutes(scanAfter));
        scanAfter = routes.size()<32 ? 0 : routes.get(routes.size()-1).campaign();
        for (var route : routes) {
            if ("PREPARING".equals(route.state()) || "REBUILDING".equals(route.state())) continue;
            java.util.List<String> pending;
            try {
                if (route.open() && redis.health(route)!=CampaignQueueRedis.Result.OK) {
                    pending=null;
                } else {
                    pending=redis.due(route);
                }
            } catch (org.springframework.dao.DataAccessException unavailable) {
                pending=null;
            }
            if (pending==null) {
                LOG.warn("Campaign Redis health check failed campaign={} epoch={}",route.campaign(),route.epoch());
                if (route.open()) tasks.pause(route);
                continue;
            }
            try {
                for (String reservation : pending) tasks.recover(route,id(reservation));
            } catch (RejectedExecutionException busy) {
                throw busy;
            } catch (RuntimeException failure) {
                LOG.warn("Campaign orphan scan deferred campaign={} type={}",route.campaign(),failure.getClass().getSimpleName());
            }
        }
    }

    @Scheduled(fixedDelayString="${ai.campaign.queue.metrics-ms:5000}",scheduler="campaignQueueScheduler")
    void sampleRedisFootprints() {
        long start = System.nanoTime();
        try {
            var eligible = new java.util.ArrayList<CampaignRuntime.Route>();
            long after = 0L;
            for (int page = 0; page < 16; page++) {
                long cursor = after;
                var batch = budget.runWithPermit(CampaignDbBudget.Work.QUEUE, () -> runtime.redisRoutes(cursor));
                for (var route : batch) {
                    if (!"PREPARING".equals(route.state()) && !"REBUILDING".equals(route.state())) {
                        eligible.add(route);
                    }
                }
                if (batch.size() < 32) break;
                after = batch.get(batch.size() - 1).campaign();
            }
            var samples = eligible.isEmpty() ? List.<CampaignQueueRedis.Footprint>of() : redis.sampleFootprints(eligible);
            redis.recordFootprintSummary(samples);
            redis.recordFootprintSampleOutcome(true);
        } catch (RuntimeException failure) {
            // Monitoring failure must NEVER pause or alter campaign state; keep previous gauge values and timestamp.
            redis.recordFootprintSampleOutcome(false);
            LOG.warn("Campaign Redis footprint sampling failed type={}", failure.getClass().getSimpleName());
        } finally {
            recordScanDuration("redis_footprint", start);
        }
    }

    private record Locator(long campaign,long reservation,long epoch) {}
    private record Intent(long purchase,long epoch,LocalDateTime acceptedAt,LocalDateTime confirmBy,int attempts) {}
    private record Event(String id,String payload,String state,int attempts,String lastError) {}

    private void scanIntents() {
        for (int batch=0;batch<maxBatches;batch++) {
            var due = budget.runWithPermit(CampaignDbBudget.Work.QUEUE,() -> db.query("""
                    SELECT i.campaign_id,i.reservation_id,i.epoch FROM campaign_intent i
                      JOIN campaign_runtime c ON c.campaign_id=i.campaign_id AND c.mode='REDIS_MQ'
                     WHERE i.state='QUEUED' AND i.next_check_at<=UTC_TIMESTAMP(3) AND c.state<>'REBUILDING'
                     ORDER BY i.next_check_at,i.reservation_id LIMIT ?
                    """,(r,i) -> new Locator(r.getLong(1),r.getLong(2),r.getLong(3)),batchSize));
            boolean progressed=false;
            for (var locator : due) {
                try {
                    progressed |= Boolean.TRUE.equals(budget.runWithPermit(CampaignDbBudget.Work.QUEUE,
                            () -> tx.execute(status -> reconcile(locator))));
                } catch (RuntimeException failure) {
                    progressed |= defer(locator,failure);
                }
            }
            if (due.size()<batchSize || !progressed) break;
        }
    }

    private boolean defer(Locator loc,RuntimeException failure) {
        LOG.warn("Campaign intent scan failed campaign={} reservation={} type={}",
                loc.campaign(),loc.reservation(),failure.getClass().getSimpleName());
        try {
            if (failure instanceof CampaignPressure.QueueCountMismatch && tasks.repairQueueCount(loc.campaign(),loc.epoch())) {
                return true;
            }
            return budget.runWithPermit(CampaignDbBudget.Work.QUEUE,() -> db.update("""
                        UPDATE campaign_intent SET next_check_at=TIMESTAMPADD(SECOND,10,UTC_TIMESTAMP(3))
                         WHERE reservation_id=? AND campaign_id=? AND epoch=? AND state='QUEUED'
                           AND next_check_at<=UTC_TIMESTAMP(3)
                        """,loc.reservation(),loc.campaign(),loc.epoch()))==1;
        } catch (RuntimeException deferred) {
            LOG.warn("Campaign intent retry could not be scheduled campaign={} reservation={} type={}",
                    loc.campaign(),loc.reservation(),deferred.getClass().getSimpleName());
            return false;
        }
    }

    private boolean reconcile(Locator loc) {
        var current = runtime.share(loc.campaign());
        if (current.mode()!=CampaignRuntime.Mode.REDIS_MQ || "REBUILDING".equals(current.state())) return false;
        var rows = db.query("""
                SELECT purchase_no,epoch,accepted_at,confirm_by,attempts FROM campaign_intent
                 WHERE reservation_id=? AND campaign_id=? AND state='QUEUED' AND next_check_at<=UTC_TIMESTAMP(3)
                 FOR UPDATE SKIP LOCKED
                """,(r,i) -> new Intent(r.getLong(1),r.getLong(2),r.getObject(3,LocalDateTime.class),
                r.getObject(4,LocalDateTime.class),r.getInt(5)),loc.reservation(),loc.campaign());
        if (rows.isEmpty()) return false;
        var intent = rows.get(0);
        if (current.epoch()!=intent.epoch()) throw new IllegalStateException("Queued intent has a stale epoch");
        var now = db.queryForObject("SELECT UTC_TIMESTAMP(3)",LocalDateTime.class);
        if (!now.isBefore(intent.confirmBy())) {
            tasks.reject(new CampaignRuntime.Route(loc.campaign(),current.mode(),intent.epoch(),current.state()),
                    loc.reservation(),"QUEUE_EXPIRED");
            if (exceptions != null) {
                exceptions.markExpiredByReservation(CampaignConfirmation.GROUP, loc.reservation(),
                        "CONFIRM_DEADLINE_EXPIRED", "QUEUE_EXPIRED");
            }
            countReplay("expired");
            return true;
        }
        int added = intent.attempts()<3 && replayConfirmation(loc,intent) ? 1 : 0;
        db.update("""
                UPDATE campaign_intent SET attempts=attempts+?,next_check_at=?
                 WHERE reservation_id=?
                """,added,nextCheck(now,intent),loc.reservation());
        return true;
    }

    private LocalDateTime nextCheck(LocalDateTime now,Intent intent) {
        for (int seconds : List.of(10,20)) {
            var due = intent.acceptedAt().plusSeconds(seconds);
            if (due.isAfter(now) && due.isBefore(intent.confirmBy())) return due;
        }
        return intent.confirmBy();
    }

    private boolean replayConfirmation(Locator loc,Intent intent) {
        var originals = db.query("""
                SELECT event_id,payload,state,attempts,last_error FROM outbox_event WHERE topic=? AND biz_id=? FOR UPDATE
                """,(r,i) -> new Event(r.getString(1),r.getString(2),r.getString(3),r.getInt(4),r.getString(5)),
                CAMPAIGN_CONFIRM,Long.toString(intent.purchase()));
        if (originals.size()!=1 || !matches(loc,intent,originals.get(0))) {
            LOG.error("Campaign confirmation event missing or mismatched campaign={} purchase={}",loc.campaign(),intent.purchase());
            countReplay("mismatch");
            return false;
        }
        var event = originals.get(0);
        if (Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM consumed_event WHERE consumer_group=? AND event_id=?)
                """,Boolean.class,CampaignConfirmation.GROUP,event.id()))) {
            LOG.error("Consumed confirmation still has queued intent campaign={} purchase={}",loc.campaign(),intent.purchase());
            countReplay("already_consumed");
            return false;
        }
        if (exceptions != null) {
            String quarantineStatus = exceptions.activeEventStatus(CampaignConfirmation.GROUP, event.id());
            if ("ISOLATED".equals(quarantineStatus)) {
                LOG.debug("Skipping automatic replay for isolated confirmation event={} campaign={} purchase={}",
                        event.id(), loc.campaign(), intent.purchase());
                countReplay("isolated");
                return false;
            }
            if ("REPLAY_PENDING".equals(quarantineStatus)) {
                LOG.debug("Skipping automatic replay while manual replay is pending event={} campaign={} purchase={}",
                        event.id(), loc.campaign(), intent.purchase());
                countReplay("replay_pending");
                return false;
            }
        }
        if (event.attempts()>=10 || !(event.state().equals("SENT")
                || event.state().equals("FAILED") && event.lastError()!=null && !List.of("DEADLINE_EXPIRED","DEADLINE_MISSING",
                "MISSING_BUSINESS","INVALID_PAYLOAD","INVALID_BUSINESS_ID").contains(event.lastError()))) {
            countReplay("skipped");
            return false;
        }
        boolean requeued = db.update("""
                UPDATE outbox_event SET state='PENDING',next_send_at=UTC_TIMESTAMP(3)
                 WHERE event_id=? AND state=? AND attempts<10 AND UTC_TIMESTAMP(3)<?
                """,event.id(),event.state(),intent.confirmBy())==1;
        countReplay(requeued ? "requeued" : "skipped");
        return requeued;
    }

    private boolean matches(Locator loc,Intent intent,Event event) {
        try {
            var envelope = json.readTree(event.payload());
            var version = envelope.path("schemaVersion");
            return version.isIntegralNumber() && version.intValue()==1
                    && event.id().equals(UUID.fromString(event.id()).toString())
                    && event.id().equals(envelope.path("eventId").textValue())
                    && Long.toString(intent.purchase()).equals(envelope.path("bizId").textValue())
                    && new CampaignConfirm(Long.toString(intent.purchase()),Long.toString(loc.reservation()),
                    Long.toString(loc.campaign()),Long.toString(intent.epoch()))
                    .equals(json.treeToValue(envelope.path("payload"),CampaignConfirm.class));
        } catch (JsonProcessingException | IllegalArgumentException invalid) {
            return false;
        }
    }
}
