package com.lingcanvas.ai.creation;

import com.lingcanvas.ai.trade.TradeMessages;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import java.security.MessageDigest;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import org.apache.rocketmq.client.apis.ClientException;
import org.apache.rocketmq.client.apis.consumer.PushConsumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import static com.lingcanvas.ai.trade.Trade.*;

@Component
class TaskDispatcher {
    private static final Logger LOG = LoggerFactory.getLogger(TaskDispatcher.class);
    private final TaskQueue queue;
    private final WanAttempts wan;
    private final DemoImageGenerator generator;
    private final PrivateAssetStore store;
    private final CreationWorkerPool pool;
    private final ConcurrentHashMap<TaskQueue.Claim,Long> active = new ConcurrentHashMap<>();

    TaskDispatcher(TaskQueue queue, DemoImageGenerator generator, PrivateAssetStore store, WanAttempts wan,
                   @Value("${ai.creation.workers}") int workers) {
        this.queue = queue;
        this.wan = wan;
        this.generator = generator;
        this.store = store;
        // Only wake-ups are coalesced. Unclaimed tasks remain durable in MySQL.
        pool = new CreationWorkerPool("creation-worker", workers, workers);
    }

    @Autowired
    void bindMetrics(MeterRegistry metrics) {
        pool.bindMetrics(metrics);
    }

    @Bean(destroyMethod = "close")
    PushConsumer readyConsumer(TradeMessages messages) throws ClientException {
        return messages.listen("task-dispatch", READY, TaskReady.class, (event, trace) ->
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override public void afterCommit() { wake(); }
                }));
    }

    @PreDestroy
    void stop() throws InterruptedException {
        pool.shutdown();
        if (!pool.awaitTermination(15, TimeUnit.SECONDS)) pool.shutdownNow();
    }

    @Scheduled(fixedDelayString = "${ai.creation.scan-ms:1500}")
    void wake() {
        for (int i = 0; i < pool.getCorePoolSize(); i++) pool.execute(this::drain);
    }

    @TransactionalEventListener
    void released(TaskQueue.SlotReleased event) {
        wake();
    }

    private void drain() {
        try {
            while (!pool.isShutdown()) {
                if (!dispatchNext()) return;
                // Recheck the backlog immediately after releasing a slot.
            }
        } catch (RuntimeException failure) {
            LOG.error("Creation worker interrupted, check pending attempts", failure);
        }
    }

    boolean dispatchNext() {
        TaskQueue.Claim c = queue.next();
        if (c == null) return false;
        active.put(c,System.nanoTime());
        try {
            return execute(c);
        } finally {
            active.remove(c);
        }
    }

    @Scheduled(fixedDelay = 25000)
    void heartbeat() {
        active.forEach((claim,start) -> {
            // Bound renewals even if an I/O call never returns. A new claim gets its own deadline.
            if (pool.isShutdown() || System.nanoTime()-start >= TimeUnit.MINUTES.toNanos(5)) return;
            try {
                if (!queue.renew(claim)) active.remove(claim,start);
            } catch (RuntimeException failed) {
                LOG.warn("Heartbeat failed for attempt {}",claim.attempt());
            }
        });
    }

    private boolean execute(TaskQueue.Claim c) {
        if (c.provider()==402 && !c.delivering()) {
            if (c.upstream()==null) wan.submit(c);
            else if (wan.poll(c)) deliver(c);
            return true;
        }
        if (!c.delivering()) {
            byte[] png;
            byte[] digest;
            try {
                png = generator.render(c.provider(),c.prompt());
                ImagePayload.checkSize(png.length);
                digest = sha256(png);
            } catch (Exception failed) {
                LOG.warn("Local rendering failed for {}", c.task(), failed);
                queue.generationFailed(c);
                return true;
            }
            if (!queue.stage(c, png, digest)) return true;
        }
        deliver(c);
        return true;
    }

    static byte[] sha256(byte[] png) {
        try { return MessageDigest.getInstance("SHA-256").digest(png); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    private void deliver(TaskQueue.Claim c) {
        var output = queue.output(c);
        if (output == null && c.provider()==402 && wan.download(c)) output = queue.output(c);
        if (output == null) return;
        if (!output.verified()) {
            try {
                store.ensureUploaded(c.key(), output.png(), output.digest());
            } catch (Exception failed) {
                LOG.warn("Delivery {} failed for task {} ({})", output.failures()+1, c.task(),
                        failed.getClass().getSimpleName());
                if (output.failures() < 4) queue.retryDelivery(c, 2 << output.failures());
                else queue.failClaim(c, "DELIVERING", TaskFailure.DELIVERY_FAILED);
                return;
            }
            if (!queue.verified(c)) return;
        }
        // A settlement rollback leaves the verified output available to the next lease holder.
        queue.finish(c, "DELIVERING", output.digest());
    }
}
