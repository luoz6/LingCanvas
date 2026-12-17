package com.lingcanvas.ai.creation;

import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.binder.jvm.ExecutorServiceMetrics;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/** Wake-ups are replaceable. The next scan can find every job that has not been claimed. */
final class CreationWorkerPool extends ThreadPoolExecutor {
    private final AtomicLong deferred = new AtomicLong();
    private final String name;
    private volatile Timer queueWait;

    CreationWorkerPool(String name, int workers, int capacity) {
        super(workers, workers, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(capacity),
                task -> new Thread(task, name));
        this.name = name;
        setRejectedExecutionHandler((task, pool) -> {
            if (!pool.isShutdown()) deferred.incrementAndGet();
        });
    }

    void bindMetrics(MeterRegistry registry) {
        new ExecutorServiceMetrics(this, name, Tags.empty()).bindTo(registry);
        FunctionCounter.builder("creation.executor.deferred", deferred, AtomicLong::get)
                .tag("name", name).register(registry);
        queueWait = registry.timer("creation.executor.queue.wait", "name", name);
    }

    @Override
    public void execute(Runnable task) {
        long submitted = System.nanoTime();
        super.execute(() -> {
            Timer timer = queueWait;
            if (timer != null) timer.record(System.nanoTime() - submitted, TimeUnit.NANOSECONDS);
            task.run();
        });
    }
}
