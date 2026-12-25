package com.lingcanvas.ai.catalog;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import static com.lingcanvas.ai.catalog.CatalogCache.Kind.APPLICATIONS;
import static com.lingcanvas.ai.catalog.CatalogCache.Kind.PACKAGES;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "AI_CATALOG_REDIS_TEST", matches = "true")
class CatalogRedisTest {
    private static final LettuceConnectionFactory CONNECTION = new LettuceConnectionFactory("127.0.0.1", 16389);
    private static final TypeReference<List<Price>> TYPE = new TypeReference<>() {};
    private final String environment = UUID.randomUUID().toString();
    private final String key = "lc:" + environment + ":catalog:v1:{packages}";
    private final StringRedisTemplate redis = new StringRedisTemplate(CONNECTION);
    private final CatalogCache first = new CatalogCache(redis, new ObjectMapper(), environment);
    private final CatalogCache second = new CatalogCache(redis, new ObjectMapper(), environment);
    private record Price(long fen) {}

    @BeforeAll static void setup() { CONNECTION.afterPropertiesSet(); }
    @AfterAll static void stop() { CONNECTION.destroy(); }
    @AfterEach void cleanup() {
        for (var kind : CatalogCache.Kind.values()) first.invalidate(kind);
    }

    @Test
    void coldLoadIsSharedAcrossNodesAndExpiresWithoutSliding() {
        var prices = List.of(new Price(990));
        assertEquals(prices, first.list(PACKAGES, TYPE, () -> prices));
        assertEquals(prices, second.list(PACKAGES, TYPE, () -> fail("expected Redis hit")));
        long expiry = redis.getExpire(key);
        assertTrue(expiry >= 23 && expiry <= 30);
        assertFalse(redis.hasKey(key + ":loading"));
        second.invalidate(PACKAGES);
        assertFalse(redis.hasKey(key));
        assertEquals(List.of(), second.list(PACKAGES, TYPE, List::of));
        assertTrue(redis.getExpire(key) <= 5 && redis.getExpire(key) > 0);
    }

    @ParameterizedTest
    @CsvSource({"APPLICATIONS,applications,240,300", "TEMPLATES,templates,90,120", "PACKAGES,packages,24,30"})
    void actualRedisExpiryIsBoundedByCatalogKind(CatalogCache.Kind kind, String suffix, int min, int max) {
        String redisKey = "lc:" + environment + ":catalog:v1:{" + suffix + "}";
        var prices = List.of(new Price(1290));
        first.list(kind, TYPE, () -> prices);
        long seconds = redis.getExpire(redisKey);
        assertTrue(seconds >= min - 1 && seconds <= max, "unexpected Redis TTL " + seconds);
        redis.expire(redisKey, Duration.ofSeconds(3));
        assertEquals(prices, second.list(kind, TYPE, () -> fail("expected shared hit")));
        assertTrue(redis.getExpire(redisKey) <= 3, "reads must not renew Redis TTL");
    }

    @Test
    void committingDuringDatabaseReadFencesTheOldWriterEvenWhenAnotherNodeAlreadyRefilled() {
        AtomicInteger loads = new AtomicInteger();
        var current = List.of(new Price(1290));
        var response = first.list(PACKAGES, TYPE, () -> {
            if (loads.incrementAndGet() > 1) return current;
            second.invalidate(PACKAGES);
            second.list(PACKAGES, TYPE, () -> current);
            return List.of(new Price(990));
        });
        assertEquals(current, response);
        assertEquals(2, loads.get());
        assertEquals(current, first.list(PACKAGES, TYPE, () -> fail("missing second node fill")));
    }

    @Test
    void persistentKeysAreNeverServedAsFreshCatalogEntries() {
        redis.opsForValue().set(key, "[{\"fen\":990}]");
        assertEquals(List.of(new Price(5)), first.list(PACKAGES, TYPE, () -> List.of(new Price(5))));
        assertTrue(redis.getExpire(key) > 0);
    }

    @Test
    void failedQueryReleasesLeaseAndCorruptPayloadCanBeRebuilt() {
        redis.opsForValue().set(key, "invalid", Duration.ofSeconds(20));
        assertThrows(IllegalStateException.class, () -> first.list(PACKAGES, TYPE,
                () -> { throw new IllegalStateException("sql failed"); }));
        assertFalse(redis.hasKey(key + ":loading"));
        assertFalse(redis.hasKey(key));
        assertEquals(List.of(new Price(5)), second.list(PACKAGES, TYPE, () -> List.of(new Price(5))));
    }

    @Test
    void invalidationBroadcastsAcrossReplicasOverRedisPubSub() throws Exception {
        var container = new CatalogConfiguration().catalogEvictionListener(second);
        container.afterPropertiesSet();
        container.start();
        try {
            long subscribeDeadline = System.nanoTime() + Duration.ofSeconds(2).toNanos();
            while (!container.isRunning() && System.nanoTime() < subscribeDeadline) {
                Thread.sleep(20);
            }
            Thread.sleep(100);

            var initial = List.of(new Price(990));
            var updated = List.of(new Price(1290));
            assertEquals(initial, first.list(APPLICATIONS, TYPE, () -> initial));
            assertEquals(initial, second.list(APPLICATIONS, TYPE, () -> fail("expected Redis hit")));

            first.invalidate(APPLICATIONS);

            long evictDeadline = System.nanoTime() + Duration.ofSeconds(2).toNanos();
            List<Price> observed = initial;
            while (System.nanoTime() < evictDeadline) {
                observed = second.list(APPLICATIONS, TYPE, () -> updated);
                if (updated.equals(observed)) break;
                Thread.sleep(25);
            }
            assertEquals(updated, observed, "second replica should evict L1 via Redis Pub/Sub before 5s TTL");
        } finally {
            container.destroy();
        }
    }
}
