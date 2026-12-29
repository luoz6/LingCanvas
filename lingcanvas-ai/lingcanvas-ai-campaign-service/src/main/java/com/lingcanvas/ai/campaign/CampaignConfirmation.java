package com.lingcanvas.ai.campaign;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.lingcanvas.ai.outbox.LocalEvents;
import com.lingcanvas.ai.trade.TradeMessages;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.rocketmq.client.apis.ClientException;
import org.apache.rocketmq.client.apis.consumer.FilterExpression;
import org.apache.rocketmq.client.apis.consumer.SimpleConsumer;
import org.apache.rocketmq.client.apis.message.MessageView;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.retry.support.RetryTemplate;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import static com.lingcanvas.ai.campaign.CampaignReservations.requireOne;
import static com.lingcanvas.ai.trade.Trade.*;

@Configuration(proxyBeanMethods=false)
class CampaignConfirmation {
    static final String GROUP = "campaign-confirm";
    private static final int BATCH_PULL_SIZE = 32;
    private static final Logger LOG = LoggerFactory.getLogger(CampaignConfirmation.class);
    private static final RetryTemplate LOCK_RETRY = RetryTemplate.builder().maxAttempts(3)
            .uniformRandomBackoff(15, 60).retryOn(PessimisticLockingFailureException.class).build();

    private final JdbcTemplate db;
    private final TransactionTemplate outerTx;
    private final TransactionTemplate stockTx;
    private final TradeMessages messages;
    private final CampaignRuntime runtime;
    private final CampaignReservations reservations;
    private final CampaignQueueTasks tasks;
    private final CampaignDbBudget budget;
    private final MeterRegistry meters;
    private final int perActivity;
    private final long waitMs;
    private final ConfirmationHook hook;
    private final ConcurrentHashMap<Long,ActivityPermit> processing = new ConcurrentHashMap<>();

    interface ConfirmationHook {
        ConfirmationHook NOOP = new ConfirmationHook() {};

        default void beforeCommit(long campaign, List<String> eventIds, List<Long> reservationIds) {}
        default void afterCommitBeforeAck(long campaign, List<String> eventIds, List<Long> reservationIds) {}
        default void afterAck(long campaign, String eventId, int ackedCount, int totalCount) {}
    }

    interface MessageChannel extends AutoCloseable {
        List<MessageView> receive(int maxMessageNum, Duration invisibleDuration) throws ClientException;
        CompletableFuture<Void> ackAsync(MessageView view);
        @Override void close() throws IOException;
    }

    private static final class ActivityPermit {
        final Semaphore semaphore;
        int references;

        ActivityPermit(int permits) { semaphore = new Semaphore(permits,true); }
    }

    private static final class FallbackToSingle extends RuntimeException {
        FallbackToSingle() { super(null, null, false, false); }
    }

    @Autowired
    CampaignConfirmation(JdbcTemplate db,TransactionTemplate tx,TradeMessages messages,CampaignRuntime runtime,
                         CampaignReservations reservations,CampaignQueueTasks tasks,CampaignDbBudget budget,
                         MeterRegistry meters,@Value("${AI_CAMPAIGN_CONFIRM_PER_ACTIVITY:1}") int perActivity,
                         @Value("${AI_CAMPAIGN_CONFIRM_WAIT_MS:200}") long waitMs) {
        this(db,tx,messages,runtime,reservations,tasks,budget,meters,perActivity,waitMs,ConfirmationHook.NOOP);
    }

    CampaignConfirmation(JdbcTemplate db,TransactionTemplate tx,TradeMessages messages,CampaignRuntime runtime,
                         CampaignReservations reservations,CampaignQueueTasks tasks,CampaignDbBudget budget,
                         MeterRegistry meters,int perActivity,long waitMs,ConfirmationHook hook) {
        if (perActivity < 1 || perActivity > 6 || waitMs < 0 || waitMs > 1000) {
            throw new IllegalArgumentException("Invalid Campaign confirmation concurrency");
        }
        this.db=db;
        this.outerTx=new TransactionTemplate(tx.getTransactionManager());
        this.outerTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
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
        this.hook=hook == null ? ConfirmationHook.NOOP : hook;
    }

    @Bean(destroyMethod="close")
    AutoCloseable campaignConfirmationConsumer() throws ClientException {
        SimpleConsumer consumer = messages.transport().simpleSubscribe(
                GROUP, Map.of(CAMPAIGN_CONFIRM, FilterExpression.SUB_ALL), Duration.ofSeconds(10));
        MessageChannel channel = new MessageChannel() {
            @Override public List<MessageView> receive(int max, Duration invisible) throws ClientException {
                return consumer.receive(max, invisible);
            }
            @Override public CompletableFuture<Void> ackAsync(MessageView view) {
                return consumer.ackAsync(view);
            }
            @Override public void close() throws IOException {
                consumer.close();
            }
        };
        return startRunner(channel, Math.max(2, perActivity));
    }

    AutoCloseable startRunner(MessageChannel channel, int workers) {
        AtomicInteger seq = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(workers, r -> {
            Thread t = new Thread(r, "campaign-confirm-batch-" + seq.getAndIncrement());
            t.setDaemon(true);
            return t;
        });
        var runner = new BatchRunner(channel, pool);
        for (int i = 0; i < workers; i++) pool.execute(runner);
        return runner;
    }

    private record BatchMessage(MessageView view, String eventId, String traceId, CampaignConfirm event, long receivedNanos) {}

    private final class BatchRunner implements Runnable, AutoCloseable {
        private final MessageChannel consumer;
        private final ExecutorService pool;
        private volatile boolean closed;

        BatchRunner(MessageChannel consumer, ExecutorService pool) {
            this.consumer = consumer;
            this.pool = pool;
        }

        @Override
        public void run() {
            while (!closed) {
                List<MessageView> views;
                try {
                    views = consumer.receive(BATCH_PULL_SIZE, Duration.ofSeconds(15));
                } catch (ClientException failure) {
                    if (!closed) {
                        LOG.warn("Campaign confirm receive error ({})", failure.getClass().getSimpleName());
                        sleepQuietly(200);
                    }
                    continue;
                } catch (RuntimeException failure) {
                    if (!closed) {
                        LOG.warn("Campaign confirm receive unexpected error", failure);
                        sleepQuietly(200);
                    }
                    continue;
                }
                if (views == null || views.isEmpty()) continue;
                long receivedNanos = System.nanoTime();
                meters.summary("ai.campaign.confirm.pull.size").record(views.size());

                var byCampaign = new LinkedHashMap<Long, List<BatchMessage>>();
                for (MessageView view : views) {
                    meters.counter("ai.campaign.confirm.deliveries").increment();
                    if (view.getDeliveryAttempt() > 1) meters.counter("ai.campaign.confirm.redeliveries").increment();
                    long born = view.getBornTimestamp();
                    long elapsed = System.currentTimeMillis() - born;
                    if (born > 0 && elapsed >= 0) {
                        meters.timer("ai.campaign.confirm.delivery.age").record(elapsed, TimeUnit.MILLISECONDS);
                    }
                    try {
                        var parsed = messages.parse(CAMPAIGN_CONFIRM, CampaignConfirm.class, view);
                        long campaign = id(parsed.payload().campaignId());
                        byCampaign.computeIfAbsent(campaign, k -> new ArrayList<>())
                                .add(new BatchMessage(view, parsed.eventId(), parsed.traceId(), parsed.payload(), receivedNanos));
                    } catch (IOException | IllegalArgumentException invalid) {
                        LOG.error("Rejected trade event topic={} message={} type={}", CAMPAIGN_CONFIRM,
                                view.getMessageId(), invalid.getClass().getSimpleName());
                    }
                }
                for (var entry : byCampaign.entrySet()) {
                    if (closed) break;
                    processCampaignGroup(entry.getKey(), entry.getValue());
                }
            }
        }

        private void processCampaignGroup(long campaign, List<BatchMessage> group) {
            meters.summary("ai.campaign.confirm.group.size", "delivery", deliveryKind(group)).record(group.size());
            if (group.size() == 1) {
                processSingleMessage(group.get(0));
                return;
            }
            try {
                withActivityBudget(campaign, group.get(0).event(), () ->
                        LOCK_RETRY.execute(ctx -> {
                            meters.counter("ai.campaign.confirm.tx.attempts",
                                    "path", "batch", "retry", Boolean.toString(ctx.getRetryCount() > 0)).increment();
                            meters.summary("ai.campaign.confirm.subbatch.size", "path", "batch").record(group.size());
                            try {
                                outerTx.executeWithoutResult(status -> confirmBatch(campaign, group));
                                meters.counter("ai.campaign.confirm.tx.outcome", "path", "batch", "outcome", "committed").increment();
                                return null;
                            } catch (PessimisticLockingFailureException lockConflict) {
                                meters.counter("ai.campaign.confirm.tx.outcome", "path", "batch", "outcome", "rolled_back").increment();
                                meters.counter("ai.campaign.confirm.rollback.impact", "path", "batch", "cause", "lock_conflict").increment(group.size());
                                throw lockConflict;
                            } catch (FallbackToSingle fallback) {
                                meters.counter("ai.campaign.confirm.tx.outcome", "path", "batch", "outcome", "fallback_single").increment();
                                meters.counter("ai.campaign.confirm.rollback.impact", "path", "batch", "cause", "fallback_single").increment(group.size());
                                meters.counter("ai.campaign.confirm.split", "reason", "fallback_single", "depth", "1").increment();
                                throw fallback;
                            } catch (RejectedExecutionException fenced) {
                                meters.counter("ai.campaign.confirm.tx.outcome", "path", "batch", "outcome", "fenced_busy").increment();
                                meters.counter("ai.campaign.confirm.rollback.impact", "path", "batch", "cause", "fenced").increment(group.size());
                                throw fenced;
                            } catch (RuntimeException failure) {
                                meters.counter("ai.campaign.confirm.tx.outcome", "path", "batch", "outcome", "error").increment();
                                meters.counter("ai.campaign.confirm.rollback.impact", "path", "batch", "cause", "error").increment(group.size());
                                throw failure;
                            }
                        }));
                var eventIds = group.stream().map(BatchMessage::eventId).toList();
                var resIds = group.stream().map(m -> id(m.event().reservationId())).toList();
                hook.afterCommitBeforeAck(campaign, eventIds, resIds);
                int acked = 0;
                for (var item : group) {
                    ackAsync(item, "batch");
                    acked++;
                    hook.afterAck(campaign, item.eventId(), acked, group.size());
                }
            } catch (FallbackToSingle fallback) {
                for (var item : group) processSingleMessage(item);
            } catch (RejectedExecutionException busy) {
                // Leave unacked so RocketMQ redelivers after invisible duration.
            } catch (Exception failure) {
                LOG.error("Batch confirmation failed campaign={} size={}", campaign, group.size(), failure);
            }
        }

        private void processSingleMessage(BatchMessage item) {
            long campaign = id(item.event().campaignId());
            try {
                LOCK_RETRY.execute(ctx -> {
                    meters.counter("ai.campaign.confirm.tx.attempts",
                            "path", "single", "retry", Boolean.toString(ctx.getRetryCount() > 0)).increment();
                    meters.summary("ai.campaign.confirm.subbatch.size", "path", "single").record(1);
                    try {
                        withBudget(item.event(), () ->
                                messages.events().consumeOnce(GROUP, item.eventId(),
                                        () -> confirm(item.event(), item.traceId(), item.eventId())));
                        meters.counter("ai.campaign.confirm.tx.outcome", "path", "single", "outcome", "committed").increment();
                        return null;
                    } catch (PessimisticLockingFailureException lockConflict) {
                        meters.counter("ai.campaign.confirm.tx.outcome", "path", "single", "outcome", "rolled_back").increment();
                        meters.counter("ai.campaign.confirm.rollback.impact", "path", "single", "cause", "lock_conflict").increment();
                        throw lockConflict;
                    } catch (RejectedExecutionException fenced) {
                        meters.counter("ai.campaign.confirm.tx.outcome", "path", "single", "outcome", "fenced_busy").increment();
                        meters.counter("ai.campaign.confirm.rollback.impact", "path", "single", "cause", "fenced").increment();
                        throw fenced;
                    } catch (RuntimeException failure) {
                        meters.counter("ai.campaign.confirm.tx.outcome", "path", "single", "outcome", "error").increment();
                        meters.counter("ai.campaign.confirm.rollback.impact", "path", "single", "cause", "error").increment();
                        throw failure;
                    }
                });
                hook.afterCommitBeforeAck(campaign, List.of(item.eventId()), List.of(id(item.event().reservationId())));
                ackAsync(item, "single");
                hook.afterAck(campaign, item.eventId(), 1, 1);
            } catch (RejectedExecutionException busy) {
                // Redeliver later.
            } catch (Exception failure) {
                LOG.error("Single confirmation failed message={}", item.view().getMessageId(), failure);
            }
        }

        private String deliveryKind(List<BatchMessage> group) {
            boolean hasFirst = false;
            boolean hasRetry = false;
            for (var item : group) {
                if (item.view().getDeliveryAttempt() > 1) hasRetry = true;
                else hasFirst = true;
            }
            if (hasFirst && hasRetry) return "mixed";
            return hasRetry ? "retry" : "first";
        }

        private void ackAsync(BatchMessage item, String path) {
            MessageView view = item.view();
            consumer.ackAsync(view).whenComplete((ignored, err) -> {
                if (err != null) {
                    meters.counter("ai.campaign.confirm.ack", "outcome", "error").increment();
                    if (!closed) {
                        LOG.warn("Ack failed for confirm message={} ({})", view.getMessageId(), err.getClass().getSimpleName());
                    }
                } else {
                    meters.counter("ai.campaign.confirm.ack", "outcome", "ok").increment();
                    long elapsed = System.nanoTime() - item.receivedNanos();
                    if (elapsed >= 0) {
                        meters.timer("ai.campaign.confirm.receive.to.ack", "path", path)
                                .record(elapsed, TimeUnit.NANOSECONDS);
                    }
                }
            });
        }

        private void sleepQuietly(long ms) {
            try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }

        @Override
        public void close() throws IOException {
            closed = true;
            pool.shutdownNow();
            consumer.close();
        }
    }

    void withBudget(CampaignConfirm event, Runnable work) {
        withActivityBudget(id(event.campaignId()), event, work);
    }

    private void withActivityBudget(long campaign, CampaignConfirm sampleEvent, Runnable work) {
        meters.counter("ai.campaign.confirm.attempts").increment();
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
                tasks.repairQueueCount(campaign,id(sampleEvent.epoch()));
            } catch (RuntimeException deferred) {
                mismatch.addSuppressed(deferred);
            }
            throw mismatch;
        } finally {
            if (acquired) permit.semaphore.release();
            processing.computeIfPresent(campaign,(key,current) -> --current.references==0 ? null : current);
        }
    }

    private record Intent(long reservation,long purchase,long campaign,long user,long epoch,String state,LocalDateTime acceptedAt,
                          LocalDateTime confirmBy,LocalDateTime createBy,Integer bucket) {}
    private record Purchase(long purchaseNo,long user,long reservation,long product,String snapshot,String mode,String type) {}
    private record ReadyItem(BatchMessage message, Intent intent, Snapshot snapshot) {}

    /**
     * Micro-batch confirmation for multiple intents of the same campaign in ONE MySQL transaction
     * and ONE `UPDATE campaign SET available = available - M` hotspot write.
     * Any edge case (stock < M, duplicate user, mixed package versions, or expiry mid-lock)
     * throws FallbackToSingle to roll back cleanly and process individually.
     */
    private void confirmBatch(long campaign, List<BatchMessage> group) {
        // 1. Deduplicate identical eventIds within the same pull batch.
        var uniqueByEvent = new LinkedHashMap<String, BatchMessage>(group.size() * 2);
        for (var item : group) uniqueByEvent.putIfAbsent(item.eventId(), item);
        var uniqueList = new ArrayList<>(uniqueByEvent.values());

        // 2. Check and record consumed_event in batch.
        String evPlaceholders = String.join(",", Collections.nCopies(uniqueList.size(), "?"));
        var evArgs = new ArrayList<Object>(uniqueList.size() + 1);
        evArgs.add(GROUP);
        for (var item : uniqueList) evArgs.add(item.eventId());
        var alreadyConsumed = new HashSet<>(db.queryForList(
                "SELECT event_id FROM consumed_event WHERE consumer_group=? AND event_id IN (" + evPlaceholders + ")",
                String.class, evArgs.toArray()));
        var fresh = new ArrayList<BatchMessage>(uniqueList.size());
        var insertConsumed = new ArrayList<Object[]>(uniqueList.size());
        for (var item : uniqueList) {
            if (!alreadyConsumed.contains(item.eventId())) {
                fresh.add(item);
                insertConsumed.add(new Object[]{GROUP, item.eventId()});
            }
        }
        if (fresh.isEmpty()) return;
        int[] consumedInserted = db.batchUpdate(
                "INSERT IGNORE INTO consumed_event(consumer_group,event_id) VALUES (?,?)", insertConsumed);
        var active = new ArrayList<BatchMessage>(fresh.size());
        for (int i = 0; i < fresh.size(); i++) {
            if (consumedInserted[i] == 1) active.add(fresh.get(i));
        }
        if (active.isEmpty()) return;

        // 3. Lock campaign_runtime ONCE in share mode.
        var route = runtime.share(campaign);
        if (route.mode() != CampaignRuntime.Mode.REDIS_MQ
                || "REBUILDING".equals(route.state()) || "PREPARING".equals(route.state())) {
            throw new RejectedExecutionException("Campaign confirmation is fenced by runtime");
        }

        // 4. Lock all campaign_intent rows in deterministic reservation_id order.
        var resIds = active.stream().map(m -> id(m.event().reservationId())).distinct().sorted().toList();
        String resPlaceholders = String.join(",", Collections.nCopies(resIds.size(), "?"));
        var intentArgs = new ArrayList<Object>(resIds.size() + 1);
        intentArgs.add(campaign);
        intentArgs.addAll(resIds);
        var intents = new HashMap<Long, Intent>(resIds.size() * 2);
        db.query("""
                SELECT reservation_id,purchase_no,campaign_id,user_id,epoch,state,accepted_at,confirm_by,create_by,queue_bucket
                  FROM campaign_intent WHERE campaign_id=? AND reservation_id IN (""" + resPlaceholders + ") ORDER BY reservation_id FOR UPDATE",
                r -> {
                    var intent = new Intent(r.getLong(1), r.getLong(2), r.getLong(3), r.getLong(4), r.getLong(5),
                            r.getString(6), r.getObject(7, LocalDateTime.class), r.getObject(8, LocalDateTime.class),
                            r.getObject(9, LocalDateTime.class), r.getObject(10, Integer.class));
                    intents.put(intent.reservation(), intent);
                }, intentArgs.toArray());

        var now = db.queryForObject("SELECT UTC_TIMESTAMP(3)", LocalDateTime.class);

        // 5. Batch-read purchase_request rows.
        var purchaseIds = active.stream().map(m -> id(m.event().purchaseNo())).distinct().toList();
        String purPlaceholders = String.join(",", Collections.nCopies(purchaseIds.size(), "?"));
        var purchases = new HashMap<Long, Purchase>(purchaseIds.size() * 2);
        db.query("""
                SELECT purchase_no,user_id,reservation_id,package_id,snapshot,admission_mode,order_type
                  FROM purchase_request WHERE purchase_no IN (""" + purPlaceholders + ")",
                r -> {
                    var p = new Purchase(r.getLong(1), r.getLong(2), r.getLong(3), r.getLong(4),
                            r.getString(5), r.getString(6), r.getString(7));
                    purchases.put(p.purchaseNo(), p);
                }, purchaseIds.toArray());

        // 6. Validate and partition into ready vs expired vs skipped.
        var ready = new ArrayList<ReadyItem>(active.size());
        var expired = new ArrayList<Intent>();
        var seenUsers = new HashSet<Long>();
        Long commonPkgId = null;
        Long commonPkgVer = null;
        Long commonPrice = null;
        Long commonCredits = null;
        LocalDateTime minAcceptedAt = null;
        LocalDateTime maxAcceptedAt = null;
        LocalDateTime minConfirmBy = null;

        for (var msg : active) {
            long reservation = id(msg.event().reservationId());
            var intent = intents.get(reservation);
            if (intent == null || intent.purchase() != id(msg.event().purchaseNo())
                    || intent.epoch() != id(msg.event().epoch())) {
                throw new FallbackToSingle();
            }
            if (!"QUEUED".equals(intent.state())) continue;
            if (route.epoch() != intent.epoch()) {
                throw new RejectedExecutionException("Campaign confirmation is fenced by runtime");
            }
            if (!now.isBefore(intent.confirmBy())) {
                expired.add(intent);
                continue;
            }
            if (!seenUsers.add(intent.user())) {
                // Same user twice in one batch -> handle via single-item path for exact refusal codes.
                throw new FallbackToSingle();
            }
            var purchase = purchases.get(intent.purchase());
            if (purchase == null || purchase.user() != intent.user() || purchase.reservation() != reservation
                    || !"REDIS_MQ".equals(purchase.mode()) || !"SECKILL".equals(purchase.type())) {
                throw new FallbackToSingle();
            }
            Snapshot snapshot;
            try {
                snapshot = messages.json().readValue(purchase.snapshot(), Snapshot.class);
            } catch (JsonProcessingException invalid) {
                throw new FallbackToSingle();
            }
            if (snapshot == null || id(snapshot.packageId()) != purchase.product()
                    || !msg.event().campaignId().equals(snapshot.campaignId())) {
                throw new FallbackToSingle();
            }
            long pkgId = id(snapshot.packageId());
            if (commonPkgId == null) {
                commonPkgId = pkgId;
                commonPkgVer = snapshot.packageVersion();
                commonPrice = snapshot.amountFen();
                commonCredits = snapshot.credits();
                minAcceptedAt = intent.acceptedAt();
                maxAcceptedAt = intent.acceptedAt();
                minConfirmBy = intent.confirmBy();
            } else {
                if (commonPkgId != pkgId || commonPkgVer != snapshot.packageVersion()
                        || commonPrice != snapshot.amountFen() || commonCredits != snapshot.credits()) {
                    throw new FallbackToSingle();
                }
                if (intent.acceptedAt().isBefore(minAcceptedAt)) minAcceptedAt = intent.acceptedAt();
                if (intent.acceptedAt().isAfter(maxAcceptedAt)) maxAcceptedAt = intent.acceptedAt();
                if (intent.confirmBy().isBefore(minConfirmBy)) minConfirmBy = intent.confirmBy();
            }
            ready.add(new ReadyItem(msg, intent, snapshot));
        }

        // Reject expired items cleanly.
        for (var exp : expired) {
            tasks.reject(route, exp.reservation(), "QUEUE_EXPIRED");
        }
        if (ready.isEmpty()) return;

        // Sort ready items by user_id to enforce strict lock ordering on campaign_user_quota.
        ready.sort(Comparator.comparingLong(item -> item.intent().user()));

        // 7. Verify credit_package ONCE.
        record Product(String status, long version, long credits) {}
        var packageRows = db.query("SELECT status,version,credits FROM credit_package WHERE package_id=? FOR SHARE",
                (r, i) -> new Product(r.getString(1), r.getLong(2), r.getLong(3)), commonPkgId);
        if (packageRows.isEmpty() || !"ACTIVE".equals(packageRows.get(0).status())
                || packageRows.get(0).version() != commonPkgVer || packageRows.get(0).credits() != commonCredits) {
            throw new FallbackToSingle();
        }

        // 8. Batch claim user quotas in sorted user_id order.
        var stockTimer = Timer.start(meters);
        try {
            var quotaInsert = new ArrayList<Object[]>(ready.size());
            var userIds = new ArrayList<Long>(ready.size());
            for (var item : ready) {
                quotaInsert.add(new Object[]{campaign, item.intent().user(), item.intent().reservation()});
                userIds.add(item.intent().user());
            }
            db.batchUpdate("""
                    INSERT INTO campaign_user_quota(campaign_id,user_id,reservation_id,status)
                    VALUES (?,?,?,'RESERVED') ON DUPLICATE KEY UPDATE version=version
                    """, quotaInsert);
            String userPlaceholders = String.join(",", Collections.nCopies(userIds.size(), "?"));
            var quotaArgs = new ArrayList<Object>(userIds.size() + 1);
            quotaArgs.add(campaign);
            quotaArgs.addAll(userIds);
            record Quota(long user, long reservation, String status) {}
            var quotaMap = new HashMap<Long, Quota>(userIds.size() * 2);
            db.query("""
                    SELECT user_id,reservation_id,status FROM campaign_user_quota
                     WHERE campaign_id=? AND user_id IN (""" + userPlaceholders + ") ORDER BY user_id FOR UPDATE",
                    r -> { quotaMap.put(r.getLong(1), new Quota(r.getLong(1), r.getLong(2), r.getString(3))); },
                    quotaArgs.toArray());
            var rebuyUpdates = new ArrayList<Object[]>();
            for (var item : ready) {
                var q = quotaMap.get(item.intent().user());
                if (q == null) throw new FallbackToSingle();
                if (q.reservation() != item.intent().reservation()) {
                    if (!"RELEASED".equals(q.status())) throw new FallbackToSingle();
                    rebuyUpdates.add(new Object[]{item.intent().reservation(), campaign, item.intent().user(), q.reservation()});
                }
            }
            if (!rebuyUpdates.isEmpty()) {
                int[] rebuyChanged = db.batchUpdate("""
                        UPDATE campaign_user_quota SET reservation_id=?,status='RESERVED',version=version+1
                         WHERE campaign_id=? AND user_id=? AND reservation_id=? AND status='RELEASED'
                        """, rebuyUpdates);
                for (int c : rebuyChanged) if (c != 1) throw new FallbackToSingle();
            }

            // 9. SINGLE hotspot row update for the entire batch of M orders!
            int count = ready.size();
            int changed = db.update("""
                    UPDATE campaign SET available=available-?
                     WHERE campaign_id=? AND package_id=? AND package_version=? AND price_fen=?
                       AND status='ACTIVE' AND start_at<=? AND end_at>? AND UTC_TIMESTAMP(3)<? AND available>=?
                    """, count, campaign, commonPkgId, commonPkgVer, commonPrice,
                    minAcceptedAt, maxAcceptedAt, minConfirmBy, count);
            if (changed != 1 || Boolean.TRUE.equals(db.queryForObject("SELECT UTC_TIMESTAMP(3)>=?", Boolean.class, minConfirmBy))) {
                throw new FallbackToSingle();
            }

            // 10. Batch-insert campaign_reservation + campaign_stock_flow.
            var batchRes = new ArrayList<CampaignReservations.BatchReservation>(count);
            for (var item : ready) {
                batchRes.add(new CampaignReservations.BatchReservation(
                        item.intent().reservation(), item.intent().purchase(), item.intent().user(), item.intent().createBy()));
            }
            reservations.recordReservationsBatch(campaign, batchRes);
        } finally {
            stockTimer.stop(meters.timer("ai.campaign.confirm.stock"));
        }

        // 11. Batch-update campaign_intent -> CONFIRMED, projection tasks, Outbox CREATE, and queue buckets.
        var intentConfirmArgs = new ArrayList<Object[]>(ready.size());
        var confirmedResIds = new ArrayList<Long>(ready.size());
        var createEvents = new ArrayList<LocalEvents.BatchItem>(ready.size());
        var bucketCounts = new HashMap<Integer, Integer>();
        int unbucketed = 0;
        for (var item : ready) {
            var intent = item.intent();
            intentConfirmArgs.add(new Object[]{intent.reservation()});
            confirmedResIds.add(intent.reservation());
            createEvents.add(new LocalEvents.BatchItem(
                    item.message().event().purchaseNo(),
                    item.message().traceId(),
                    new Create(item.message().event().purchaseNo(), Long.toString(intent.user()), "SECKILL",
                            item.snapshot(), item.message().event().reservationId(),
                            intent.createBy().toInstant(ZoneOffset.UTC)),
                    null));
            if (intent.bucket() == null) unbucketed++;
            else bucketCounts.merge(intent.bucket(), 1, Integer::sum);
        }
        int[] intentUpdated = db.batchUpdate("""
                UPDATE campaign_intent SET state='CONFIRMED',next_check_at=NULL
                 WHERE reservation_id=? AND state='QUEUED'
                """, intentConfirmArgs);
        for (int c : intentUpdated) requireOne(c);

        tasks.appendBatch(route, confirmedResIds, "CONFIRMED");
        messages.events().appendBatch(CREATE, createEvents);
        runtime.releaseQueueSlots(route, confirmedResIds, bucketCounts, unbucketed);

        var activeEventIds = active.stream().map(BatchMessage::eventId).toList();
        hook.beforeCommit(campaign, activeEventIds, List.copyOf(confirmedResIds));

        int committedCount = ready.size();
        var acceptedInstants = ready.stream()
                .map(item -> item.intent().acceptedAt().toInstant(ZoneOffset.UTC))
                .toList();
        TransactionSynchronizationManager.registerSynchronization(
                new TransactionSynchronization() {
                    private long beforeCommit;
                    @Override public void beforeCompletion() { beforeCommit = System.nanoTime(); }
                    @Override public void afterCommit() {
                        meters.timer("ai.campaign.confirm.commit").record(System.nanoTime() - beforeCommit, TimeUnit.NANOSECONDS);
                        meters.counter("ai.campaign.confirm.committed").increment(committedCount);
                        Instant nowUtc = Instant.now();
                        var waitTimer = meters.timer("ai.campaign.confirm.order.wait", "path", "batch");
                        for (Instant accepted : acceptedInstants) {
                            long waitMillis = Math.max(0L, Duration.between(accepted, nowUtc).toMillis());
                            waitTimer.record(waitMillis, TimeUnit.MILLISECONDS);
                        }
                    }
                });
    }

    void confirm(CampaignConfirm event,String trace) {
        confirm(event, trace, event.purchaseNo());
    }

    private void confirm(CampaignConfirm event,String trace,String eventId) {
        long campaign=id(event.campaignId()),reservation=id(event.reservationId());
        var route=runtime.share(campaign);
        var intent=db.query("""
                SELECT reservation_id,purchase_no,campaign_id,user_id,epoch,state,accepted_at,confirm_by,create_by,queue_bucket
                  FROM campaign_intent WHERE reservation_id=? AND campaign_id=? FOR UPDATE
                """,(r,i) -> new Intent(r.getLong(1),r.getLong(2),r.getLong(3),r.getLong(4),r.getLong(5),r.getString(6),
                r.getObject(7,LocalDateTime.class),r.getObject(8,LocalDateTime.class),r.getObject(9,LocalDateTime.class),r.getObject(10,Integer.class)),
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
        tasks.appendNoLookup(route,reservation,"CONFIRMED");
        messages.events().append(CREATE,event.purchaseNo(),trace,new Create(event.purchaseNo(),Long.toString(intent.user()),
                "SECKILL",snapshot,event.reservationId(),intent.createBy().toInstant(ZoneOffset.UTC)),null);
        runtime.releaseQueueSlot(route,reservation,intent.bucket());
        hook.beforeCommit(campaign, List.of(eventId), List.of(reservation));
        Instant acceptedInstant = intent.acceptedAt().toInstant(ZoneOffset.UTC);
        TransactionSynchronizationManager.registerSynchronization(
                new TransactionSynchronization() {
                    private long beforeCommit;
                    @Override public void beforeCompletion() { beforeCommit=System.nanoTime(); }
                    @Override public void afterCommit() {
                        meters.timer("ai.campaign.confirm.commit").record(System.nanoTime()-beforeCommit,TimeUnit.NANOSECONDS);
                        meters.counter("ai.campaign.confirm.committed").increment();
                        long waitMillis = Math.max(0L, Duration.between(acceptedInstant, Instant.now()).toMillis());
                        meters.timer("ai.campaign.confirm.order.wait", "path", "single")
                                .record(waitMillis, TimeUnit.MILLISECONDS);
                    }
                });
    }

    private Snapshot readSnapshot(CampaignConfirm event,Intent intent,long reservation) {
        var purchase=db.query("""
                SELECT purchase_no,user_id,reservation_id,package_id,snapshot,admission_mode,order_type
                  FROM purchase_request WHERE purchase_no=?
                """,(r,i) -> new Purchase(r.getLong(1),r.getLong(2),r.getLong(3),r.getLong(4),r.getString(5),r.getString(6),r.getString(7)),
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
