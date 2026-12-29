package com.lingcanvas.ai.outbox;

import com.lingcanvas.ai.mq.RocketTransport;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.Locale;
import java.util.Map;
import org.apache.rocketmq.client.apis.ClientException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Configuration(proxyBeanMethods = false)
@EnableScheduling
public class OutboxConfiguration {
    @Bean
    RocketTransport rocketTransport(@Value("${ai.rocketmq.endpoints}") String endpoints,
                                    @Value("${ai.rocketmq.tls:false}") boolean tls, Environment env) throws ClientException {
        return new RocketTransport(endpoints, tls, group -> env.getProperty("ai.rocketmq.consumer-threads." + group,
                Integer.class, env.getProperty("AI_MQ_THREADS_" + group.toUpperCase(Locale.ROOT).replace('-', '_'),
                        Integer.class, 0)));
    }

    @Bean(destroyMethod = "close")
    OutboxRelay outboxRelay(JdbcTemplate jdbc, PlatformTransactionManager manager, RocketTransport transport,
                            ObjectProvider<OutboxDeadlines> deadlines, ObjectProvider<MeterRegistry> meters,
                            @Value("${ai.outbox.senders:1}") int senders,
                            @Value("${ai.outbox.db-operations:1}") int dbOperations,
                            @Value("${ai.outbox.purchase-batch:1}") int purchaseBatch,
                            @Value("${spring.application.name:other}") String applicationName) {
        return new OutboxRelay(jdbc, new TransactionTemplate(manager), transport,
                deadlines.getIfAvailable(() -> keys -> Map.of()), meters.getIfAvailable(SimpleMeterRegistry::new),
                senders, dbOperations, purchaseBatch, applicationName);
    }

    @Bean
    LocalEvents localEvents(JdbcTemplate jdbc, ObjectMapper mapper, OutboxRelay relay,
                            PlatformTransactionManager manager) {
        return new LocalEvents(jdbc, mapper, relay, new TransactionTemplate(manager));
    }

    @Bean
    OutboxBacklogMetrics outboxBacklogMetrics(JdbcTemplate jdbc, ObjectProvider<MeterRegistry> meters,
                                              @Value("${spring.application.name:other}") String applicationName) {
        return new OutboxBacklogMetrics(jdbc, meters.getIfAvailable(SimpleMeterRegistry::new), applicationName);
    }
}
