package com.lingcanvas.ai.campaign;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.lingcanvas.ai.trade.TradeMessages;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.apache.rocketmq.client.apis.ClientException;
import org.apache.rocketmq.client.apis.consumer.PushConsumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import static com.lingcanvas.ai.campaign.CampaignReservations.requireOne;
import static com.lingcanvas.ai.trade.Trade.*;

@Configuration(proxyBeanMethods=false)
class CampaignConfirmation {
    static final String GROUP = "campaign-confirm";
    private static final Logger LOG = LoggerFactory.getLogger(CampaignConfirmation.class);
    private final JdbcTemplate db;
    private final TransactionTemplate stockTx;
    private final TradeMessages messages;
    private final CampaignRuntime runtime;
    private final CampaignReservations reservations;
    private final CampaignQueueTasks tasks;
    private final CampaignDbBudget budget;
    private final MeterRegistry meters;
    private final int perActivity;
    private final long waitMs;
    private final ConcurrentHashMap<Long,ActivityPermit> processing = new ConcurrentHashMap<>();

    private static final class ActivityPermit {
        final Semaphore semaphore;
        int references;

        ActivityPermit(int permits) { semaphore = new Semaphore(permits,true); }
    }

    CampaignConfirmation(JdbcTemplate db,TransactionTemplate tx,TradeMessages messages,CampaignRuntime runtime,
                         CampaignReservations reservations,CampaignQueueTasks tasks,CampaignDbBudget budget,
                         MeterRegistry meters,@Value("${AI_CAMPAIGN_CONFIRM_PER_ACTIVITY:1}") int perActivity,
                         @Value("${AI_CAMPAIGN_CONFIRM_WAIT_MS:200}") long waitMs) {
        if (perActivity < 1 || perActivity > 3 || waitMs < 0 || waitMs > 1000) {
            throw new IllegalArgumentException("Invalid Campaign confirmation concurrency");
        }
        this.db=db;
        this.stockTx=new TransactionTemplate(tx.getTransactionManager());
        this.stockTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
        this.messages=messages;
        this.runtime=runtime;
        this.reservations=reservations;
        this.tasks=tasks;
        this.budget=budget;
        this.meters=meters;
        this.perActivity=perActivity;
        this.waitMs=waitMs;
    }

    @Bean(destroyMethod="close")
    PushConsumer campaignConfirmationConsumer() throws ClientException {
        return messages.listen(GROUP,CAMPAIGN_CONFIRM,CampaignConfirm.class,this::withBudget,this::confirm,
                message -> {
                    meters.counter("ai.campaign.confirm.deliveries").increment();
                    if (message.getDeliveryAttempt()>1) meters.counter("ai.campaign.confirm.redeliveries").increment();
                    long born=message.getBornTimestamp();
                    long elapsed=System.currentTimeMillis()-born;
                    if (born>0 && elapsed>=0) {
                        meters.timer("ai.campaign.confirm.delivery.age").record(elapsed,TimeUnit.MILLISECONDS);
                    }
                });
    }

    void withBudget(CampaignConfirm event,Runnable work) {
        meters.counter("ai.campaign.confirm.attempts").increment();
        long campaign=id(event.campaignId());
        var permit=processing.compute(campaign,(key,current) -> {
            var entry=current==null ? new ActivityPermit(perActivity) : current;
            entry.references++;
            return entry;
        });
        boolean acquired=false;
        var wait=Timer.start(meters);
        try {
            try {
                acquired=permit.semaphore.tryAcquire(waitMs,TimeUnit.MILLISECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new RejectedExecutionException(interrupted);
            } finally {
                wait.stop(meters.timer("ai.campaign.confirm.wait"));
            }
            if (!acquired) {
                meters.counter("ai.campaign.confirm.busy").increment();
                throw new RejectedExecutionException("Campaign confirmation concurrency exhausted");
            }
            budget.runWithPermit(CampaignDbBudget.Work.CONFIRM,() -> {
                // Includes consumeOnce, deduplication, transaction completion and commit callbacks.
                meters.timer("ai.campaign.confirm.transaction").record(work);
                return null;
            });
        } catch (CampaignPressure.QueueCountMismatch mismatch) {
            // The failed consumer transaction has rolled back. Keep the message eligible for retry.
            try {
                tasks.repairQueueCount(campaign,id(event.epoch()));
            } catch (RuntimeException deferred) {
                mismatch.addSuppressed(deferred);
            }
            throw mismatch;
        } finally {
            if (acquired) permit.semaphore.release();
            processing.computeIfPresent(campaign,(key,current) -> --current.references==0 ? null : current);
        }
    }

    private record Intent(long purchase,long campaign,long user,long epoch,String state,LocalDateTime acceptedAt,
                          LocalDateTime confirmBy,LocalDateTime createBy,Integer bucket) {}
    private record Purchase(long user,long reservation,long product,String snapshot,String mode,String type) {}

    void confirm(CampaignConfirm event,String trace) {
        long campaign=id(event.campaignId()),reservation=id(event.reservationId());
        var route=runtime.share(campaign);
        var intent=db.query("""
                SELECT purchase_no,campaign_id,user_id,epoch,state,accepted_at,confirm_by,create_by,queue_bucket
                  FROM campaign_intent WHERE reservation_id=? AND campaign_id=? FOR UPDATE
                """,(r,i) -> new Intent(r.getLong(1),r.getLong(2),r.getLong(3),r.getLong(4),r.getString(5),
                r.getObject(6,LocalDateTime.class),r.getObject(7,LocalDateTime.class),r.getObject(8,LocalDateTime.class),r.getObject(9,Integer.class)),
                reservation,campaign).stream().findFirst().orElseThrow(() -> mismatch(event));
        if (intent.purchase()!=id(event.purchaseNo()) || intent.epoch()!=id(event.epoch())) throw mismatch(event);
        if (!"QUEUED".equals(intent.state())) return;
        if (route.mode()!=CampaignRuntime.Mode.REDIS_MQ || route.epoch()!=intent.epoch()
                || "REBUILDING".equals(route.state()) || "PREPARING".equals(route.state())) {
            throw new RejectedExecutionException("Campaign confirmation is fenced by runtime");
        }
        var now=db.queryForObject("SELECT UTC_TIMESTAMP(3)",LocalDateTime.class);
        if (!now.isBefore(intent.confirmBy())) {
            tasks.reject(route,reservation,"QUEUE_EXPIRED");
            return;
        }
        var snapshot=readSnapshot(event,intent,reservation);
        var timer=Timer.start(meters);
        try {
            stockTx.executeWithoutResult(status -> reservations.confirm(snapshot,intent.user(),intent.purchase(),reservation,
                    intent.acceptedAt(),intent.confirmBy(),intent.createBy()));
        } catch (CampaignReservations.Refused refused) {
            String reason=refused.getReason();
            tasks.reject(route,reservation,reason);
            meters.counter("ai.campaign.confirm.rejected","reason",reason).increment();
            if ("CAMPAIGN_SOLD_OUT".equals(reason)) {
                LOG.error("Redis hold exceeds MySQL stock campaign={} reservation={}",campaign,reservation);
            }
            return;
        } finally {
            timer.stop(meters.timer("ai.campaign.confirm.stock"));
        }
        requireOne(db.update("""
                UPDATE campaign_intent SET state='CONFIRMED',next_check_at=NULL
                 WHERE reservation_id=? AND state='QUEUED'
                """,reservation));
        tasks.append(route,reservation,"CONFIRMED");
        messages.events().append(CREATE,event.purchaseNo(),trace,new Create(event.purchaseNo(),Long.toString(intent.user()),
                "SECKILL",snapshot,event.reservationId(),intent.createBy().toInstant(ZoneOffset.UTC)),null);
        runtime.releaseQueueSlot(route,reservation,intent.bucket());
        TransactionSynchronizationManager.registerSynchronization(
                new TransactionSynchronization() {
                    private long beforeCommit;
                    @Override public void beforeCompletion() { beforeCommit=System.nanoTime(); }
                    @Override public void afterCommit() {
                        meters.timer("ai.campaign.confirm.commit").record(System.nanoTime()-beforeCommit,TimeUnit.NANOSECONDS);
                        meters.counter("ai.campaign.confirm.committed").increment();
                    }
                });
    }

    private Snapshot readSnapshot(CampaignConfirm event,Intent intent,long reservation) {
        var purchase=db.query("""
                SELECT user_id,reservation_id,package_id,snapshot,admission_mode,order_type
                  FROM purchase_request WHERE purchase_no=?
                """,(r,i) -> new Purchase(r.getLong(1),r.getLong(2),r.getLong(3),r.getString(4),r.getString(5),r.getString(6)),
                intent.purchase()).stream().findFirst().orElseThrow(() -> mismatch(event));
        if (purchase.user()!=intent.user() || purchase.reservation()!=reservation
                || !"REDIS_MQ".equals(purchase.mode()) || !"SECKILL".equals(purchase.type())) throw mismatch(event);
        try {
            var snapshot=messages.json().readValue(purchase.snapshot(),Snapshot.class);
            if (snapshot==null || id(snapshot.packageId())!=purchase.product()
                    || !event.campaignId().equals(snapshot.campaignId())) throw mismatch(event);
            return snapshot;
        } catch (JsonProcessingException invalid) {
            throw mismatch(event);
        }
    }

    private IllegalStateException mismatch(CampaignConfirm event) {
        LOG.error("Campaign confirmation does not match durable purchase campaign={} purchase={} reservation={} epoch={}",
                event.campaignId(),event.purchaseNo(),event.reservationId(),event.epoch());
        return new IllegalStateException("Campaign confirmation does not match durable purchase");
    }
}
