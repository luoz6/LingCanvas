package com.lingcanvas.ai.campaign;

import com.lingcanvas.ai.campaign.CampaignQueueRedis.Fence;
import com.lingcanvas.ai.campaign.CampaignStockAudit.Hold;
import com.lingcanvas.ai.campaign.CampaignStockAudit.Snapshot;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClientException;
import org.springframework.web.server.ResponseStatusException;

import static com.lingcanvas.ai.campaign.CampaignDbBudget.Work.QUEUE;
import static com.lingcanvas.ai.campaign.CampaignReservations.requireOne;
import static com.lingcanvas.ai.campaign.CampaignStockAudit.fault;
import static com.lingcanvas.ai.trade.Trade.id;
import static com.lingcanvas.ai.trade.Trade.newId;
import static org.springframework.http.HttpStatus.CONFLICT;
import static org.springframework.http.HttpStatus.NOT_FOUND;

@Component
class CampaignRebuild {
    private static final Logger LOG=LoggerFactory.getLogger(CampaignRebuild.class);
    private static final int BATCH=128;
    private static final int MAX_ATTEMPTS=3;
    private static final int MAX_REBUILD_SECONDS=90;

    record Status(String campaignId,String epoch,String version,String state,boolean frozen,
                  String rebuildId,String targetEpoch,String phase,String lastError,Integer available,Integer reserved,Integer sold) {}
    private record Control(long epoch,long version,String state,boolean frozen,Long rebuild,Long target,
                           String phase,String owner,boolean live,long deadline) {}
    private record Cleanup(long campaign,long version,long rebuild,long source,long target,boolean committed) {}
    private record RebuildBudget(int attempts,boolean expired) {}

    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final CampaignDbBudget budget;
    private final CampaignRuntime runtime;
    private final CampaignQueueRedis redis;
    private final CampaignStockAudit audit;
    private final CampaignOrders orders;
    private final MeterRegistry meters;
    private final int leaseSeconds;
    private final int freezeSeconds;
    private final String owner=UUID.randomUUID().toString();

    CampaignRebuild(JdbcTemplate db,TransactionTemplate transaction,CampaignDbBudget budget,CampaignRuntime runtime,
                    CampaignQueueRedis redis,CampaignStockAudit audit,CampaignOrders orders,MeterRegistry meters,
                    @Value("${ai.campaign.rebuild.lease-seconds:30}") int leaseSeconds,
                    @Value("${ai.campaign.rebuild.freeze-seconds:8}") int freezeSeconds) {
        if (freezeSeconds<1 || freezeSeconds>=leaseSeconds || leaseSeconds>120) {
            throw new IllegalArgumentException("Invalid Campaign rebuild lease settings");
        }
        this.db=db;
        this.budget=budget;
        this.runtime=runtime;
        this.redis=redis;
        this.audit=audit;
        this.orders=orders;
        this.meters=meters;
        this.leaseSeconds=leaseSeconds;
        this.freezeSeconds=freezeSeconds;
        tx=new TransactionTemplate(transaction.getTransactionManager());
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        tx.setTimeout(5);
    }

    Status status(long campaign) {
        return budget.call(QUEUE,() -> db.query("""
                SELECT c.epoch,c.lease_version,c.state,c.freeze_t3,c.rebuild_id,c.target_epoch,c.rebuild_phase,
                       r.last_error,r.available,r.reserved,r.sold
                  FROM campaign_runtime c LEFT JOIN campaign_rebuild r ON r.rebuild_id=c.rebuild_id
                 WHERE c.campaign_id=? AND c.mode='REDIS_MQ'
                """,(r,i) -> new Status(Long.toString(campaign),r.getString(1),r.getString(2),r.getString(3),r.getBoolean(4),
                r.getString(5),r.getString(6),r.getString(7),r.getString(8),r.getObject(9,Integer.class),
                r.getObject(10,Integer.class),r.getObject(11,Integer.class)),campaign).stream().findFirst()
                .orElseThrow(() -> new ResponseStatusException(NOT_FOUND,"CAMPAIGN_REBUILD_UNAVAILABLE")));
    }

    void request(long campaign,long epoch,long expectedVersion,String actor,String reason,boolean rebuild) {
        budget.call(QUEUE,() -> tx.execute(status -> {
            var current=control(campaign,true);
            if (current.epoch()!=epoch || current.version()!=expectedVersion || !canReconcile(current)
                    || "DRAINING".equals(current.phase())) {
                throw new ResponseStatusException(CONFLICT,"CAMPAIGN_REBUILD_VERSION_CONFLICT");
            }
            long number=id(newId());
            String phase=rebuild ? "DRAINING" : "PAUSED";
            db.update("""
                    INSERT INTO campaign_rebuild(rebuild_id,campaign_id,source_epoch,expected_version,operator_name,reason,state)
                    VALUES (?,?,?,?,?,?,?)
                    """,number,campaign,epoch,expectedVersion,actor,reason,phase);
            requireOne(db.update("""
                    UPDATE campaign_runtime SET state='PAUSED',rebuild_id=?,rebuild_phase=?,lease_version=lease_version+1,
                           owner=NULL,lease_until=NULL WHERE campaign_id=?
                    """,number,phase,campaign));
            runtime.invalidateAfterCommit(campaign);
            if (rebuild) runtime.reconcileQueueCount(route(campaign,current),actor,reason);
            return null;
        }));
    }

    void reconcileQueueCount(long campaign,long epoch,long version,String actor,String reason) {
        budget.call(QUEUE,() -> tx.execute(status -> {
            var current=control(campaign,true);
            if (current.epoch()!=epoch || current.version()!=version || !canReconcile(current)) {
                throw new ResponseStatusException(CONFLICT,"CAMPAIGN_REBUILD_VERSION_CONFLICT");
            }
            runtime.reconcileQueueCountAndPause(route(campaign,current),actor,reason);
            return null;
        }));
    }

    private static boolean canReconcile(Control current) {
        return List.of("OPEN","PAUSED","ENDED").contains(current.state()) && !current.frozen();
    }

    private static CampaignRuntime.Route route(long campaign,Control current) {
        return new CampaignRuntime.Route(campaign,CampaignRuntime.Mode.REDIS_MQ,current.epoch(),current.state(),current.frozen());
    }

    @Scheduled(fixedDelayString="${ai.campaign.rebuild.scan-ms:500}",scheduler="campaignRebuildScheduler")
    void scan() {
        try {
            var due=budget.runWithPermit(QUEUE,() -> db.queryForList("""
                    SELECT c.campaign_id FROM campaign_runtime c JOIN campaign_rebuild r ON r.rebuild_id=c.rebuild_id
                     WHERE c.rebuild_phase IN ('DRAINING','STAGING','FROZEN','ABORTING')
                       AND (c.lease_until IS NULL OR c.lease_until<=UTC_TIMESTAMP(3))
                       AND (c.rebuild_phase<>'DRAINING' OR r.created_at<=TIMESTAMPADD(SECOND,-?,UTC_TIMESTAMP(3))
                            OR NOT EXISTS(SELECT 1 FROM campaign_intent i WHERE i.campaign_id=c.campaign_id AND i.state='QUEUED'))
                     ORDER BY c.updated_at,c.campaign_id LIMIT 4
                    """,Long.class,MAX_REBUILD_SECONDS));
            for (long campaign : due) {
                Fence fence=claim(campaign);
                if (fence!=null) execute(fence);
            }
            cleanOne();
        } catch (RejectedExecutionException | DataAccessException | TransactionException unavailable) {
            LOG.warn("Campaign rebuild scan deferred type={}",unavailable.getClass().getSimpleName());
        }
    }

    Fence claim(long campaign) {
        return transaction(() -> {
            var current=control(campaign,true);
            if (current.live() || current.rebuild()==null || current.phase()==null
                    || !List.of("DRAINING","STAGING","FROZEN","ABORTING").contains(current.phase())) return null;
            if ("ABORTING".equals(current.phase())) {
                // Renew the abort fence without allocating another stock generation.
                long version=Math.incrementExact(current.version());
                requireOne(db.update("""
                        UPDATE campaign_runtime SET owner=?,lease_version=?,lease_until=TIMESTAMPADD(SECOND,?,UTC_TIMESTAMP(3))
                         WHERE campaign_id=?
                        """,owner,version,leaseSeconds,campaign));
                return new Fence(campaign,current.epoch(),version,current.rebuild(),current.target(),
                        control(campaign,false).deadline());
            }
            var remaining=db.queryForObject("""
                    SELECT (SELECT COUNT(*) FROM campaign_rebuild_attempt a
                             WHERE a.campaign_id=r.campaign_id AND a.version>r.expected_version AND a.rebuild_id=r.rebuild_id),
                           r.created_at<=TIMESTAMPADD(SECOND,-?,UTC_TIMESTAMP(3))
                      FROM campaign_rebuild r WHERE r.rebuild_id=?
                    """,(r,i) -> new RebuildBudget(r.getInt(1),r.getBoolean(2)),MAX_REBUILD_SECONDS,current.rebuild());
            boolean exhausted=remaining.expired() || remaining.attempts()>=MAX_ATTEMPTS;
            if ("DRAINING".equals(current.phase())) {
                if (exhausted) {
                    requireOne(db.update("""
                            UPDATE campaign_rebuild SET state='ABORTED',last_error='REBUILD_BUDGET_EXHAUSTED' WHERE rebuild_id=?
                            """,current.rebuild()));
                    requireOne(db.update("""
                            UPDATE campaign_runtime SET rebuild_phase='ABORTED',lease_version=lease_version+1 WHERE campaign_id=?
                            """,campaign));
                    return null;
                }
                if (queued(campaign)) return null;
            }
            if (!exhausted) runtime.reconcileQueueCount(route(campaign,current),"rebuild","Check durable queue before staging");
            if ("REBUILDING".equals(current.state())) {
                requireOne(db.update("""
                        UPDATE campaign_rebuild_attempt SET state='TAKEN_OVER'
                         WHERE campaign_id=? AND version=? AND state='STAGING'
                        """,campaign,current.version()));
            }
            long version=Math.incrementExact(current.version());
            if (exhausted) {
                requireOne(db.update("""
                        UPDATE campaign_runtime SET rebuild_phase='ABORTING',owner=?,lease_version=?,
                               lease_until=TIMESTAMPADD(SECOND,?,UTC_TIMESTAMP(3)) WHERE campaign_id=?
                        """,owner,version,leaseSeconds,campaign));
                return new Fence(campaign,current.epoch(),version,current.rebuild(),current.target(),control(campaign,false).deadline());
            }
            long target=Math.incrementExact(Math.max(current.epoch(),Objects.requireNonNullElse(current.target(),0L)));
            db.update("""
                    INSERT INTO campaign_rebuild_attempt(campaign_id,version,rebuild_id,source_epoch,target_epoch,state)
                    VALUES (?,?,?,?,?,'STAGING')
                    """,campaign,version,current.rebuild(),current.epoch(),target);
            requireOne(db.update("""
                    UPDATE campaign_runtime SET state='REBUILDING',rebuild_phase=IF(freeze_t3,'FROZEN','STAGING'),
                           target_epoch=?,owner=?,lease_version=?,lease_until=LEAST(TIMESTAMPADD(SECOND,?,UTC_TIMESTAMP(3)),
                             (SELECT TIMESTAMPADD(SECOND,?,created_at) FROM campaign_rebuild WHERE rebuild_id=?))
                     WHERE campaign_id=?
                    """,target,owner,version,current.frozen() ? freezeSeconds : leaseSeconds,
                    MAX_REBUILD_SECONDS,current.rebuild(),campaign));
            requireOne(db.update("UPDATE campaign_rebuild SET state='REBUILDING' WHERE rebuild_id=?",current.rebuild()));
            return new Fence(campaign,current.epoch(),version,current.rebuild(),target,control(campaign,false).deadline());
        });
    }

    void execute(Fence fence) {
        try {
            var current=live(fence);
            if ("ABORTING".equals(current.phase())) {
                abort(fence,"REBUILD_BUDGET_EXHAUSTED");
                return;
            }
            checkRedis(redis.rebuild("fence",fence.withDeadline(current.deadline())));
            Snapshot initial=audit.read(fence.campaign(),redis.maxHolds());
            if (!current.frozen()) verifyRejectedOrders(fence);
            write("put",fence,initial.holds().values());
            freeze(fence);
            Snapshot finalStock=audit.read(fence.campaign(),redis.maxHolds());
            write("remove",fence,initial.holds().values().stream()
                    .filter(hold -> !finalStock.holds().containsKey(hold.reservation())).toList());
            write("put",fence,finalStock.holds().values().stream()
                    .filter(hold -> !hold.equals(initial.holds().get(hold.reservation()))).toList());
            write("verify",fence,finalStock.holds().values());
            checkRedis(redis.publish(fence.withDeadline(live(fence).deadline()),finalStock));
            complete(fence,finalStock);
            meters.counter("ai.campaign.rebuild.completed").increment();
        } catch (LeaseLost stale) {
            // Only the current holder can switch or remove the barrier.
        } catch (CampaignStockAudit.Fault failure) {
            abort(fence,failure.getMessage());
        } catch (RestClientException | ResponseStatusException unavailable) {
            abort(fence,"ORDER_CHECK_UNAVAILABLE");
        } catch (DataAccessException | TransactionException | RejectedExecutionException unavailable) {
            abort(fence,"DEPENDENCY_UNAVAILABLE");
        }
    }

    private void verifyRejectedOrders(Fence fence) {
        long after=0;
        while (true) {
            live(fence);
            var rejected=audit.rejected(fence.campaign(),after);
            if (rejected.isEmpty()) return;
            if (orders.hasOrderForAnyPurchase(rejected.stream().map(CampaignStockAudit.Rejected::purchase).toList())) {
                throw fault("REJECTED_HAS_ORDER");
            }
            after=rejected.get(rejected.size()-1).reservation();
        }
    }

    private void write(String operation,Fence fence,Collection<Hold> rows) {
        var batch=new ArrayList<Hold>(BATCH);
        for (var row : rows) {
            batch.add(row);
            if (batch.size()==BATCH) {
                checkRedis(redis.writeSnapshot(operation,fence.withDeadline(live(fence).deadline()),batch));
                batch.clear();
            }
        }
        if (!batch.isEmpty()) {
            checkRedis(redis.writeSnapshot(operation,fence.withDeadline(live(fence).deadline()),batch));
        }
    }

    void freeze(Fence fence) {
        transaction(() -> {
            var current=requireLease(fence,true);
            if (queued(fence.campaign())) throw fault("QUEUE_NOT_DRAINED");
            if (!current.frozen()) {
                requireOne(db.update("""
                        UPDATE campaign_runtime SET freeze_t3=TRUE,rebuild_phase='FROZEN',
                               lease_until=LEAST(lease_until,TIMESTAMPADD(SECOND,?,UTC_TIMESTAMP(3))) WHERE campaign_id=?
                        """,freezeSeconds,fence.campaign()));
                LOG.warn("Campaign terminal barrier engaged campaign={} rebuild={} version={}",
                        fence.campaign(),fence.rebuild(),fence.version());
            }
            return null;
        });
    }

    void complete(Fence fence,Snapshot verified) {
        transaction(() -> {
            if (!requireLease(fence,true).frozen() || queued(fence.campaign())) throw fault("FREEZE_NOT_VERIFIED");
            requireOne(db.update("""
                    UPDATE campaign_rebuild_attempt SET state='COMMITTED' WHERE campaign_id=? AND version=? AND state='STAGING'
                    """,fence.campaign(),fence.version()));
            requireOne(db.update("""
                    UPDATE campaign_rebuild SET state='COMMITTED',available=?,reserved=?,sold=?,last_error=NULL WHERE rebuild_id=?
                    """,verified.available(),verified.reserved(),verified.sold(),fence.rebuild()));
            runtime.resetPressure(fence.campaign(),fence.target());
            finish(fence,verified.ended() ? "ENDED" : "OPEN","COMMITTED",fence.target());
            return null;
        });
    }

    private void abort(Fence fence,String reason) {
        LOG.warn("Campaign rebuild interrupted campaign={} rebuild={} version={} reason={}",
                fence.campaign(),fence.rebuild(),fence.version(),reason);
        meters.counter("ai.campaign.rebuild.retry","reason",reason).increment();
        try {
            transaction(() -> {
                requireLease(fence,true);
                requireOne(db.update("UPDATE campaign_rebuild SET last_error=? WHERE rebuild_id=?",reason,fence.rebuild()));
                return null;
            });
            // A failed Redis reply never authorizes a database unfreeze.
            checkRedis(redis.rebuild("block",fence.withDeadline(live(fence).deadline())));
            transaction(() -> {
                var current=requireLease(fence,true);
                if (!"ABORTING".equals(current.phase())) {
                    requireOne(db.update("""
                            UPDATE campaign_rebuild_attempt SET state='ABORTED' WHERE campaign_id=? AND version=? AND state='STAGING'
                            """,fence.campaign(),fence.version()));
                }
                requireOne(db.update("UPDATE campaign_rebuild SET state='ABORTED',last_error=? WHERE rebuild_id=?",reason,fence.rebuild()));
                finish(fence,"PAUSED","ABORTED",fence.source());
                return null;
            });
        } catch (LeaseLost | CampaignStockAudit.Fault | DataAccessException | TransactionException | RejectedExecutionException deferred) {
            LOG.error("Campaign rebuild could not fence Redis before clearing the barrier campaign={} rebuild={} reason={}",
                    fence.campaign(),fence.rebuild(),reason);
            meters.counter("ai.campaign.rebuild.abort.deferred").increment();
        }
    }

    private void finish(Fence fence,String state,String phase,long epoch) {
        int changed=db.update("""
                UPDATE campaign_runtime SET epoch=?,state=?,rebuild_phase=?,freeze_t3=FALSE,owner=NULL,lease_until=NULL,
                       lease_version=lease_version+1 WHERE campaign_id=? AND lease_until>UTC_TIMESTAMP(3)
                """,epoch,state,phase,fence.campaign());
        if (changed!=1) throw new LeaseLost();
        runtime.invalidateAfterCommit(fence.campaign());
    }

    void cleanOne() {
        var rows=budget.runWithPermit(QUEUE,() -> db.query("""
                SELECT campaign_id,version,rebuild_id,source_epoch,target_epoch,state FROM campaign_rebuild_attempt
                 WHERE state IN ('COMMITTED','TAKEN_OVER','ABORTED') AND cleaned_at IS NULL
                 ORDER BY campaign_id,version LIMIT 8
                """,(r,i) -> new Cleanup(r.getLong(1),r.getLong(2),r.getLong(3),r.getLong(4),r.getLong(5),"COMMITTED".equals(r.getString(6)))));
        for (var row : rows) {
            if (row.committed()) {
                int updated=budget.runWithPermit(QUEUE,() -> db.update("""
                        UPDATE campaign_projection_task SET state='SUPERSEDED',covered_by_rebuild_id=?,lease_until=NULL
                         WHERE campaign_id=? AND epoch<=? AND state IN ('PENDING','RUNNING') LIMIT 128
                        """,row.rebuild(),row.campaign(),row.source()));
                if (updated==128) continue;
            }
            long obsolete=row.committed() ? row.source() : row.target();
            var keys=new Fence(row.campaign(),row.source(),row.version(),row.rebuild(),obsolete,0);
            if (redis.rebuild("cleanup",keys)==CampaignQueueRedis.Result.OK) {
                budget.runWithPermit(QUEUE,() -> db.update("""
                        UPDATE campaign_rebuild_attempt SET cleaned_at=UTC_TIMESTAMP(3) WHERE campaign_id=? AND version=?
                        """,row.campaign(),row.version()));
            }
        }
    }

    private boolean queued(long campaign) {
        return Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM campaign_intent WHERE campaign_id=? AND state='QUEUED')
                """,Boolean.class,campaign));
    }

    private Control live(Fence fence) {
        return budget.runWithPermit(QUEUE,() -> requireLease(fence,false));
    }

    private Control requireLease(Fence fence,boolean lock) {
        var current=control(fence.campaign(),lock);
        if (!current.live() || !"REBUILDING".equals(current.state()) || !owner.equals(current.owner()) || current.version()!=fence.version()
                || current.epoch()!=fence.source() || !Objects.equals(current.rebuild(),fence.rebuild())
                || !Objects.equals(current.target(),fence.target())) throw new LeaseLost();
        return current;
    }

    private Control control(long campaign,boolean lock) {
        return db.query("""
                SELECT epoch,lease_version,state,freeze_t3,rebuild_id,target_epoch,rebuild_phase,owner,
                       lease_until>UTC_TIMESTAMP(3),FLOOR(UNIX_TIMESTAMP(lease_until)*1000)
                  FROM campaign_runtime WHERE campaign_id=? AND mode='REDIS_MQ'
                """+(lock ? " FOR UPDATE" : ""),(r,i) -> new Control(r.getLong(1),r.getLong(2),r.getString(3),
                r.getBoolean(4),r.getObject(5,Long.class),r.getObject(6,Long.class),r.getString(7),r.getString(8),r.getBoolean(9),
                r.getLong(10)),campaign)
                .stream().findFirst().orElseThrow(() -> new ResponseStatusException(NOT_FOUND,"CAMPAIGN_REBUILD_UNAVAILABLE"));
    }

    private <T> T transaction(Supplier<T> action) {
        return budget.runWithPermit(QUEUE,() -> tx.execute(status -> action.get()));
    }

    private static void checkRedis(CampaignQueueRedis.Result result) {
        if (result!=CampaignQueueRedis.Result.OK) throw fault("REDIS_REBUILD_FENCED");
    }

    private static final class LeaseLost extends RuntimeException {}
}
