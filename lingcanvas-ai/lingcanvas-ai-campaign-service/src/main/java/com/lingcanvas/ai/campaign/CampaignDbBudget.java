package com.lingcanvas.ai.campaign;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.util.Map;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import static org.springframework.http.HttpStatus.TOO_MANY_REQUESTS;

@Component
class CampaignDbBudget {
    enum Work { ADMISSION, DETAIL, CATALOG, TERMINAL, QUEUE, CONFIRM, PRESSURE }

    private final Map<Work, Semaphore> permits;
    private final Semaphore replay;
    private final MeterRegistry meters;
    private final long waitMs;

    CampaignDbBudget(MeterRegistry meters, @Value("${spring.datasource.hikari.maximum-pool-size:5}") int pool,
                     @Value("${AI_CAMPAIGN_REPLAY_READS:1}") int replayReads,
                     @Value("${ai.outbox.db-operations:1}") int relayReads,
                     @Value("${AI_CAMPAIGN_DB_WAIT_MS:100}") long waitMs) {
        boolean expanded = pool >= 16;
        int background = expanded ? 2 : 1;
        if (pool < 5 || replayReads < 1 || replayReads > background || relayReads < 1
                || relayReads > background || waitMs < 0) {
            throw new IllegalArgumentException("Campaign database budgets exceed the configured pool");
        }
        this.meters = meters;
        this.waitMs = waitMs;
        // The five-connection pool reserves detail, terminal, Relay and pressure separately.
        // Cold replay and purchase writes use the remaining foreground connection in turn.
        int admissionLimit = expanded ? Math.min(4,pool-9-replayReads-relayReads) : 1;
        var admission = new Semaphore(admissionLimit, true);
        replay = pool==5 ? admission : new Semaphore(replayReads,true);
        permits = Map.of(Work.ADMISSION, admission, Work.DETAIL, new Semaphore(1, true),
                Work.CATALOG, expanded ? new Semaphore(1, true) : admission,
                Work.TERMINAL, new Semaphore(background, true),
                Work.QUEUE, expanded ? new Semaphore(1,true) : admission,
                Work.CONFIRM, expanded ? new Semaphore(3,true) : admission,
                Work.PRESSURE, new Semaphore(1,true));
    }

    Semaphore replayPermit() { return replay; }

    <T> T call(Work work, Supplier<T> operation) {
        try {
            return runWithPermit(work,operation);
        } catch (RejectedExecutionException busy) {
            throw new ResponseStatusException(TOO_MANY_REQUESTS,"CAMPAIGN_BUSY",busy);
        }
    }

    void terminal(Runnable operation) {
        runWithPermit(Work.TERMINAL, () -> {
            operation.run();
            return null;
        });
    }

    <T> T runWithPermit(Work work, Supplier<T> operation) {
        Semaphore permit = permits.get(work);
        String group = work.name();
        var waiting = Timer.start(meters);
        boolean acquired;
        try {
            acquired = permit.tryAcquire(waitMs,TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new RejectedExecutionException(interrupted);
        } finally {
            waiting.stop(meters.timer("ai.campaign.db.wait","work",group));
        }
        if (!acquired) {
            meters.counter("ai.campaign.db.busy","work",group).increment();
            throw new RejectedExecutionException("Campaign database budget exhausted");
        }
        try {
            return operation.get();
        } finally {
            permit.release();
        }
    }
}
