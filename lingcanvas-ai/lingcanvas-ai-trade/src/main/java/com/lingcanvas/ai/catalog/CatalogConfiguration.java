package com.lingcanvas.ai.catalog;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lingcanvas.ai.mq.RocketTransport;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.util.Map;
import org.apache.rocketmq.client.apis.ClientException;
import org.apache.rocketmq.client.apis.consumer.FilterExpression;
import org.apache.rocketmq.client.apis.consumer.PushConsumer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

@Configuration(proxyBeanMethods = false)
public class CatalogConfiguration {
    private LettuceConnectionFactory dedicated;

    @Bean
    CatalogCache catalogCache(ObjectMapper json, StringRedisTemplate existing,
            @Value("${AI_CATALOG_CACHE_ENABLED:false}") boolean enabled,
            @Value("${AI_CATALOG_REDIS_HOST:}") String host,
            @Value("${AI_CATALOG_REDIS_PORT:6379}") int port,
            @Value("${AI_ENV:local}") String environment) {
        if (!enabled) return CatalogCache.disabled();
        // Campaign's default connection is reserved for its admission bucket.
        if (!host.isBlank()) {
            var client = LettuceClientConfiguration.builder().commandTimeout(Duration.ofMillis(250)).build();
            dedicated = new LettuceConnectionFactory(new RedisStandaloneConfiguration(host, port), client);
            dedicated.afterPropertiesSet();
            existing = new StringRedisTemplate(dedicated);
        }
        return new CatalogCache(existing, json, environment);
    }

    @PreDestroy
    void close() {
        if (dedicated != null) dedicated.destroy();
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(name = "AI_CATALOG_CACHE_ENABLED", havingValue = "true")
    PushConsumer catalogChanges(RocketTransport transport, CatalogCache cache, ObjectMapper json,
            @Value("${spring.application.name}") String application, @Value("${AI_ENV:local}") String environment)
            throws ClientException {
        String service = switch (application) {
            case "lingcanvas-ai-creation-service" -> "creation";
            case "lingcanvas-ai-campaign-service" -> "campaign";
            default -> throw new IllegalStateException("Unsupported catalog owner");
        };
        var cdc = new CatalogCdc(json, cache, "ai_" + service + "_db");
        return transport.subscribe("lc-" + environment + "-catalog-" + service,
                Map.of("ai-catalog-cdc", FilterExpression.SUB_ALL), message -> {
                    var buffer = message.getBody();
                    byte[] body = new byte[buffer.remaining()];
                    buffer.get(body);
                    return cdc.consume(body);
                });
    }
}
