package com.lingcanvas.ai.creation;

import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

@Component
class InboxLeases {
    private static final String CLOCK = """
            local t = redis.call('TIME')
            local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
            redis.call('ZREMRANGEBYSCORE',KEYS[1],'-inf',now)
            """;
    private static final String EXTEND = """
            redis.call('ZADD',KEYS[1],now+60000,ARGV[1])
            redis.call('PEXPIRE',KEYS[1],60000)
            return 1
            """;
    private static final DefaultRedisScript<Long> ACQUIRE = new DefaultRedisScript<>(CLOCK + """
            if redis.call('ZCARD',KEYS[1]) >= 2 then return 0 end
            """ + EXTEND,Long.class);
    private static final DefaultRedisScript<Long> RENEW = new DefaultRedisScript<>(CLOCK + """
            if not redis.call('ZSCORE',KEYS[1],ARGV[1]) then return 0 end
            """ + EXTEND,Long.class);

    private final StringRedisTemplate redis;
    private final String prefix;

    InboxLeases(StringRedisTemplate redis, @Value("${AI_ENV:local}") String environment) {
        if (!environment.matches("[a-zA-Z0-9_-]{1,40}")) throw new IllegalArgumentException("Invalid AI environment");
        this.redis = redis;
        this.prefix = "lc:" + environment + ":inbox:sse:";
    }

    boolean acquire(long user, String connection) {
        return allowed(ACQUIRE,user,connection);
    }

    boolean renew(long user, String connection) {
        return allowed(RENEW,user,connection);
    }

    void release(long user, String connection) {
        redis.opsForZSet().remove(prefix+user,connection);
    }

    private boolean allowed(DefaultRedisScript<Long> command, long user, String connection) {
        Long result = redis.execute(command,List.of(prefix+user),connection);
        if (result == null) throw new org.springframework.dao.DataAccessResourceFailureException("Missing inbox lease reply");
        return result == 1;
    }
}
