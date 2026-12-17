package com.lingcanvas.ai.creation;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class CreationWorkerPoolTest {
    @Test
    void saturatedPoolDefersWakeupWithoutRunningOnTheCaller() throws Exception {
        var pool = new CreationWorkerPool("test-recovery", 1, 1);
        var release = new CountDownLatch(1);
        var started = new CountDownLatch(1);
        var queued = new CountDownLatch(1);
        var rejectedRan = new AtomicBoolean();
        var registry = new SimpleMeterRegistry();
        try {
            pool.bindMetrics(registry);
            pool.execute(() -> {
                started.countDown();
                try {
                    release.await();
                } catch (InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                }
            });
            assertTrue(started.await(5, TimeUnit.SECONDS));
            pool.execute(queued::countDown);
            pool.execute(() -> rejectedRan.set(true));
            assertEquals(1, registry.get("creation.executor.deferred").functionCounter().count());
            assertEquals(1, registry.get("executor.queued").gauge().value());
            release.countDown();
            assertTrue(queued.await(5, TimeUnit.SECONDS));
            assertFalse(rejectedRan.get());
        } finally {
            release.countDown();
            pool.shutdownNow();
            registry.close();
        }
    }

    @Test
    void legacyAndUnrecognizedFailureCodesUseThePublicFallback() {
        assertEquals(TaskFailure.UNKNOWN_FAILURE, TaskFailure.forTask("FAILED", null));
        assertEquals(TaskFailure.UNKNOWN_FAILURE, TaskFailure.forTask("FAILED", "UNRECOGNIZED"));
        assertEquals(TaskFailure.PROVIDER_REJECTED, TaskFailure.forTask("FAILED", "PROVIDER_REJECTED"));
        assertNull(TaskFailure.forTask("CANCELLED", null));
    }
}
