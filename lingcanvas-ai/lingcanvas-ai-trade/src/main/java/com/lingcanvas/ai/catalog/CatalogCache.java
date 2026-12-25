package com.lingcanvas.ai.catalog;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Expiry;
import com.github.benmanes.caffeine.cache.Ticker;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

/** Only public unfiltered lists. Never use this path for stock, authorization or transaction quotes. */
public final class CatalogCache {
    public enum Kind {
        // Local replica lifetime, then Redis fallback window in seconds if CDC is delayed.
        APPLICATIONS(Duration.ofSeconds(5), 240, 300),
        PACKAGES(Duration.ofMillis(500), 24, 30),
        TEMPLATES(Duration.ofSeconds(2), 90, 120);

        final Duration localTtl;
        final int minSeconds;
        final int maxSeconds;

        Kind(Duration localTtl, int minSeconds, int maxSeconds) {
            this.localTtl = localTtl;
            this.minSeconds = minSeconds;
            this.maxSeconds = maxSeconds;
        }

        int redisSeconds(boolean empty) {
            return empty ? 5 : ThreadLocalRandom.current().nextInt(minSeconds, maxSeconds + 1);
        }
    }

    private static final Duration EMPTY_LOCAL = Duration.ofMillis(500);
    private static final Duration FALLBACK_LOCAL = Duration.ofSeconds(1);
    private record Entry(List<?> items, long expiresAtNanos) {}

    private static final class LocalExpiry implements Expiry<Kind, Entry> {
        @Override public long expireAfterCreate(Kind kind, Entry entry, long now) {
            return Math.max(0, entry.expiresAtNanos() - now);
        }
        @Override public long expireAfterUpdate(Kind kind, Entry entry, long now, long remaining) {
            return expireAfterCreate(kind, entry, now);
        }
        @Override public long expireAfterRead(Kind kind, Entry entry, long now, long remaining) {
            return remaining;
        }
    }

    private static final Logger LOG = LoggerFactory.getLogger(CatalogCache.class);
    // Read value and remaining lifetime atomically. A separate PTTL could belong to a newer value.
    @SuppressWarnings("rawtypes")
    static final DefaultRedisScript<List> READ = new DefaultRedisScript<>("""
            local ttl = redis.call('PTTL', KEYS[1])
            if ttl == -1 then redis.call('DEL', KEYS[1]) end
            if ttl <= 0 then return {} end
            return {redis.call('GET', KEYS[1]), ttl}
            """, List.class);
    private static final DefaultRedisScript<Long> FILL = new DefaultRedisScript<>("""
            if redis.call('GET', KEYS[2]) ~= ARGV[1] then return 0 end
            redis.call('SET', KEYS[1], ARGV[2], 'EX', ARGV[3])
            redis.call('DEL', KEYS[2])
            return 1
            """, Long.class);
    private static final DefaultRedisScript<Long> RELEASE = new DefaultRedisScript<>("""
            if redis.call('GET', KEYS[1]) == ARGV[1] then return redis.call('DEL', KEYS[1]) end
            return 0
            """, Long.class);

    private final StringRedisTemplate redis;
    private final ObjectMapper json;
    private final String prefix;
    private final String instanceId = UUID.randomUUID().toString();
    private final Ticker ticker;
    private final Cache<Kind, Entry> local;

    CatalogCache(StringRedisTemplate redis, ObjectMapper json, String environment) {
        this(redis, json, environment, Ticker.systemTicker());
    }

    CatalogCache(StringRedisTemplate redis, ObjectMapper json, String environment, Ticker ticker) {
        if (!environment.matches("[a-zA-Z0-9_-]{1,40}")) throw new IllegalArgumentException("Invalid AI_ENV");
        this.redis = redis;
        this.json = json;
        this.prefix = "lc:" + environment + ":catalog:v1:";
        this.ticker = ticker;
        this.local = Caffeine.newBuilder().maximumSize(Kind.values().length)
                .ticker(ticker).expireAfter(new LocalExpiry()).build();
    }

    public static CatalogCache disabled() {
        return new CatalogCache(null, null, "disabled");
    }

    private String key(Kind kind) {
        return prefix + "{" + kind.name().toLowerCase(Locale.ROOT) + "}";
    }

    String evictChannel() {
        return prefix + "evict";
    }

    String instanceId() {
        return instanceId;
    }

    RedisConnectionFactory connectionFactory() {
        return redis == null ? null : redis.getConnectionFactory();
    }

    // One DTO type per kind. Caffeine coalesces concurrent loads on this JVM.
    @SuppressWarnings("unchecked")
    public <T> List<T> list(Kind kind, TypeReference<List<T>> type, Supplier<List<T>> loader) {
        if (redis == null) return loader.get();
        Entry result = local.get(kind, ignored -> load(kind, type, loader));
        // A concurrent invalidation revoked our lease. Do not cache the earlier SQL snapshot.
        return result != null ? (List<T>) result.items() : loader.get();
    }

    private Entry entry(Kind kind, List<?> items, long start, long capNanos) {
        Duration ttl = items.isEmpty() ? EMPTY_LOCAL : kind.localTtl;
        return new Entry(items, start + Math.min(ttl.toNanos(), capNanos));
    }

    private <T> Entry load(Kind kind, TypeReference<List<T>> type, Supplier<List<T>> loader) {
        String key = key(kind);
        String lease = key + ":loading";
        String owner = UUID.randomUUID().toString();
        boolean acquired = false;
        try {
            for (int attempt = 0; attempt < 4; attempt++) {
                long start = ticker.read();
                List<?> hit = redis.execute(READ, List.of(key));
                if (hit != null && hit.size() == 2 && hit.get(0) instanceof String value
                        && hit.get(1) instanceof Long ms && ms > 0 && ms <= kind.maxSeconds * 1000L) {
                    try {
                        var items = List.copyOf(json.readValue(value, type));
                        return entry(kind, items, start, TimeUnit.MILLISECONDS.toNanos(ms));
                    } catch (JsonProcessingException | NullPointerException corrupted) {
                        LOG.warn("Discarding invalid catalog entry kind={}", kind);
                        redis.delete(key);
                    }
                }
                acquired = Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(lease, owner, Duration.ofSeconds(5)));
                if (acquired) break;
                Thread.sleep(20);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (DataAccessException unavailable) {
            LOG.warn("Catalog cache read unavailable kind={}", kind);
        }
        // Bounded waiting and a short local TTL keep Redis outages off the critical path.
        if (!acquired) return entry(kind, List.copyOf(loader.get()), ticker.read(), FALLBACK_LOCAL.toNanos());

        boolean completed = false;
        try {
            List<T> result = List.copyOf(loader.get());
            try {
                int ttl = kind.redisSeconds(result.isEmpty());
                long start = ticker.read();
                Long filled = redis.execute(FILL, List.of(key, lease), owner, json.writeValueAsString(result),
                        Integer.toString(ttl));
                completed = true;
                return Long.valueOf(1).equals(filled) ? entry(kind, result, start, TimeUnit.SECONDS.toNanos(ttl)) : null;
            } catch (DataAccessException | JsonProcessingException unavailable) {
                LOG.warn("Catalog cache fill unavailable kind={}", kind);
                return entry(kind, result, ticker.read(), FALLBACK_LOCAL.toNanos());
            }
        } finally {
            if (!completed) {
                try { redis.execute(RELEASE, List.of(lease), owner); }
                catch (DataAccessException unavailable) { LOG.debug("Catalog lease will expire kind={}", kind); }
            }
        }
    }

    void invalidate(Kind kind) {
        if (redis == null) {
            local.invalidate(kind);
            return;
        }
        String key = key(kind);
        // A single DEL revokes both the value and any in-flight writer, including on another JVM.
        try {
            redis.delete(List.of(key, key + ":loading"));
        } finally {
            local.invalidate(kind);
        }
        try {
            redis.convertAndSend(evictChannel(), instanceId + ":" + kind.name());
        } catch (DataAccessException unavailable) {
            LOG.warn("Catalog L1 broadcast failed kind={}", kind);
        }
    }

    void onEvictMessage(String payload) {
        if (payload == null || payload.isBlank()) return;
        String raw = payload.trim();
        String kindName = raw;
        int separator = raw.indexOf(':');
        if (separator >= 0) {
            if (instanceId.equals(raw.substring(0, separator))) return;
            kindName = raw.substring(separator + 1);
        }
        try {
            local.invalidate(Kind.valueOf(kindName));
        } catch (IllegalArgumentException ignored) {
            LOG.debug("Ignoring unknown catalog eviction message payload={}", raw);
        }
    }
}
