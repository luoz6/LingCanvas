package com.lingcanvas.ai.creation;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
class CommunityRank {
    private static final Logger LOG = LoggerFactory.getLogger(CommunityRank.class);
    private static final Duration LEASE = Duration.ofMinutes(5);
    private static final TypeReference<List<Entry>> ENTRIES = new TypeReference<>() {};
    // Both keys are published atomically, and a worker whose lease expired cannot overwrite a newer result.
    private static final DefaultRedisScript<Long> PUBLISH = new DefaultRedisScript<>("""
            if redis.call('GET',KEYS[1]) ~= ARGV[1] then return 0 end
            redis.call('SET',KEYS[2],ARGV[2],'EX',900)
            redis.call('SET',KEYS[3],ARGV[1],'EX',900)
            return 1
            """,Long.class);
    private static final DefaultRedisScript<Long> RELEASE = new DefaultRedisScript<>("""
            if redis.call('GET',KEYS[1]) == ARGV[1] then return redis.call('DEL',KEYS[1]) end
            return 0
            """,Long.class);
    // Use exactly the count displayed on the card. Bookmarks are private and do not affect rank.
    static final String SCORE_QUERY = """
            SELECT p.post_id,p.revision,(SELECT COUNT(*) FROM post_like l WHERE l.post_id=p.post_id) AS score
            """ + CommunityGallery.PUBLIC_POST + """
            ORDER BY score DESC,p.published_at DESC,p.post_id DESC LIMIT 500
            """;

    record Entry(String postId, long revision, long score) {}
    record Snapshot(String id, List<Entry> entries) {}
    private final StringRedisTemplate redis;
    private final ObjectMapper json;
    private final JdbcTemplate db;
    private final boolean enabled;
    private final String prefix;
    private final CreationWorkerPool workers = new CreationWorkerPool("community-rank",1,1);

    CommunityRank(StringRedisTemplate redis, ObjectMapper json, JdbcTemplate db, MeterRegistry metrics,
                  @Value("${AI_COMMUNITY_ENABLED:false}") boolean community,
                  @Value("${AI_COMMUNITY_RANK_ENABLED:false}") boolean rank, @Value("${AI_ENV:local}") String environment) {
        if (!environment.matches("[a-zA-Z0-9_-]{1,40}")) throw new IllegalArgumentException("Invalid AI environment");
        this.redis = redis;
        this.json = json;
        this.db = db;
        this.enabled = community && rank;
        this.prefix = "lc:" + environment + ":community:rank:likes:";
        workers.bindMetrics(metrics);
    }

    @Scheduled(fixedDelay = 30_000)
    void wake() {
        if (enabled) workers.execute(this::refresh);
    }

    void refresh() {
        String snapshot = UUID.randomUUID().toString();
        String lock = prefix + "lease";
        boolean acquired = false;
        try {
            acquired = Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(lock,snapshot,LEASE));
            if (!acquired) return;
            var payload = json.writeValueAsString(scores());
            redis.execute(PUBLISH,List.of(lock,prefix + snapshot,prefix + "current"),snapshot,payload);
        } catch (DataAccessException | JsonProcessingException failure) {
            LOG.warn("Community rank refresh failed type={}",failure.getClass().getSimpleName());
            if (acquired) {
                try { redis.execute(RELEASE,List.of(lock),snapshot); }
                catch (DataAccessException unavailable) { LOG.debug("Community rank lease will expire",unavailable); }
            }
        }
    }

    List<Entry> scores() {
        return db.query(SCORE_QUERY,(r,n) -> new Entry(r.getString(1),r.getLong(2),r.getLong(3)));
    }

    boolean enabled() { return enabled; }

    Snapshot load(String id) {
        String snapshot = id == null ? redis.opsForValue().get(prefix + "current") : id;
        if (snapshot == null) return null;
        String payload = redis.opsForValue().get(prefix + snapshot);
        if (payload == null) return null;
        try {
            return new Snapshot(snapshot,json.readValue(payload,ENTRIES));
        } catch (JsonProcessingException invalid) {
            throw new IllegalStateException("Invalid community rank snapshot",invalid);
        }
    }

    @PreDestroy
    void stop() {
        workers.shutdownNow();
    }
}
