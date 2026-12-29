package com.lingcanvas.ai.campaign;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

@Configuration(proxyBeanMethods=false)
class RecoveryScheduling {
    static final int BATCH_SIZE = 64;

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
        scheduler.setPoolSize(2);
        return scheduler;
    }

    @Bean
    ThreadPoolTaskScheduler campaignQueueScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setThreadNamePrefix("campaign-queue-");
        scheduler.setPoolSize(2);
        return scheduler;
    }

    @Bean
    ThreadPoolTaskScheduler campaignRebuildScheduler() {
        var scheduler=new ThreadPoolTaskScheduler();
        scheduler.setThreadNamePrefix("campaign-rebuild-");
        return scheduler;
    }

    @Bean
    ThreadPoolTaskScheduler campaignAdmissionScheduler() {
        var scheduler=new ThreadPoolTaskScheduler();
        scheduler.setThreadNamePrefix("campaign-admission-");
        return scheduler;
    }

    @Bean
    ThreadPoolTaskScheduler campaignProjectionScheduler(@Value("${ai.campaign.projection.workers:2}") int workers) {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setThreadNamePrefix("campaign-projection-");
        scheduler.setPoolSize(workers);
        return scheduler;
    }

    @Bean(destroyMethod="shutdownNow")
    ExecutorService reservationLookups() {
        return new ThreadPoolExecutor(8,8,0,TimeUnit.SECONDS,new ArrayBlockingQueue<>(BATCH_SIZE),
                new org.springframework.scheduling.concurrent.CustomizableThreadFactory("reservation-lookup-"));
    }
}
