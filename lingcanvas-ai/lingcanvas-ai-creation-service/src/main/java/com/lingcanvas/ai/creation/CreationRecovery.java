package com.lingcanvas.ai.creation;

import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
class CreationRecovery {
    private static final Logger LOG = LoggerFactory.getLogger(CreationRecovery.class);
    private final CreationWorkerPool receipts = new CreationWorkerPool("creation-receipt-recovery", 1, 1);
    private final CreationWorkerPool isolation = new CreationWorkerPool("creation-channel-recovery", 1, 1);
    private final WanAttempts attempts;
    private final WanIsolation channel;

    CreationRecovery(WanAttempts attempts, WanIsolation channel, MeterRegistry metrics) {
        this.attempts = attempts;
        this.channel = channel;
        receipts.bindMetrics(metrics);
        isolation.bindMetrics(metrics);
    }

    @Scheduled(fixedDelay = 15000)
    void reconcileReceipts() {
        receipts.execute(() -> run(attempts::reviewExpiredSubmissions));
    }

    @Scheduled(fixedDelayString = "${ai.creation.isolation-scan-ms:15000}")
    void checkIsolatedAttempts() {
        isolation.execute(() -> run(channel::scan));
    }

    private void run(Runnable check) {
        try {
            check.run();
        } catch (RuntimeException failure) {
            LOG.warn("Creation recovery scan failed, will retry", failure);
        }
    }

    @PreDestroy
    void stop() throws InterruptedException {
        receipts.shutdown();
        isolation.shutdown();
        try {
            receipts.awaitTermination(5, TimeUnit.SECONDS);
            isolation.awaitTermination(5, TimeUnit.SECONDS);
        } finally {
            receipts.shutdownNow();
            isolation.shutdownNow();
        }
    }
}
