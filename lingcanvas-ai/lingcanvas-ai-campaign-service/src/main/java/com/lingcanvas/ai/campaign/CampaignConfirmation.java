package com.lingcanvas.ai.campaign;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.lingcanvas.ai.outbox.LocalEvents;
import com.lingcanvas.ai.trade.TradeMessages;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.io.IOException;
import java.nio.ByteBuffer;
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
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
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
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import static com.lingcanvas.ai.campaign.CampaignReservations.requireOne;
import static com.lingcanvas.ai.campaign.ConfirmationFailureClassifier.*;
import static com.lingcanvas.ai.trade.Trade.*;

@Configuration(proxyBeanMethods=false)
class CampaignConfirmation {
    static final String GROUP = "campaign-confirm";
    static final String DELIVERY_SOURCE_PROPERTY = "ai.delivery.source";
    private static final int MAX_LOCK_ATTEMPTS = 3;
    private static final int SHARED_FAULT_STOP_THRESHOLD = 3;
    private static final Logger LOG = LoggerFactory.getLogger(CampaignConfirmation.class);

    record Config(
            int perActivity,
            long waitMs,
            int pullSize,
            int maxBatchSize,
            int retryBatchSize,
            int maxTxAttempts,
            int maxSplitDepth,
            int invisibleSeconds,
            long safetyBufferMs
    ) {
        Config {
            if (perActivity < 1 || perActivity > 6 || waitMs < 0 || waitMs > 1000) {
                throw new IllegalArgumentException("Invalid Campaign confirmation concurrency");
            }
            if (pullSize < 1 || pullSize > 32 || maxBatchSize < 1 || maxBatchSize > 32
                    || retryBatchSize < 1 || retryBatchSize > 8
                    || maxTxAttempts < 3 || maxTxAttempts > 32
                    || maxSplitDepth < 0 || maxSplitDepth > 5
                    || invisibleSeconds < 1 || invisibleSeconds > 60
                    || safetyBufferMs < 0) {
                throw new IllegalArgumentException("Invalid Campaign confirmation batch or budget settings");
            }
        }

        static Config defaults(int perActivity, long waitMs) {
            return new Config(perActivity, waitMs, 32, 32, 4, 12, 5, 15, 2_000L);
        }
    }

    interface ConfirmationHook {
        ConfirmationHook NOOP = new ConfirmationHook() {};

        default void beforeCommit(long campaign, List<String> eventIds, List<Long> reservationIds) {}
        default void afterCommitBeforeAck(long campaign, List<String> eventIds, List<Long> reservationIds) {}
        default void afterAck(long campaign, String eventId, int ackedCount, int totalCount) {}
    }

    interface MessageChannel extends AutoCloseable {
        List<MessageView> receive(int maxMessageNum, Duration invisibleDuration) throws ClientException;
        CompletableFuture<Void> ackAsync(MessageView view);
        default CompletableFuture<Void> changeInvisibleDurationAsync(MessageView view, Duration invisibleDuration) {
            return CompletableFuture.completedFuture(null);
        }
        @Override void close() throws IOException;
    }

    private final JdbcTemplate db;
    private final TransactionTemplate outerTx;
    private final TransactionTemplate stockTx;
    private final TradeMessages messages;
    private final CampaignRuntime runtime;
    private final CampaignReservations reservations;
    private final CampaignQueueTasks tasks;
    private final CampaignDbBudget budget;
    private final MeterRegistry meters;
    private final CampaignConfirmationExceptions exceptions;
    private final Config config;
    private final ConfirmationHook hook;
    private final ConcurrentHashMap<Long, ActivityPermit> processing = new ConcurrentHashMap<>();

    private static final class ActivityPermit {
        final Semaphore semaphore;
        int references;

        ActivityPermit(int permits) { semaphore = new Semaphore(permits, true); }
    }

    @Autowired
    CampaignConfirmation(JdbcTemplate db, TransactionTemplate tx, TradeMessages messages, CampaignRuntime runtime,
                         CampaignReservations reservations, CampaignQueueTasks tasks, CampaignDbBudget budget,
                         MeterRegistry meters, CampaignConfirmationExceptions exceptions,
                         @Value("${AI_CAMPAIGN_CONFIRM_PER_ACTIVITY:1}") int perActivity,
                         @Value("${AI_CAMPAIGN_CONFIRM_WAIT_MS:200}") long waitMs,
                         @Value("${AI_CAMPAIGN_CONFIRM_PULL_SIZE:32}") int pullSize,
                         @Value("${AI_CAMPAIGN_CONFIRM_MAX_BATCH:32}") int maxBatchSize,
                         @Value("${AI_CAMPAIGN_CONFIRM_RETRY_BATCH:4}") int retryBatchSize,
                         @Value("${AI_CAMPAIGN_CONFIRM_MAX_TX_ATTEMPTS:12}") int maxTxAttempts,
                         @Value("${AI_CAMPAIGN_CONFIRM_MAX_SPLIT_DEPTH:5}") int maxSplitDepth,
                         @Value("${AI_CAMPAIGN_CONFIRM_INVISIBLE_SECONDS:15}") int invisibleSeconds) {
        this(db, tx, messages, runtime, reservations, tasks, budget, meters, exceptions,
                new Config(perActivity, waitMs, pullSize, maxBatchSize, retryBatchSize, maxTxAttempts,
                        maxSplitDepth, invisibleSeconds, Math.min(2_000L, invisibleSeconds * 1000L / 3)),
                ConfirmationHook.NOOP, null);
    }

    CampaignConfirmation(JdbcTemplate db, TransactionTemplate tx, TradeMessages messages, CampaignRuntime runtime,
                         CampaignReservations reservations, CampaignQueueTasks tasks, CampaignDbBudget budget,
                         MeterRegistry meters, int perActivity, long waitMs) {
        this(db, tx, messages, runtime, reservations, tasks, budget, meters,
                new CampaignConfirmationExceptions(db, tx, messages.json(), meters, "campaign-ops-quarantine"),
                Config.defaults(perActivity, waitMs), ConfirmationHook.NOOP, null);
    }

    CampaignConfirmation(JdbcTemplate db, TransactionTemplate tx, TradeMessages messages, CampaignRuntime runtime,
                         CampaignReservations reservations, CampaignQueueTasks tasks, CampaignDbBudget budget,
                         MeterRegistry meters, int perActivity, long waitMs, ConfirmationHook hook) {
        this(db, tx, messages, runtime, reservations, tasks, budget, meters,
                new CampaignConfirmationExceptions(db, tx, messages.json(), meters, "campaign-ops-quarantine"),
                Config.defaults(perActivity, waitMs), hook, null);
    }

    CampaignConfirmation(JdbcTemplate db, TransactionTemplate tx, TradeMessages messages, CampaignRuntime runtime,
                         CampaignReservations reservations, CampaignQueueTasks tasks, CampaignDbBudget budget,
                         MeterRegistry meters, CampaignConfirmationExceptions exceptions, Config config,
                         ConfirmationHook hook, TransactionTemplate customOuterTx) {
        this.db = db;
        if (customOuterTx != null) {
            this.outerTx = customOuterTx;
        } else {
            this.outerTx = new TransactionTemplate(tx.getTransactionManager());
            this.outerTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        }
        this.stockTx = new TransactionTemplate(tx.getTransactionManager());
        this.stockTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
        this.messages = messages;
        this.runtime = runtime;
        this.reservations = reservations;
        this.tasks = tasks;
        this.budget = budget;
        this.meters = meters;
        this.exceptions = exceptions;
        this.config = config;
        this.hook = hook == null ? ConfirmationHook.NOOP : hook;
    }

    static int resolveWorkerCount(int configuredThreads, int perActivity) {
        if (configuredThreads < 0 || configuredThreads > 16) {
            throw new IllegalArgumentException("Invalid Campaign confirmation worker thread count: " + configuredThreads);
        }
        int workers = configuredThreads > 0 ? configuredThreads : Math.max(2, perActivity);
        if (configuredThreads > 0 && configuredThreads < perActivity) {
            LOG.warn("AI_MQ_THREADS_CAMPAIGN_CONFIRM={} is lower than AI_CAMPAIGN_CONFIRM_PER_ACTIVITY={}; effective workers capped at {}",
                    configuredThreads, perActivity, workers);
        }
        return workers;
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
            @Override public CompletableFuture<Void> changeInvisibleDurationAsync(MessageView view, Duration invisible) {
                return consumer.changeInvisibleDurationAsync(view, invisible);
            }
            @Override public void close() throws IOException {
                consumer.close();
            }
        };
        int configuredThreads = messages.transport().configuredConsumerThreads(GROUP);
        int workers = resolveWorkerCount(configuredThreads, config.perActivity());
        LOG.info("Starting CampaignConfirmation SimpleConsumer configuredThreads={} effectiveWorkers={} perActivity={} pullSize={} maxBatch={} retryBatch={} maxTxAttempts={} maxSplitDepth={} invisibleSec={}",
                configuredThreads, workers, config.perActivity(), config.pullSize(), config.maxBatchSize(),
                config.retryBatchSize(), config.maxTxAttempts(), config.maxSplitDepth(), config.invisibleSeconds());
        return startRunner(channel, workers);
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

    private record DeliveryHandle(MessageView view, byte[] rawBody, long receivedNanos) {}
    private record GroupKey(long campaign, long epoch) {}
    private record EventDeliveryKey(String eventId, CampaignConfirm payload) {}

    private static final class LogicalItem {
        final String eventId;
        final String traceId;
        final CampaignConfirm event;
        final int pullIndex;
        final boolean retryDelivery;
        final List<DeliveryHandle> handles = new ArrayList<>(1);
        long minBornMs;

        LogicalItem(String eventId, String traceId, CampaignConfirm event, int pullIndex,
                    boolean retryDelivery, DeliveryHandle firstHandle) {
            this.eventId = eventId;
            this.traceId = traceId;
            this.event = event;
            this.pullIndex = pullIndex;
            this.retryDelivery = retryDelivery;
            this.minBornMs = firstHandle.view().getBornTimestamp();
            this.handles.add(firstHandle);
        }

        void addHandle(DeliveryHandle handle) {
            handles.add(handle);
            long born = handle.view().getBornTimestamp();
            if (born > 0 && (minBornMs <= 0 || born < minBornMs)) minBornMs = born;
        }

        String primaryMessageId() { return handles.get(0).view().getMessageId().toString(); }
        byte[] primaryRawBody() { return handles.get(0).rawBody(); }
    }

    private record WorkChunk(long campaign, long epoch, boolean retryGroup, List<LogicalItem> items, long receivedNanos) {}

    private final class GroupExecutionBudget {
        final long campaign;
        final boolean retryGroup;
        final int originalSize;
        final int maxTxAttempts;
        final long safetyBufferNanos;
        long invisibleDeadlineNanos;
        int txAttemptsUsed;
        int firstRollbackImpact;
        int committedInGroup;
        Instant earliestConfirmBy;
        boolean renewalFailed;
        boolean halted;
        String haltReason;
        String lastFailureSignature;
        int consecutiveSignatureFailures;

        GroupExecutionBudget(long campaign, boolean retryGroup, int originalSize, long receivedNanos) {
            this.campaign = campaign;
            this.retryGroup = retryGroup;
            this.originalSize = originalSize;
            this.maxTxAttempts = config.maxTxAttempts();
            this.safetyBufferNanos = TimeUnit.MILLISECONDS.toNanos(config.safetyBufferMs());
            this.invisibleDeadlineNanos = receivedNanos + TimeUnit.SECONDS.toNanos(config.invisibleSeconds());
        }

        void observeConfirmBy(LocalDateTime confirmByUtc) {
            if (confirmByUtc == null) return;
            Instant inst = confirmByUtc.toInstant(ZoneOffset.UTC);
            if (earliestConfirmBy == null || inst.isBefore(earliestConfirmBy)) {
                earliestConfirmBy = inst;
            }
        }

        void recordFirstRollback(int impactedCount) {
            if (firstRollbackImpact == 0) {
                firstRollbackImpact = impactedCount;
            }
        }

        boolean recordSharedSignatureFailure(String signature) {
            if (signature != null && signature.equals(lastFailureSignature)) {
                consecutiveSignatureFailures++;
            } else {
                lastFailureSignature = signature;
                consecutiveSignatureFailures = 1;
            }
            return committedInGroup == 0 && consecutiveSignatureFailures >= SHARED_FAULT_STOP_THRESHOLD;
        }

        void resetSharedSignature() {
            lastFailureSignature = null;
            consecutiveSignatureFailures = 0;
        }

        void halt(String reason) {
            if (!halted) {
                halted = true;
                haltReason = reason;
            }
        }

        boolean tryConsumeAttempt(MessageChannel channel, List<LogicalItem> unresolvedItems) {
            if (halted) return false;
            if (txAttemptsUsed >= maxTxAttempts) {
                exhaust("tx_attempts");
                return false;
            }
            long remainingNanos = invisibleDeadlineNanos - System.nanoTime();
            if (remainingNanos < safetyBufferNanos) {
                if (renewalFailed) {
                    exhaust("renewal_failed");
                    return false;
                }
                Instant now = Instant.now();
                if (earliestConfirmBy != null && !now.plusMillis(Math.max(1000L, config.safetyBufferMs())).isBefore(earliestConfirmBy)) {
                    exhaust("confirm_deadline_imminent");
                    return false;
                }
                if (!tryRenewWindow(channel, unresolvedItems)) {
                    renewalFailed = true;
                    exhaust("renewal_failed");
                    return false;
                }
            }
            txAttemptsUsed++;
            return true;
        }

        private boolean tryRenewWindow(MessageChannel channel, List<LogicalItem> unresolvedItems) {
            Duration ext = Duration.ofSeconds(config.invisibleSeconds());
            try {
                var futures = new ArrayList<CompletableFuture<Void>>();
                for (var item : unresolvedItems) {
                    for (var handle : item.handles) {
                        futures.add(channel.changeInvisibleDurationAsync(handle.view(), ext));
                    }
                }
                if (!futures.isEmpty()) {
                    CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new)).get(1, TimeUnit.SECONDS);
                }
                invisibleDeadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(config.invisibleSeconds());
                meters.counter("ai.campaign.confirm.window.renew", "outcome", "ok").increment();
                return true;
            } catch (Exception failed) {
                if (failed instanceof InterruptedException) Thread.currentThread().interrupt();
                meters.counter("ai.campaign.confirm.window.renew", "outcome", "failed").increment();
                LOG.warn("Invisible window renewal failed campaign={} remainingItems={} type={}",
                        campaign, unresolvedItems.size(), failed.getClass().getSimpleName());
                return false;
            }
        }

        private void exhaust(String reason) {
            halt(reason);
            meters.counter("ai.campaign.confirm.budget.exhausted", "reason", reason).increment();
        }
    }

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
                    views = consumer.receive(config.pullSize(), Duration.ofSeconds(config.invisibleSeconds()));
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
                long nowMs = System.currentTimeMillis();
                meters.summary("ai.campaign.confirm.pull.size").record(views.size());

                // 1. Parse individually, keeping every delivery handle; separate first vs retry, group by (campaign, epoch).
                var firstGroups = new LinkedHashMap<GroupKey, LinkedHashMap<EventDeliveryKey, LogicalItem>>();
                var retryGroups = new LinkedHashMap<GroupKey, LinkedHashMap<EventDeliveryKey, LogicalItem>>();
                int pullIdx = 0;
                for (MessageView view : views) {
                    meters.counter("ai.campaign.confirm.deliveries").increment();
                    boolean isRetry = isRetryDelivery(view);
                    if (view.getDeliveryAttempt() > 1) meters.counter("ai.campaign.confirm.redeliveries").increment();
                    long born = view.getBornTimestamp();
                    long elapsed = nowMs - born;
                    if (born > 0 && elapsed >= 0) {
                        meters.timer("ai.campaign.confirm.delivery.age").record(elapsed, TimeUnit.MILLISECONDS);
                    }
                    byte[] rawBody = readBytesSafe(view);
                    try {
                        var parsed = messages.parse(CAMPAIGN_CONFIRM, CampaignConfirm.class, view);
                        long campaign = id(parsed.payload().campaignId());
                        long epoch = id(parsed.payload().epoch());
                        var key = new GroupKey(campaign, epoch);
                        var deliveryKey = new EventDeliveryKey(parsed.eventId(), parsed.payload());
                        var handle = new DeliveryHandle(view, rawBody, receivedNanos);
                        var targetMap = isRetry ? retryGroups : firstGroups;
                        var byEvent = targetMap.computeIfAbsent(key, k -> new LinkedHashMap<>());
                        LogicalItem existing = byEvent.get(deliveryKey);
                        if (existing != null) {
                            existing.addHandle(handle);
                        } else {
                            byEvent.put(deliveryKey, new LogicalItem(
                                    parsed.eventId(), parsed.traceId(), parsed.payload(), pullIdx, isRetry, handle));
                        }
                    } catch (IOException | IllegalArgumentException invalid) {
                        LOG.error("Rejected malformed trade event topic={} message={} type={}", CAMPAIGN_CONFIRM,
                                view.getMessageId(), invalid.getClass().getSimpleName());
                        var qr = exceptions.recordAndIsolate(
                                GROUP, null, view.getMessageId().toString(), rawBody,
                                null, null, null, null, "INVALID_PAYLOAD",
                                invalid.getClass().getSimpleName(), true);
                        if (qr.canAck()) {
                            ackHandle(new DeliveryHandle(view, rawBody, receivedNanos), "quarantine");
                        }
                    }
                    pullIdx++;
                }

                // 2. Build ordered, sliced transaction chunks and schedule fairly across campaigns and first/retry groups.
                var schedule = buildFairSchedule(firstGroups, retryGroups, receivedNanos, nowMs);
                for (var chunk : schedule) {
                    if (closed) break;
                    processWorkChunk(chunk);
                }
            }
        }

        private List<WorkChunk> buildFairSchedule(
                LinkedHashMap<GroupKey, LinkedHashMap<EventDeliveryKey, LogicalItem>> firstGroups,
                LinkedHashMap<GroupKey, LinkedHashMap<EventDeliveryKey, LogicalItem>> retryGroups,
                long receivedNanos, long nowMs) {
            var firstQueues = sliceGroups(firstGroups, false, config.maxBatchSize(), receivedNanos, nowMs);
            var retryQueues = sliceGroups(retryGroups, true, config.retryBatchSize(), receivedNanos, nowMs);
            var firstRoundRobin = drainRoundRobin(firstQueues);
            var retryRoundRobin = drainRoundRobin(retryQueues);

            // Prioritize first deliveries (2:1) while guaranteeing retry groups always make progress.
            var schedule = new ArrayList<WorkChunk>(firstRoundRobin.size() + retryRoundRobin.size());
            int f = 0, r = 0;
            while (f < firstRoundRobin.size() || r < retryRoundRobin.size()) {
                for (int k = 0; k < 2 && f < firstRoundRobin.size(); k++) schedule.add(firstRoundRobin.get(f++));
                if (r < retryRoundRobin.size()) schedule.add(retryRoundRobin.get(r++));
            }
            return schedule;
        }

        private List<List<WorkChunk>> sliceGroups(
                LinkedHashMap<GroupKey, LinkedHashMap<EventDeliveryKey, LogicalItem>> groups,
                boolean retryGroup, int maxChunkSize, long receivedNanos, long nowMs) {
            var queues = new ArrayList<List<WorkChunk>>(groups.size());
            for (var entry : groups.entrySet()) {
                var items = new ArrayList<>(entry.getValue().values());
                // Prefer valid older bornTimestamp while preserving pull order when timestamps are missing/equal.
                items.sort((a, b) -> {
                    boolean aValid = a.minBornMs > 0 && a.minBornMs <= nowMs;
                    boolean bValid = b.minBornMs > 0 && b.minBornMs <= nowMs;
                    if (aValid && bValid && a.minBornMs != b.minBornMs) {
                        return Long.compare(a.minBornMs, b.minBornMs);
                    }
                    return Integer.compare(a.pullIndex, b.pullIndex);
                });
                var chunks = new ArrayList<WorkChunk>();
                for (int i = 0; i < items.size(); i += maxChunkSize) {
                    var slice = List.copyOf(items.subList(i, Math.min(items.size(), i + maxChunkSize)));
                    chunks.add(new WorkChunk(entry.getKey().campaign(), entry.getKey().epoch(), retryGroup, slice, receivedNanos));
                }
                queues.add(chunks);
            }
            return queues;
        }

        private List<WorkChunk> drainRoundRobin(List<List<WorkChunk>> perGroupQueues) {
            var result = new ArrayList<WorkChunk>();
            int idx = 0;
            boolean progressed = true;
            while (progressed) {
                progressed = false;
                for (var queue : perGroupQueues) {
                    if (idx < queue.size()) {
                        result.add(queue.get(idx));
                        progressed = true;
                    }
                }
                idx++;
            }
            return result;
        }

        private void processWorkChunk(WorkChunk chunk) {
            String deliveryTag = chunk.retryGroup() ? "retry" : "first";
            meters.summary("ai.campaign.confirm.group.size", "delivery", deliveryTag).record(chunk.items().size());
            var groupBudget = new GroupExecutionBudget(
                    chunk.campaign(), chunk.retryGroup(), chunk.items().size(), chunk.receivedNanos());
            processSubBatch(chunk.campaign(), chunk.epoch(), chunk.items(), 0, groupBudget);
            if (groupBudget.halted) {
                int unresolved = Math.max(0, chunk.items().size() - groupBudget.committedInGroup);
                LOG.warn("Campaign confirm chunk stopped campaign={} epoch={} retry={} originalSize={} committed={} unresolved={} txAttempts={} firstRollbackImpact={} reason={}",
                        chunk.campaign(), chunk.epoch(), chunk.retryGroup(), chunk.items().size(),
                        groupBudget.committedInGroup, unresolved, groupBudget.txAttemptsUsed,
                        groupBudget.firstRollbackImpact, groupBudget.haltReason);
            }
        }

        private void processSubBatch(long campaign, long epoch, List<LogicalItem> items,
                                     int depth, GroupExecutionBudget groupBudget) {
            if (items.isEmpty() || groupBudget.halted || closed) return;

            // Single batch check for already-isolated in-flight copies (zero per-item SQL on healthy path).
            var eventIds = items.stream().map(i -> i.eventId).toList();
            Map<String, String> quarantineStates;
            try {
                quarantineStates = exceptions.findActiveEventStatuses(GROUP, eventIds);
            } catch (DataAccessException dbUnavailable) {
                var cls = classify(dbUnavailable, false);
                if (cls.kind() == Kind.DEPENDENCY_OUTAGE) groupBudget.halt("dependency_outage");
                return;
            }
            var active = new ArrayList<LogicalItem>(items.size());
            var replayPendingIds = new HashSet<String>();
            for (var item : items) {
                String qStatus = quarantineStates.get(item.eventId);
                if ("ISOLATED".equals(qStatus)) {
                    meters.counter("ai.campaign.confirm.quarantine", "action", "inflight_skip", "outcome", "isolated").increment();
                    ackLogicalItem(item, "quarantine");
                    groupBudget.committedInGroup++;
                    continue;
                }
                if ("REPLAY_PENDING".equals(qStatus)) {
                    replayPendingIds.add(item.eventId);
                }
                active.add(item);
            }
            if (active.isEmpty()) return;

            if (active.size() == 1) {
                executeSingleItem(campaign, epoch, active.get(0), replayPendingIds.contains(active.get(0).eventId), groupBudget);
                return;
            }

            // Batch path with bounded lock retries (max 3 total attempts; permit released BEFORE backoff).
            for (int lockAttempt = 1; lockAttempt <= MAX_LOCK_ATTEMPTS; lockAttempt++) {
                if (!groupBudget.tryConsumeAttempt(consumer, active)) return;
                boolean isRetryAttempt = lockAttempt > 1 || depth > 0;
                meters.counter("ai.campaign.confirm.tx.attempts",
                        "path", "batch", "retry", Boolean.toString(isRetryAttempt)).increment();
                meters.summary("ai.campaign.confirm.subbatch.size", "path", "batch").record(active.size());

                var reachedCommitPhase = new AtomicBoolean(false);
                try {
                    withActivityBudget(campaign, active.get(0).event, () ->
                            outerTx.executeWithoutResult(status -> {
                                confirmBatch(campaign, epoch, active, replayPendingIds, groupBudget);
                                reachedCommitPhase.set(true);
                            }));
                    meters.counter("ai.campaign.confirm.tx.outcome", "path", "batch", "outcome", "committed").increment();
                    groupBudget.committedInGroup += active.size();
                    groupBudget.resetSharedSignature();

                    var activeEventIds = active.stream().map(i -> i.eventId).toList();
                    var activeResIds = active.stream().map(i -> id(i.event.reservationId())).toList();
                    hook.afterCommitBeforeAck(campaign, activeEventIds, activeResIds);
                    ackLogicalItems(campaign, active, "batch");
                    return;
                } catch (RuntimeException failure) {
                    var cls = classify(failure, reachedCommitPhase.get());
                    recordFailureMetrics("batch", cls.kind(), active.size());
                    groupBudget.recordFirstRollback(active.size());

                    switch (cls.kind()) {
                        case OUTCOME_UNKNOWN -> {
                            LOG.error("Batch confirmation outcome unknown campaign={} size={} code={}",
                                    campaign, active.size(), cls.errorCode(), failure);
                            verifyAndAckProvenCommitted(campaign, active, groupBudget);
                            groupBudget.halt("outcome_unknown");
                            return;
                        }
                        case DEPENDENCY_OUTAGE -> {
                            LOG.error("Batch confirmation dependency outage campaign={} size={} code={}",
                                    campaign, active.size(), cls.errorCode(), failure);
                            groupBudget.halt("dependency_outage");
                            return;
                        }
                        case FENCED_OR_BUSY -> {
                            // Leave un-ACKed for redelivery; do NOT split as bad data.
                            return;
                        }
                        case LOCK_CONFLICT -> {
                            // Activity semaphore and DB permit were already released in withActivityBudget finally block.
                            if (lockAttempt < MAX_LOCK_ATTEMPTS && !groupBudget.halted && !closed) {
                                sleepQuietly(ThreadLocalRandom.current().nextLong(15, 61));
                                continue;
                            }
                            LOG.warn("Batch confirmation lock retries exhausted campaign={} size={}", campaign, active.size());
                            return;
                        }
                        case MIXED_FENCE -> {
                            handleMixedFence(campaign, epoch, active, depth, groupBudget);
                            return;
                        }
                        case UNKNOWN_BATCH_COUNT -> {
                            LOG.warn("Unknown JDBC batch update count campaign={} size={}; verifying individually",
                                    campaign, active.size(), failure);
                            meters.counter("ai.campaign.confirm.split", "reason", "unknown_batch_count",
                                    "depth", Integer.toString(depth + 1)).increment();
                            for (var item : active) {
                                if (groupBudget.halted || closed) break;
                                executeSingleItem(campaign, epoch, item, replayPendingIds.contains(item.eventId), groupBudget);
                            }
                            return;
                        }
                        case BATCH_STOCK_OR_BUSINESS_CONFLICT -> {
                            splitOrFallbackSingle(campaign, epoch, active, depth, cls.errorCode(), replayPendingIds, groupBudget);
                            return;
                        }
                        case ISOLATABLE_DATA_ERROR -> {
                            if (!isDatabaseHealthy()) {
                                LOG.error("Database unhealthy after batch failure; halting split campaign={} size={}",
                                        campaign, active.size());
                                groupBudget.halt("dependency_outage");
                                return;
                            }
                            if (cls.errorCode().startsWith("SQL_INTEGRITY_") || "DATA_INTEGRITY_VIOLATION".equals(cls.errorCode())) {
                                if (groupBudget.recordSharedSignatureFailure(cls.signature())) {
                                    LOG.error("Repeated identical integrity failure across subbatches; halting split campaign={} sig={}",
                                            campaign, cls.signature());
                                    groupBudget.halt("shared_integrity_fault");
                                    return;
                                }
                            }
                            splitOrFallbackSingle(campaign, epoch, active, depth, cls.errorCode(), replayPendingIds, groupBudget);
                            return;
                        }
                        case SHARED_OR_UNKNOWN_ERROR -> {
                            LOG.error("Non-isolatable batch confirmation error; halting split campaign={} size={} code={}",
                                    campaign, active.size(), cls.errorCode(), failure);
                            groupBudget.halt("shared_error");
                            return;
                        }
                    }
                }
            }
        }

        private void splitOrFallbackSingle(long campaign, long epoch, List<LogicalItem> active, int depth,
                                           String reason, Set<String> replayPendingIds, GroupExecutionBudget groupBudget) {
            if (depth < config.maxSplitDepth() && active.size() > 1) {
                int mid = active.size() / 2;
                int nextDepth = depth + 1;
                meters.counter("ai.campaign.confirm.split", "reason", boundedSplitReason(reason),
                        "depth", Integer.toString(nextDepth)).increment();
                processSubBatch(campaign, epoch, active.subList(0, mid), nextDepth, groupBudget);
                if (!groupBudget.halted && !closed) {
                    processSubBatch(campaign, epoch, active.subList(mid, active.size()), nextDepth, groupBudget);
                }
                return;
            }
            for (var item : active) {
                if (groupBudget.halted || closed) break;
                executeSingleItem(campaign, epoch, item, replayPendingIds.contains(item.eventId), groupBudget);
            }
        }

        private void handleMixedFence(long campaign, long epoch, List<LogicalItem> active,
                                      int depth, GroupExecutionBudget groupBudget) {
            var resIds = active.stream().map(i -> id(i.event.reservationId())).distinct().toList();
            String placeholders = String.join(",", Collections.nCopies(resIds.size(), "?"));
            var args = new ArrayList<Object>(resIds.size() + 1);
            args.add(campaign);
            args.addAll(resIds);
            var states = new HashMap<Long, String>();
            try {
                db.query("SELECT reservation_id, state FROM campaign_intent WHERE campaign_id=? AND reservation_id IN ("
                        + placeholders + ")", rs -> { states.put(rs.getLong(1), rs.getString(2)); }, args.toArray());
            } catch (DataAccessException unavailable) {
                groupBudget.halt("dependency_outage");
                return;
            }
            var terminalOnly = new ArrayList<LogicalItem>();
            for (var item : active) {
                String st = states.get(id(item.event.reservationId()));
                if ("CONFIRMED".equals(st) || "REJECTED".equals(st)) {
                    terminalOnly.add(item);
                }
            }
            // Complete verified terminal items idempotently; leave fenced QUEUED items un-ACKed without quarantine.
            if (!terminalOnly.isEmpty()) {
                processSubBatch(campaign, epoch, terminalOnly, depth, groupBudget);
            }
        }

        private void executeSingleItem(long campaign, long epoch, LogicalItem item,
                                       boolean replayPending, GroupExecutionBudget groupBudget) {
            for (int lockAttempt = 1; lockAttempt <= MAX_LOCK_ATTEMPTS; lockAttempt++) {
                if (!groupBudget.tryConsumeAttempt(consumer, List.of(item))) return;
                meters.counter("ai.campaign.confirm.tx.attempts",
                        "path", "single", "retry", Boolean.toString(lockAttempt > 1)).increment();
                meters.summary("ai.campaign.confirm.subbatch.size", "path", "single").record(1);

                var reachedCommitPhase = new AtomicBoolean(false);
                try {
                    withActivityBudget(campaign, item.event, () ->
                            outerTx.executeWithoutResult(status -> {
                                confirmSingleInTx(campaign, epoch, item, replayPending, groupBudget);
                                reachedCommitPhase.set(true);
                            }));
                    meters.counter("ai.campaign.confirm.tx.outcome", "path", "single", "outcome", "committed").increment();
                    groupBudget.committedInGroup++;
                    groupBudget.resetSharedSignature();

                    hook.afterCommitBeforeAck(campaign, List.of(item.eventId), List.of(id(item.event.reservationId())));
                    ackLogicalItems(campaign, List.of(item), "single");
                    return;
                } catch (RuntimeException failure) {
                    var cls = classify(failure, reachedCommitPhase.get());
                    recordFailureMetrics("single", cls.kind(), 1);
                    groupBudget.recordFirstRollback(1);

                    switch (cls.kind()) {
                        case OUTCOME_UNKNOWN -> {
                            LOG.error("Single confirmation outcome unknown campaign={} event={} code={}",
                                    campaign, item.eventId, cls.errorCode(), failure);
                            verifyAndAckProvenCommitted(campaign, List.of(item), groupBudget);
                            groupBudget.halt("outcome_unknown");
                            return;
                        }
                        case DEPENDENCY_OUTAGE -> {
                            LOG.error("Single confirmation dependency outage campaign={} event={} code={}",
                                    campaign, item.eventId, cls.errorCode(), failure);
                            groupBudget.halt("dependency_outage");
                            return;
                        }
                        case FENCED_OR_BUSY -> {
                            return;
                        }
                        case LOCK_CONFLICT -> {
                            if (lockAttempt < MAX_LOCK_ATTEMPTS && !groupBudget.halted && !closed) {
                                sleepQuietly(ThreadLocalRandom.current().nextLong(15, 61));
                                continue;
                            }
                            return;
                        }
                        case ISOLATABLE_DATA_ERROR -> {
                            if (!isDatabaseHealthy()) {
                                groupBudget.halt("dependency_outage");
                                return;
                            }
                            // Business transaction is confirmed rolled back; persist durable quarantine record independently.
                            var qr = exceptions.recordAndIsolate(
                                    GROUP, item.eventId, item.primaryMessageId(), item.primaryRawBody(),
                                    campaign, id(item.event.purchaseNo()), id(item.event.reservationId()), epoch,
                                    cls.errorCode(), failure.getMessage(), true);
                            if (qr.canAck()) {
                                ackLogicalItem(item, "quarantine");
                                groupBudget.committedInGroup++;
                            }
                            return;
                        }
                        case UNKNOWN_BATCH_COUNT, BATCH_STOCK_OR_BUSINESS_CONFLICT, MIXED_FENCE, SHARED_OR_UNKNOWN_ERROR -> {
                            LOG.error("Non-isolatable single confirmation error campaign={} event={} code={}",
                                    campaign, item.eventId, cls.errorCode(), failure);
                            if (cls.kind() == Kind.SHARED_OR_UNKNOWN_ERROR) {
                                groupBudget.halt("shared_error");
                            }
                            return;
                        }
                    }
                }
            }
        }

        private void verifyAndAckProvenCommitted(long campaign, List<LogicalItem> items, GroupExecutionBudget groupBudget) {
            try {
                var eventIds = items.stream().map(i -> i.eventId).toList();
                var resIds = items.stream().map(i -> id(i.event.reservationId())).toList();
                String evPlaceholders = String.join(",", Collections.nCopies(eventIds.size(), "?"));
                var evArgs = new ArrayList<Object>(eventIds.size() + 1);
                evArgs.add(GROUP);
                evArgs.addAll(eventIds);
                var consumed = new HashSet<>(db.queryForList(
                        "SELECT event_id FROM consumed_event WHERE consumer_group=? AND event_id IN (" + evPlaceholders + ")",
                        String.class, evArgs.toArray()));
                if (consumed.isEmpty()) return;

                String resPlaceholders = String.join(",", Collections.nCopies(resIds.size(), "?"));
                var resArgs = new ArrayList<Object>(resIds.size() + 1);
                resArgs.add(campaign);
                resArgs.addAll(resIds);
                var intentStates = new HashMap<Long, String>();
                db.query("SELECT reservation_id, state FROM campaign_intent WHERE campaign_id=? AND reservation_id IN ("
                        + resPlaceholders + ")", rs -> { intentStates.put(rs.getLong(1), rs.getString(2)); }, resArgs.toArray());

                for (var item : items) {
                    if (!consumed.contains(item.eventId)) continue;
                    String state = intentStates.get(id(item.event.reservationId()));
                    if ("CONFIRMED".equals(state) || "REJECTED".equals(state)) {
                        ackLogicalItem(item, "verified_commit");
                        groupBudget.committedInGroup++;
                    } else if ("QUEUED".equals(state)) {
                        meters.counter("ai.campaign.confirm.anomaly", "reason", "consumed_but_queued").increment();
                        LOG.error("Anomaly after unknown commit: event consumed but intent still QUEUED campaign={} event={} reservation={}",
                                campaign, item.eventId, item.event.reservationId());
                    }
                }
            } catch (RuntimeException verificationFailed) {
                LOG.warn("Primary commit verification deferred campaign={} type={}",
                        campaign, verificationFailed.getClass().getSimpleName());
            }
        }

        private boolean isDatabaseHealthy() {
            try {
                Integer ok = db.queryForObject("SELECT 1", Integer.class);
                return ok != null && ok == 1;
            } catch (RuntimeException unhealthy) {
                return false;
            }
        }

        private void recordFailureMetrics(String path, Kind kind, int impactSize) {
            String outcome = switch (kind) {
                case LOCK_CONFLICT -> "rolled_back";
                case FENCED_OR_BUSY, MIXED_FENCE -> "fenced_busy";
                case OUTCOME_UNKNOWN -> "outcome_unknown";
                case DEPENDENCY_OUTAGE -> "dependency_outage";
                case UNKNOWN_BATCH_COUNT -> "unknown_count";
                case BATCH_STOCK_OR_BUSINESS_CONFLICT -> "business_split";
                case ISOLATABLE_DATA_ERROR -> "isolatable_data";
                case SHARED_OR_UNKNOWN_ERROR -> "error";
            };
            String cause = switch (kind) {
                case LOCK_CONFLICT -> "lock_conflict";
                case FENCED_OR_BUSY, MIXED_FENCE -> "fenced";
                case OUTCOME_UNKNOWN -> "outcome_unknown";
                case DEPENDENCY_OUTAGE -> "dependency_outage";
                case UNKNOWN_BATCH_COUNT -> "unknown_count";
                case BATCH_STOCK_OR_BUSINESS_CONFLICT -> "business_conflict";
                case ISOLATABLE_DATA_ERROR -> "isolatable_data";
                case SHARED_OR_UNKNOWN_ERROR -> "error";
            };
            meters.counter("ai.campaign.confirm.tx.outcome", "path", path, "outcome", outcome).increment();
            meters.counter("ai.campaign.confirm.rollback.impact", "path", path, "cause", cause).increment(impactSize);
        }

        private void ackLogicalItems(long campaign, List<LogicalItem> items, String path) {
            int acked = 0;
            for (var item : items) {
                ackLogicalItem(item, path);
                acked++;
                hook.afterAck(campaign, item.eventId, acked, items.size());
            }
        }

        private void ackLogicalItem(LogicalItem item, String path) {
            for (var handle : item.handles) {
                ackHandle(handle, path);
            }
        }

        private void ackHandle(DeliveryHandle handle, String path) {
            MessageView view = handle.view();
            consumer.ackAsync(view).whenComplete((ignored, err) -> {
                if (err != null) {
                    meters.counter("ai.campaign.confirm.ack", "outcome", "error").increment();
                    if (!closed) {
                        LOG.warn("Ack failed for confirm message={} ({}); business commit preserved",
                                view.getMessageId(), err.getClass().getSimpleName());
                    }
                } else {
                    meters.counter("ai.campaign.confirm.ack", "outcome", "ok").increment();
                    long elapsed = System.nanoTime() - handle.receivedNanos();
                    if (elapsed >= 0) {
                        meters.timer("ai.campaign.confirm.receive.to.ack", "path", path)
                                .record(elapsed, TimeUnit.NANOSECONDS);
                    }
                }
            });
        }

        private boolean isRetryDelivery(MessageView view) {
            if (view.getDeliveryAttempt() > 1) return true;
            var props = view.getProperties();
            return props != null && props.containsKey(DELIVERY_SOURCE_PROPERTY)
                    && !props.get(DELIVERY_SOURCE_PROPERTY).isBlank();
        }

        private byte[] readBytesSafe(MessageView view) {
            try {
                ByteBuffer dup = view.getBody().duplicate();
                byte[] bytes = new byte[dup.remaining()];
                dup.get(bytes);
                return bytes;
            } catch (RuntimeException ignored) {
                return new byte[0];
            }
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

    private static String boundedSplitReason(String reason) {
        if (reason == null) return "other";
        return switch (reason) {
            case "IDENTITY_MISMATCH", "INVALID_SNAPSHOT", "CONSUMED_BUT_QUEUED",
                 "DUPLICATE_USER_IN_BATCH", "STOCK_OR_WINDOW_CONFLICT", "DATA_INTEGRITY_VIOLATION" -> reason.toLowerCase();
            default -> reason.startsWith("SQL_INTEGRITY_") ? "sql_integrity" : "other";
        };
    }

    void withBudget(CampaignConfirm event, Runnable work) {
        withActivityBudget(id(event.campaignId()), event, work);
    }

    private void withActivityBudget(long campaign, CampaignConfirm sampleEvent, Runnable work) {
        meters.counter("ai.campaign.confirm.attempts").increment();
        var permit = processing.compute(campaign, (key, current) -> {
            var entry = current == null ? new ActivityPermit(config.perActivity()) : current;
            entry.references++;
            return entry;
        });
        boolean acquired = false;
        var wait = Timer.start(meters);
        try {
            try {
                acquired = permit.semaphore.tryAcquire(config.waitMs(), TimeUnit.MILLISECONDS);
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
            budget.runWithPermit(CampaignDbBudget.Work.CONFIRM, () -> {
                meters.timer("ai.campaign.confirm.transaction").record(work);
                return null;
            });
        } catch (CampaignPressure.QueueCountMismatch mismatch) {
            try {
                tasks.repairQueueCount(campaign, id(sampleEvent.epoch()));
            } catch (RuntimeException deferred) {
                mismatch.addSuppressed(deferred);
            }
            throw mismatch;
        } finally {
            if (acquired) permit.semaphore.release();
            processing.computeIfPresent(campaign, (key, current) -> --current.references == 0 ? null : current);
        }
    }

    private record Intent(long reservation, long purchase, long campaign, long user, long epoch, String state,
                          LocalDateTime acceptedAt, LocalDateTime confirmBy, LocalDateTime createBy, Integer bucket) {}
    private record Purchase(long purchaseNo, long user, long reservation, long product, String snapshot, String mode, String type) {}
    private record ReadyItem(LogicalItem item, Intent intent, Snapshot snapshot) {}
    private record Product(long packageId, String status, long version, long credits) {}

    /**
     * Stage B01-B02 micro-batch transaction with:
     * 1. Strict lock order: runtime (FOR SHARE) -> campaign_intent (ORDER BY reservation_id FOR UPDATE)
     *    -> credit_package (FOR SHARE) -> campaign_user_quota (ORDER BY user_id FOR UPDATE) -> campaign stock row.
     * 2. Deferred runtime fencing: identity & terminal states are verified BEFORE fencing, so already-terminal
     *    old-epoch messages complete idempotently and fenced QUEUED items are never marked consumed.
     * 3. Deterministic event_id-ordered consumed_event claim with strict JDBC count verification (no silent skips).
     * 4. Inline single-item business refusals (expiry, package unavailable, price changed, duplicate quota) in the
     *    same transaction without rolling back healthy neighbors.
     */
    private void confirmBatch(long campaign, long expectedEpoch, List<LogicalItem> group,
                              Set<String> replayPendingIds, GroupExecutionBudget groupBudget) {
        // 1. Lock campaign_runtime ONCE in share mode (NEVER invert runtime -> intent lock order!).
        var route = runtime.share(campaign);

        // 2. Lock all campaign_intent rows in deterministic ascending reservation_id order.
        var resIds = group.stream().map(m -> id(m.event.reservationId())).distinct().sorted().toList();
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
                    groupBudget.observeConfirmBy(intent.confirmBy());
                }, intentArgs.toArray());

        // 3. Check existing consumed_event rows BEFORE mutating anything.
        var sortedEventIds = group.stream().map(m -> m.eventId).distinct().sorted().toList();
        String evPlaceholders = String.join(",", Collections.nCopies(sortedEventIds.size(), "?"));
        var evArgs = new ArrayList<Object>(sortedEventIds.size() + 1);
        evArgs.add(GROUP);
        evArgs.addAll(sortedEventIds);
        var alreadyConsumed = new HashSet<>(db.queryForList(
                "SELECT event_id FROM consumed_event WHERE consumer_group=? AND event_id IN (" + evPlaceholders + ")",
                String.class, evArgs.toArray()));

        // 4. Verify identity and terminal states FIRST; apply runtime fence ONLY to QUEUED items.
        boolean runtimeFencedForEpoch = route.mode() != CampaignRuntime.Mode.REDIS_MQ
                || route.epoch() != expectedEpoch
                || "REBUILDING".equals(route.state())
                || "PREPARING".equals(route.state());

        var freshTerminal = new ArrayList<LogicalItem>();
        var freshQueued = new ArrayList<LogicalItem>();
        var fencedQueued = new ArrayList<LogicalItem>();
        var resolvedReplayIds = new ArrayList<String>();

        for (var msg : group) {
            long reservation = id(msg.event.reservationId());
            var intent = intents.get(reservation);
            if (intent == null || intent.purchase() != id(msg.event.purchaseNo())
                    || intent.epoch() != id(msg.event.epoch())) {
                throw new IsolatableDataException("IDENTITY_MISMATCH",
                        "Campaign confirmation does not match durable intent reservation=" + reservation);
            }
            if (alreadyConsumed.contains(msg.eventId)) {
                if ("QUEUED".equals(intent.state())) {
                    meters.counter("ai.campaign.confirm.anomaly", "reason", "consumed_but_queued").increment();
                    LOG.error("Consumed confirmation event still has QUEUED intent campaign={} event={} reservation={}",
                            campaign, msg.eventId, reservation);
                    throw new IsolatableDataException("CONSUMED_BUT_QUEUED",
                            "Consumed event still queued reservation=" + reservation);
                }
                if (replayPendingIds.contains(msg.eventId)) resolvedReplayIds.add(msg.eventId);
                continue;
            }
            if (!"QUEUED".equals(intent.state())) {
                // Already terminal (CONFIRMED or REJECTED): idempotent completion even if runtime is REBUILDING/old epoch.
                freshTerminal.add(msg);
                if (replayPendingIds.contains(msg.eventId)) resolvedReplayIds.add(msg.eventId);
            } else if (runtimeFencedForEpoch) {
                fencedQueued.add(msg);
            } else {
                freshQueued.add(msg);
                if (replayPendingIds.contains(msg.eventId)) resolvedReplayIds.add(msg.eventId);
            }
        }

        // Mixed group: never mark fenced QUEUED items consumed; roll back cleanly so terminal items finish separately.
        if (!fencedQueued.isEmpty()) {
            if (!freshTerminal.isEmpty() || !resolvedReplayIds.isEmpty()) {
                throw new MixedFenceSplitException();
            }
            throw new RejectedExecutionException("Campaign confirmation is fenced by runtime");
        }

        // 5. Claim consumed_event in deterministic sorted event_id order with strict JDBC count proof (B02).
        var toClaim = new ArrayList<LogicalItem>(freshTerminal.size() + freshQueued.size());
        toClaim.addAll(freshTerminal);
        toClaim.addAll(freshQueued);
        if (toClaim.isEmpty()) {
            if (!resolvedReplayIds.isEmpty()) {
                exceptions.markResolvedIfReplayPending(GROUP, resolvedReplayIds);
            }
            return;
        }
        var claimResult = messages.events().claimBatch(GROUP, toClaim.stream().map(m -> m.eventId).toList());
        // Verify any concurrent duplicate (count==0 proven in consumed_event) is NOT still QUEUED.
        for (var msg : freshQueued) {
            if (claimResult.alreadyConsumed().contains(msg.eventId)) {
                var intent = intents.get(id(msg.event.reservationId()));
                if (intent != null && "QUEUED".equals(intent.state())) {
                    meters.counter("ai.campaign.confirm.anomaly", "reason", "consumed_but_queued").increment();
                    throw new IsolatableDataException("CONSUMED_BUT_QUEUED",
                            "Concurrent consumed event still queued reservation=" + intent.reservation());
                }
            }
        }

        var activeQueued = new ArrayList<LogicalItem>(freshQueued.size());
        for (var msg : freshQueued) {
            if (claimResult.claimed().contains(msg.eventId)) {
                activeQueued.add(msg);
            }
        }
        if (activeQueued.isEmpty()) {
            if (!resolvedReplayIds.isEmpty()) {
                exceptions.markResolvedIfReplayPending(GROUP, resolvedReplayIds);
            }
            return;
        }

        var now = db.queryForObject("SELECT UTC_TIMESTAMP(3)", LocalDateTime.class);

        // 6. Batch-read purchase_request rows for non-expired queued items; reject expired inline in same tx.
        var nonExpired = new ArrayList<LogicalItem>(activeQueued.size());
        var expiredIntents = new ArrayList<Intent>();
        var seenUsers = new HashSet<Long>();
        for (var msg : activeQueued) {
            var intent = intents.get(id(msg.event.reservationId()));
            if (!now.isBefore(intent.confirmBy())) {
                expiredIntents.add(intent);
                continue;
            }
            if (!seenUsers.add(intent.user())) {
                throw new BatchBusinessConflictException("DUPLICATE_USER_IN_BATCH");
            }
            nonExpired.add(msg);
        }

        var ready = new ArrayList<ReadyItem>(nonExpired.size());
        if (!nonExpired.isEmpty()) {
            var purchaseIds = nonExpired.stream().map(m -> id(m.event.purchaseNo())).distinct().toList();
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

            for (var msg : nonExpired) {
                long reservation = id(msg.event.reservationId());
                var intent = intents.get(reservation);
                var purchase = purchases.get(intent.purchase());
                if (purchase == null || purchase.user() != intent.user() || purchase.reservation() != reservation
                        || !"REDIS_MQ".equals(purchase.mode()) || !"SECKILL".equals(purchase.type())) {
                    throw new IsolatableDataException("IDENTITY_MISMATCH",
                            "Purchase record does not match queued intent reservation=" + reservation);
                }
                Snapshot snapshot;
                try {
                    snapshot = messages.json().readValue(purchase.snapshot(), Snapshot.class);
                } catch (JsonProcessingException | IllegalArgumentException invalid) {
                    throw new IsolatableDataException("INVALID_SNAPSHOT",
                            "Unparseable purchase snapshot reservation=" + reservation);
                }
                if (snapshot == null || id(snapshot.packageId()) != purchase.product()
                        || !msg.event.campaignId().equals(snapshot.campaignId())) {
                    throw new IsolatableDataException("INVALID_SNAPSHOT",
                            "Snapshot fields do not match purchase reservation=" + reservation);
                }
                ready.add(new ReadyItem(msg, intent, snapshot));
            }
        }

        // Reject expired items inline without rolling back healthy neighbors.
        for (var exp : expiredIntents) {
            tasks.reject(route, exp.reservation(), "QUEUE_EXPIRED");
        }

        // 7. Batch-verify credit_package (FOR SHARE) and decide package/price refusals inline.
        var packageQualified = new ArrayList<ReadyItem>(ready.size());
        if (!ready.isEmpty()) {
            var pkgIds = ready.stream().map(r -> id(r.snapshot().packageId())).distinct().sorted().toList();
            String pkgPlaceholders = String.join(",", Collections.nCopies(pkgIds.size(), "?"));
            var packages = new HashMap<Long, Product>(pkgIds.size() * 2);
            db.query("SELECT package_id,status,version,credits FROM credit_package WHERE package_id IN ("
                    + pkgPlaceholders + ") ORDER BY package_id FOR SHARE",
                    r -> { packages.put(r.getLong(1), new Product(r.getLong(1), r.getString(2), r.getLong(3), r.getLong(4))); },
                    pkgIds.toArray());

            for (var item : ready) {
                var pkg = packages.get(id(item.snapshot().packageId()));
                if (pkg == null || !"ACTIVE".equals(pkg.status())) {
                    rejectBusiness(route, item.intent().reservation(), "PACKAGE_UNAVAILABLE");
                } else if (pkg.version() != item.snapshot().packageVersion() || pkg.credits() != item.snapshot().credits()) {
                    rejectBusiness(route, item.intent().reservation(), "PRICE_CHANGED");
                } else {
                    packageQualified.add(item);
                }
            }
        }

        // 8. Claim user quotas in deterministic user_id order; decide ALREADY_RESERVED / ALREADY_PURCHASED inline.
        var stockEligible = new ArrayList<ReadyItem>(packageQualified.size());
        if (!packageQualified.isEmpty()) {
            packageQualified.sort(Comparator.comparingLong(item -> item.intent().user()));
            var stockTimer = Timer.start(meters);
            try {
                var quotaInsert = new ArrayList<Object[]>(packageQualified.size());
                var userIds = new ArrayList<Long>(packageQualified.size());
                for (var item : packageQualified) {
                    quotaInsert.add(new Object[]{campaign, item.intent().user(), item.intent().reservation()});
                    userIds.add(item.intent().user());
                }
                int[] quotaInsCounts = db.batchUpdate("""
                        INSERT INTO campaign_user_quota(campaign_id,user_id,reservation_id,status)
                        VALUES (?,?,?,'RESERVED') ON DUPLICATE KEY UPDATE version=version
                        """, quotaInsert);
                verifyNonNegativeBatch("campaign_user_quota.insertBatch", quotaInsCounts, quotaInsert.size());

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
                for (var item : packageQualified) {
                    var q = quotaMap.get(item.intent().user());
                    if (q == null) {
                        throw new BatchBusinessConflictException("QUOTA_MISSING");
                    }
                    if (q.reservation() != item.intent().reservation()) {
                        if ("SOLD".equals(q.status())) {
                            rejectBusiness(route, item.intent().reservation(), "ALREADY_PURCHASED");
                            continue;
                        }
                        if (!"RELEASED".equals(q.status())) {
                            rejectBusiness(route, item.intent().reservation(), "ALREADY_RESERVED");
                            continue;
                        }
                        rebuyUpdates.add(new Object[]{item.intent().reservation(), campaign, item.intent().user(), q.reservation()});
                    }
                    stockEligible.add(item);
                }
                if (!rebuyUpdates.isEmpty()) {
                    int[] rebuyChanged = db.batchUpdate("""
                            UPDATE campaign_user_quota SET reservation_id=?,status='RESERVED',version=version+1
                             WHERE campaign_id=? AND user_id=? AND reservation_id=? AND status='RELEASED'
                            """, rebuyUpdates);
                    LocalEvents.verifyExactOnes("campaign_user_quota.rebuyBatch", rebuyChanged, rebuyUpdates.size());
                }

                // 9. SINGLE conditional hotspot UPDATE for the M qualified items!
                if (!stockEligible.isEmpty()) {
                    long commonPkgId = id(stockEligible.get(0).snapshot().packageId());
                    long commonPkgVer = stockEligible.get(0).snapshot().packageVersion();
                    long commonPrice = stockEligible.get(0).snapshot().amountFen();
                    LocalDateTime minAcceptedAt = stockEligible.get(0).intent().acceptedAt();
                    LocalDateTime maxAcceptedAt = minAcceptedAt;
                    LocalDateTime minConfirmBy = stockEligible.get(0).intent().confirmBy();
                    for (var item : stockEligible) {
                        if (id(item.snapshot().packageId()) != commonPkgId
                                || item.snapshot().packageVersion() != commonPkgVer
                                || item.snapshot().amountFen() != commonPrice) {
                            throw new BatchBusinessConflictException("MIXED_PRICE_IN_BATCH");
                        }
                        if (item.intent().acceptedAt().isBefore(minAcceptedAt)) minAcceptedAt = item.intent().acceptedAt();
                        if (item.intent().acceptedAt().isAfter(maxAcceptedAt)) maxAcceptedAt = item.intent().acceptedAt();
                        if (item.intent().confirmBy().isBefore(minConfirmBy)) minConfirmBy = item.intent().confirmBy();
                    }

                    int count = stockEligible.size();
                    int changed = db.update("""
                            UPDATE campaign SET available=available-?
                             WHERE campaign_id=? AND package_id=? AND package_version=? AND price_fen=?
                               AND status='ACTIVE' AND start_at<=? AND end_at>? AND UTC_TIMESTAMP(3)<? AND available>=?
                            """, count, campaign, commonPkgId, commonPkgVer, commonPrice,
                            minAcceptedAt, maxAcceptedAt, minConfirmBy, count);
                    if (changed != 1 || Boolean.TRUE.equals(db.queryForObject("SELECT UTC_TIMESTAMP(3)>=?", Boolean.class, minConfirmBy))) {
                        // Never pick arbitrary winners on stock mismatch; roll back and evaluate via smaller/single transactions.
                        throw new BatchBusinessConflictException("STOCK_OR_WINDOW_CONFLICT");
                    }

                    // 10. Batch-insert campaign_reservation + campaign_stock_flow (strictly verified counts).
                    var batchRes = new ArrayList<CampaignReservations.BatchReservation>(count);
                    for (var item : stockEligible) {
                        batchRes.add(new CampaignReservations.BatchReservation(
                                item.intent().reservation(), item.intent().purchase(), item.intent().user(), item.intent().createBy()));
                    }
                    reservations.recordReservationsBatch(campaign, batchRes);
                }
            } finally {
                stockTimer.stop(meters.timer("ai.campaign.confirm.stock"));
            }
        }

        // 11. Batch-update campaign_intent -> CONFIRMED, projection tasks, Outbox CREATE, queue slots, and resolve REPLAY_PENDING.
        var confirmedResIds = new ArrayList<Long>(stockEligible.size());
        if (!stockEligible.isEmpty()) {
            var intentConfirmArgs = new ArrayList<Object[]>(stockEligible.size());
            var createEvents = new ArrayList<LocalEvents.BatchItem>(stockEligible.size());
            var bucketCounts = new HashMap<Integer, Integer>();
            int unbucketed = 0;
            for (var item : stockEligible) {
                var intent = item.intent();
                intentConfirmArgs.add(new Object[]{intent.reservation()});
                confirmedResIds.add(intent.reservation());
                createEvents.add(new LocalEvents.BatchItem(
                        item.item().event.purchaseNo(),
                        item.item().traceId,
                        new Create(item.item().event.purchaseNo(), Long.toString(intent.user()), "SECKILL",
                                item.snapshot(), item.item().event.reservationId(),
                                intent.createBy().toInstant(ZoneOffset.UTC)),
                        null));
                if (intent.bucket() == null) unbucketed++;
                else bucketCounts.merge(intent.bucket(), 1, Integer::sum);
            }
            int[] intentUpdated = db.batchUpdate("""
                    UPDATE campaign_intent SET state='CONFIRMED',next_check_at=NULL
                     WHERE reservation_id=? AND state='QUEUED'
                    """, intentConfirmArgs);
            LocalEvents.verifyExactOnes("campaign_intent.confirmBatch", intentUpdated, intentConfirmArgs.size());

            tasks.appendBatch(route, confirmedResIds, "CONFIRMED");
            messages.events().appendBatch(CREATE, createEvents);
            runtime.releaseQueueSlots(route, confirmedResIds, bucketCounts, unbucketed);
        }

        if (!resolvedReplayIds.isEmpty()) {
            exceptions.markResolvedIfReplayPending(GROUP, resolvedReplayIds);
        }

        var activeEventIds = activeQueued.stream().map(m -> m.eventId).toList();
        hook.beforeCommit(campaign, activeEventIds, List.copyOf(confirmedResIds));

        if (!stockEligible.isEmpty()) {
            int committedCount = stockEligible.size();
            var acceptedInstants = stockEligible.stream()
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
    }

    /**
     * Single-item transaction following the EXACT same lock/identity/terminal/fence/dedup order as confirmBatch.
     */
    private void confirmSingleInTx(long campaign, long expectedEpoch, LogicalItem item,
                                   boolean replayPending, GroupExecutionBudget groupBudget) {
        long reservation = id(item.event.reservationId());
        var route = runtime.share(campaign);
        var intent = db.query("""
                SELECT reservation_id,purchase_no,campaign_id,user_id,epoch,state,accepted_at,confirm_by,create_by,queue_bucket
                  FROM campaign_intent WHERE reservation_id=? AND campaign_id=? FOR UPDATE
                """, (r, i) -> new Intent(r.getLong(1), r.getLong(2), r.getLong(3), r.getLong(4), r.getLong(5), r.getString(6),
                r.getObject(7, LocalDateTime.class), r.getObject(8, LocalDateTime.class),
                r.getObject(9, LocalDateTime.class), r.getObject(10, Integer.class)), reservation, campaign)
                .stream().findFirst().orElseThrow(() -> new IsolatableDataException("IDENTITY_MISMATCH",
                        "Missing intent for reservation=" + reservation));
        groupBudget.observeConfirmBy(intent.confirmBy());
        if (intent.purchase() != id(item.event.purchaseNo()) || intent.epoch() != expectedEpoch) {
            throw new IsolatableDataException("IDENTITY_MISMATCH",
                    "Confirmation event does not match intent reservation=" + reservation);
        }

        boolean alreadyConsumed = Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM consumed_event WHERE consumer_group=? AND event_id=?)
                """, Boolean.class, GROUP, item.eventId));
        if (alreadyConsumed) {
            if ("QUEUED".equals(intent.state())) {
                meters.counter("ai.campaign.confirm.anomaly", "reason", "consumed_but_queued").increment();
                LOG.error("Consumed confirmation event still has QUEUED intent campaign={} event={} reservation={}",
                        campaign, item.eventId, reservation);
                throw new IsolatableDataException("CONSUMED_BUT_QUEUED",
                        "Consumed event still queued reservation=" + reservation);
            }
            if (replayPending) exceptions.markResolvedIfReplayPending(GROUP, List.of(item.eventId));
            return;
        }

        // Terminal old/current-epoch intent completes idempotently BEFORE fencing!
        if (!"QUEUED".equals(intent.state())) {
            insertSingleConsumedEvent(item.eventId);
            if (replayPending) exceptions.markResolvedIfReplayPending(GROUP, List.of(item.eventId));
            return;
        }

        // Apply runtime fence ONLY for QUEUED intents, BEFORE inserting consumed_event!
        if (route.mode() != CampaignRuntime.Mode.REDIS_MQ || route.epoch() != intent.epoch()
                || "REBUILDING".equals(route.state()) || "PREPARING".equals(route.state())) {
            throw new RejectedExecutionException("Campaign confirmation is fenced by runtime");
        }

        if (!insertSingleConsumedEvent(item.eventId)) {
            return;
        }
        confirmLockedQueuedIntent(route, intent, item.event, item.traceId, item.eventId);
        if (replayPending) exceptions.markResolvedIfReplayPending(GROUP, List.of(item.eventId));
    }

    private boolean insertSingleConsumedEvent(String eventId) {
        try {
            int changed = db.update("INSERT INTO consumed_event(consumer_group,event_id) VALUES (?,?)", GROUP, eventId);
            if (changed != 1) {
                throw new LocalEvents.BatchUpdateCountException("Single consumed_event insert returned count=" + changed);
            }
            return true;
        } catch (DuplicateKeyException duplicate) {
            return false;
        }
    }

    /** Direct single-event confirmation entry point retained for unit/integration callers (e.g., CampaignQueueTest). */
    void confirm(CampaignConfirm event, String trace) {
        long campaign = id(event.campaignId()), reservation = id(event.reservationId());
        var route = runtime.share(campaign);
        var intent = db.query("""
                SELECT reservation_id,purchase_no,campaign_id,user_id,epoch,state,accepted_at,confirm_by,create_by,queue_bucket
                  FROM campaign_intent WHERE reservation_id=? AND campaign_id=? FOR UPDATE
                """, (r, i) -> new Intent(r.getLong(1), r.getLong(2), r.getLong(3), r.getLong(4), r.getLong(5), r.getString(6),
                r.getObject(7, LocalDateTime.class), r.getObject(8, LocalDateTime.class),
                r.getObject(9, LocalDateTime.class), r.getObject(10, Integer.class)), reservation, campaign)
                .stream().findFirst().orElseThrow(() -> mismatch(event));
        if (intent.purchase() != id(event.purchaseNo()) || intent.epoch() != id(event.epoch())) throw mismatch(event);
        if (!"QUEUED".equals(intent.state())) return;
        if (route.mode() != CampaignRuntime.Mode.REDIS_MQ || route.epoch() != intent.epoch()
                || "REBUILDING".equals(route.state()) || "PREPARING".equals(route.state())) {
            throw new RejectedExecutionException("Campaign confirmation is fenced by runtime");
        }
        confirmLockedQueuedIntent(route, intent, event, trace, event.purchaseNo());
    }

    private void confirmLockedQueuedIntent(CampaignRuntime.Route route, Intent intent,
                                           CampaignConfirm event, String trace, String eventId) {
        long campaign = route.campaign();
        long reservation = intent.reservation();
        var now = db.queryForObject("SELECT UTC_TIMESTAMP(3)", LocalDateTime.class);
        if (!now.isBefore(intent.confirmBy())) {
            tasks.reject(route, reservation, "QUEUE_EXPIRED");
            return;
        }
        var snapshot = readSnapshot(event, intent, reservation);
        var timer = Timer.start(meters);
        try {
            stockTx.executeWithoutResult(status -> reservations.confirm(snapshot, intent.user(), intent.purchase(), reservation,
                    intent.acceptedAt(), intent.confirmBy(), intent.createBy()));
        } catch (CampaignReservations.Refused refused) {
            rejectBusiness(route, reservation, refused.getReason());
            return;
        } finally {
            timer.stop(meters.timer("ai.campaign.confirm.stock"));
        }
        requireOne(db.update("""
                UPDATE campaign_intent SET state='CONFIRMED',next_check_at=NULL
                 WHERE reservation_id=? AND state='QUEUED'
                """, reservation));
        tasks.appendNoLookup(route, reservation, "CONFIRMED");
        messages.events().append(CREATE, event.purchaseNo(), trace, new Create(event.purchaseNo(), Long.toString(intent.user()),
                "SECKILL", snapshot, event.reservationId(), intent.createBy().toInstant(ZoneOffset.UTC)), null);
        runtime.releaseQueueSlot(route, reservation, intent.bucket());
        hook.beforeCommit(campaign, List.of(eventId), List.of(reservation));
        Instant acceptedInstant = intent.acceptedAt().toInstant(ZoneOffset.UTC);
        TransactionSynchronizationManager.registerSynchronization(
                new TransactionSynchronization() {
                    private long beforeCommit;
                    @Override public void beforeCompletion() { beforeCommit = System.nanoTime(); }
                    @Override public void afterCommit() {
                        meters.timer("ai.campaign.confirm.commit").record(System.nanoTime() - beforeCommit, TimeUnit.NANOSECONDS);
                        meters.counter("ai.campaign.confirm.committed").increment();
                        long waitMillis = Math.max(0L, Duration.between(acceptedInstant, Instant.now()).toMillis());
                        meters.timer("ai.campaign.confirm.order.wait", "path", "single")
                                .record(waitMillis, TimeUnit.MILLISECONDS);
                    }
                });
    }

    private void rejectBusiness(CampaignRuntime.Route route, long reservation, String reason) {
        tasks.reject(route, reservation, reason);
        meters.counter("ai.campaign.confirm.rejected", "reason", reason).increment();
        if ("CAMPAIGN_SOLD_OUT".equals(reason)) {
            LOG.error("Redis hold exceeds MySQL stock campaign={} reservation={}", route.campaign(), reservation);
        }
    }

    private static void verifyNonNegativeBatch(String op, int[] counts, int expected) {
        if (counts == null || counts.length != expected) {
            throw new LocalEvents.BatchUpdateCountException(op + " length mismatch expected=" + expected
                    + " actual=" + (counts == null ? -1 : counts.length));
        }
        for (int i = 0; i < expected; i++) {
            if (counts[i] < 0) {
                throw new LocalEvents.BatchUpdateCountException(op + " unknown count=" + counts[i] + " at index=" + i);
            }
        }
    }

    private Snapshot readSnapshot(CampaignConfirm event, Intent intent, long reservation) {
        var purchase = db.query("""
                SELECT purchase_no,user_id,reservation_id,package_id,snapshot,admission_mode,order_type
                  FROM purchase_request WHERE purchase_no=?
                """, (r, i) -> new Purchase(r.getLong(1), r.getLong(2), r.getLong(3), r.getLong(4),
                r.getString(5), r.getString(6), r.getString(7)),
                intent.purchase()).stream().findFirst().orElseThrow(() -> new IsolatableDataException("IDENTITY_MISMATCH",
                "Missing purchase_request reservation=" + reservation));
        if (purchase.user() != intent.user() || purchase.reservation() != reservation
                || !"REDIS_MQ".equals(purchase.mode()) || !"SECKILL".equals(purchase.type())) {
            throw new IsolatableDataException("IDENTITY_MISMATCH", "Purchase mismatch reservation=" + reservation);
        }
        try {
            var snapshot = messages.json().readValue(purchase.snapshot(), Snapshot.class);
            if (snapshot == null || id(snapshot.packageId()) != purchase.product()
                    || !event.campaignId().equals(snapshot.campaignId())) {
                throw new IsolatableDataException("INVALID_SNAPSHOT", "Snapshot mismatch reservation=" + reservation);
            }
            return snapshot;
        } catch (JsonProcessingException | IllegalArgumentException invalid) {
            throw new IsolatableDataException("INVALID_SNAPSHOT", "Unparseable snapshot reservation=" + reservation);
        }
    }

    private IllegalStateException mismatch(CampaignConfirm event) {
        LOG.error("Campaign confirmation does not match durable purchase campaign={} purchase={} reservation={} epoch={}",
                event.campaignId(), event.purchaseNo(), event.reservationId(), event.epoch());
        return new IllegalStateException("Campaign confirmation does not match durable purchase");
    }
}
