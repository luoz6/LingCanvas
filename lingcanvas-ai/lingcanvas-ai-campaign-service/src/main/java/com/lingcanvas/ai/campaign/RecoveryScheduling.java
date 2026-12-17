package com.lingcanvas.ai.campaign;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

@Configuration(proxyBeanMethods=false)
class RecoveryScheduling {
    static final int BATCH_SIZE = 16;

    @Bean
    ThreadPoolTaskScheduler taskScheduler() {
        var scheduler=new ThreadPoolTaskScheduler();
        scheduler.setThreadNamePrefix("campaign-scheduled-");
        return scheduler;
    }

    @Bean
    ThreadPoolTaskScheduler reservationScheduler() {
        var scheduler=new ThreadPoolTaskScheduler();
        scheduler.setThreadNamePrefix("reservation-scan-");
        return scheduler;
    }

    @Bean(destroyMethod="shutdownNow")
    ExecutorService reservationLookups() {
        return new ThreadPoolExecutor(8,8,0,TimeUnit.SECONDS,new ArrayBlockingQueue<>(BATCH_SIZE),
                new org.springframework.scheduling.concurrent.CustomizableThreadFactory("reservation-lookup-"));
    }
}
