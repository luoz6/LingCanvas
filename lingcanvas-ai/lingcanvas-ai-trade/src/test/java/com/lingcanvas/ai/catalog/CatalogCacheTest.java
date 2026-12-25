package com.lingcanvas.ai.catalog;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;

import static com.lingcanvas.ai.catalog.CatalogCache.Kind.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.apache.rocketmq.client.apis.consumer.ConsumeResult.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class CatalogCacheTest {
    private static final String KEY = "lc:test:catalog:v1:{packages}";
    private static final TypeReference<List<String>> TYPE = new TypeReference<>() {};
    private final ObjectMapper json = new ObjectMapper();
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    @SuppressWarnings("unchecked")
    private final ValueOperations<String, String> values = mock(ValueOperations.class);
    private final AtomicLong clock = new AtomicLong();
    private final CatalogCache cache = new CatalogCache(redis, json, "test", clock::get);
    private final CatalogCdc campaign = new CatalogCdc(json, cache, "ai_campaign_db");

    CatalogCacheTest() {
        when(redis.opsForValue()).thenReturn(values);
    }

    private byte[] event(String database, String table, String type) {
        return ("""
                {"database":"%s","table":"%s","type":"%s","data":[{"version":1}]}
                """).formatted(database,table,type).getBytes(UTF_8);
    }

    @ParameterizedTest
    @CsvSource({"ai_campaign_db,ai_application,applications,INSERT",
            "ai_campaign_db,application_model,applications,DELETE",
            "ai_campaign_db,credit_package,packages,UPDATE",
            "ai_creation_db,creation_template,templates,UPDATE",
            "ai_creation_db,template_head,templates,INSERT"})
    void duplicateEventsOnlyEvictTheAffectedCollection(String db, String table, String collection, String op) {
        var consumer = new CatalogCdc(json, cache, db);
        var payload = event(db, table, op);
        assertEquals(SUCCESS, consumer.consume(payload));
        assertEquals(SUCCESS, consumer.consume(payload));
        String key = "lc:test:catalog:v1:{" + collection + "}";
        verify(redis, times(2)).delete(List.of(key, key + ":loading"));
        verify(redis, times(2)).convertAndSend("lc:test:catalog:v1:evict",
                cache.instanceId() + ":" + collection.toUpperCase(Locale.ROOT));
        verifyNoMoreInteractions(redis);
    }

    @Test
    void untrustedAndOtherServiceEventsCannotEvictKeys() {
        assertEquals(FAILURE, campaign.consume("bad".getBytes(UTF_8)));
        assertEquals(FAILURE, campaign.consume("{}".getBytes(UTF_8)));
        assertEquals(SUCCESS, campaign.consume(event("ai_campaign_db", "campaign", "UPDATE")));
        assertEquals(SUCCESS, campaign.consume(event("ai_creation_db", "template_head", "UPDATE")));
        verifyNoInteractions(redis);
    }

    @Test
    void localHitThenRedisFailureOnEvictionDropsLocalAndAsksForRedelivery() {
        when(redis.execute(CatalogCache.READ, List.of(KEY))).thenReturn(List.of("[\"old\"]", 25000L))
                .thenReturn(List.of("[\"new\"]", 25000L));
        assertEquals(List.of("old"), cache.list(PACKAGES, TYPE, () -> fail("unexpected SQL")));
        assertEquals(List.of("old"), cache.list(PACKAGES, TYPE, () -> fail("unexpected SQL")));
        when(redis.delete(List.of(KEY, KEY + ":loading"))).thenThrow(new RedisConnectionFailureException("offline"));
        assertEquals(FAILURE, campaign.consume(event("ai_campaign_db", "credit_package", "UPDATE")));
        assertEquals(List.of("new"), cache.list(PACKAGES, TYPE, () -> fail("unexpected SQL")));
        verify(redis, times(2)).execute(CatalogCache.READ, List.of(KEY));
    }

    @Test
    void redisOutageFallsBackToDatabaseAndDoesNotHideSqlErrors() {
        when(redis.execute(CatalogCache.READ, List.of(KEY))).thenThrow(new RedisConnectionFailureException("offline"));
        assertThrows(IllegalStateException.class, () -> cache.list(PACKAGES, TYPE, () -> { throw new IllegalStateException(); }));
        assertEquals(List.of("db"), cache.list(PACKAGES, TYPE, () -> List.of("db")));
    }

    @Test
    @SuppressWarnings("unchecked")
    void revokedLeaseNeverPopulatesEitherCacheWithOldSnapshot() {
        when(values.setIfAbsent(eq(KEY + ":loading"), anyString(), eq(Duration.ofSeconds(5)))).thenReturn(true);
        when(redis.execute(any(RedisScript.class), eq(List.of(KEY, KEY + ":loading")),
                anyString(), anyString(), anyString())).thenReturn(0L);
        AtomicInteger calls = new AtomicInteger();
        assertEquals(List.of("new"), cache.list(PACKAGES, TYPE,
                () -> List.of(calls.incrementAndGet() == 1 ? "old" : "new")));
        assertEquals(2, calls.get());
        when(redis.execute(CatalogCache.READ, List.of(KEY))).thenReturn(List.of("[\"latest\"]", 25000L));
        assertEquals(List.of("latest"), cache.list(PACKAGES, TYPE, () -> fail("unexpected SQL")));
    }

    @ParameterizedTest
    @CsvSource({"APPLICATIONS,5000", "TEMPLATES,2000", "PACKAGES,500"})
    void localHitsNeverExtendTheBusinessDeadline(CatalogCache.Kind kind, long ttlMillis) {
        when(redis.execute(eq(CatalogCache.READ), anyList())).thenReturn(List.of("[\"old\"]", 20000L))
                .thenReturn(List.of("[\"new\"]", 20000L));
        assertEquals(List.of("old"), cache.list(kind, TYPE, () -> fail("unexpected SQL")));
        clock.set(Duration.ofMillis(ttlMillis - 1).toNanos());
        assertEquals(List.of("old"), cache.list(kind, TYPE, () -> fail("unexpected SQL")));
        clock.set(Duration.ofMillis(ttlMillis).toNanos());
        assertEquals(List.of("new"), cache.list(kind, TYPE, () -> fail("unexpected SQL")));
    }

    @Test
    void nearlyExpiredRedisValueCannotGetAnotherFullLocalLifetime() {
        when(redis.execute(CatalogCache.READ, List.of(KEY))).thenAnswer(call -> {
            clock.addAndGet(Duration.ofMillis(30).toNanos());
            return List.of("[\"old\"]", 80L);
        }).thenReturn(List.of("[\"new\"]", 26000L));
        assertEquals(List.of("old"), cache.list(PACKAGES, TYPE, () -> fail("unexpected SQL")));
        clock.set(Duration.ofMillis(80).toNanos());
        assertEquals(List.of("new"), cache.list(PACKAGES, TYPE, () -> fail("unexpected SQL")));
    }

    @Test
    void shortLivedEmptyResultsAndDatabaseFallbackExpireBeforeTheRegularLocalDeadline() {
        when(redis.execute(eq(CatalogCache.READ), anyList())).thenReturn(List.of("[]", 5000L))
                .thenThrow(new RedisConnectionFailureException("offline"))
                .thenReturn(List.of("[\"restored\"]", 240000L));
        assertTrue(cache.list(APPLICATIONS, TYPE, () -> fail("unexpected SQL")).isEmpty());
        clock.set(Duration.ofMillis(500).toNanos());
        assertEquals(List.of("db"), cache.list(APPLICATIONS, TYPE, () -> List.of("db")));
        clock.set(Duration.ofMillis(1500).toNanos());
        assertEquals(List.of("restored"), cache.list(APPLICATIONS, TYPE, () -> fail("unexpected SQL")));
    }

    @Test
    void broadcastEvictionEvictsRemoteReplicaLocalCacheAndSkipsSelfEcho() {
        String appKey = "lc:test:catalog:v1:{applications}";
        when(redis.execute(CatalogCache.READ, List.of(appKey)))
                .thenReturn(List.of("[\"v1\"]", 250000L))
                .thenReturn(List.of("[\"v2\"]", 250000L))
                .thenReturn(List.of("[\"v3\"]", 250000L));
        assertEquals(List.of("v1"), cache.list(APPLICATIONS, TYPE, () -> fail("unexpected SQL")));

        cache.onEvictMessage(cache.instanceId() + ":APPLICATIONS");
        cache.onEvictMessage(null);
        cache.onEvictMessage("   ");
        cache.onEvictMessage("other-node:UNKNOWN");
        assertEquals(List.of("v1"), cache.list(APPLICATIONS, TYPE, () -> fail("unexpected SQL")));

        cache.onEvictMessage("other-node:APPLICATIONS");
        assertEquals(List.of("v2"), cache.list(APPLICATIONS, TYPE, () -> fail("unexpected SQL")));

        cache.onEvictMessage("APPLICATIONS");
        assertEquals(List.of("v3"), cache.list(APPLICATIONS, TYPE, () -> fail("unexpected SQL")));
        verify(redis, times(3)).execute(CatalogCache.READ, List.of(appKey));
    }

    @Test
    void broadcastFailureDoesNotBlockEvictionOrFailConsumption() {
        when(redis.execute(CatalogCache.READ, List.of(KEY)))
                .thenReturn(List.of("[\"old\"]", 25000L))
                .thenReturn(List.of("[\"new\"]", 25000L));
        doThrow(new RedisConnectionFailureException("pubsub offline"))
                .when(redis).convertAndSend(eq("lc:test:catalog:v1:evict"), anyString());
        assertEquals(List.of("old"), cache.list(PACKAGES, TYPE, () -> fail("unexpected SQL")));
        assertEquals(SUCCESS, campaign.consume(event("ai_campaign_db", "credit_package", "UPDATE")));
        assertEquals(List.of("new"), cache.list(PACKAGES, TYPE, () -> fail("unexpected SQL")));
        verify(redis).delete(List.of(KEY, KEY + ":loading"));
        verify(redis, times(2)).execute(CatalogCache.READ, List.of(KEY));
    }
}
