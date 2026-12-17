package com.lingcanvas.filter;

import com.alibaba.fastjson.JSON;
import com.lingcanvas.exception.AiGatewayResponse;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.core.Ordered;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.core.io.buffer.DataBufferLimitException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.reactive.ServerHttpRequestDecorator;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

@Component
public class CommunityApplicationLimit implements GlobalFilter, Ordered {
    private static final DefaultRedisScript<Long> COUNTER = new DefaultRedisScript<>("""
            local count = redis.call('INCR', KEYS[1])
            if count == 1 then redis.call('EXPIRE', KEYS[1], 120) end
            return count
            """,Long.class);
    private final StringRedisTemplate redis;
    private final String environment;
    private final Map<String,Integer> localReads = new HashMap<>();
    private long localMinute = -1;

    public CommunityApplicationLimit(@Qualifier("redisToolStringRedisTemplate") StringRedisTemplate redis,
                                     @Value("${AI_ENV:local}") String environment) {
        if (!environment.matches("[a-zA-Z0-9_-]{1,40}")) throw new IllegalArgumentException("Invalid AI environment");
        this.redis = redis;
        this.environment = environment;
    }

    @Override public int getOrder() { return -1; }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        Route route = exchange.getAttribute(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR);
        if (route == null) return chain.filter(exchange);
        if (Boolean.TRUE.equals(route.getMetadata().get("ai-community-list"))) return list(exchange,chain);
        boolean application = Boolean.TRUE.equals(route.getMetadata().get("ai-community-application"));
        boolean interaction = Boolean.TRUE.equals(route.getMetadata().get("ai-community-interaction"));
        if (!application && !interaction) return chain.filter(exchange);
        String user = exchange.getRequest().getHeaders().getFirst("X-AI-User");
        if (user == null || !user.matches("[1-9][0-9]{0,18}")) return AiGatewayResponse.reject(exchange,HttpStatus.UNAUTHORIZED);
        if (interaction) return authenticated(exchange,chain,"post-interaction",user,60);
        return DataBufferUtils.join(exchange.getRequest().getBody(),8192)
                .map(buffer -> {
                    try {
                        byte[] bytes = new byte[buffer.readableByteCount()];
                        buffer.read(bytes);
                        return bytes;
                    } finally { DataBufferUtils.release(buffer); }
                }).defaultIfEmpty(new byte[0])
                .flatMap(body -> {
                    var request = new ServerHttpRequestDecorator(exchange.getRequest()) {
                        @Override public Flux<DataBuffer> getBody() {
                            return Flux.defer(() -> Flux.just(exchange.getResponse().bufferFactory().wrap(body)));
                        }
                    };
                    var forwarded = exchange.mutate().request(request).build();
                    if (withdrawal(body)) return chain.filter(forwarded);
                    return authenticated(forwarded,chain,"post-apply",user,5);
                }).onErrorResume(DataBufferLimitException.class,error -> AiGatewayResponse.reject(exchange,HttpStatus.PAYLOAD_TOO_LARGE));
    }

    private Mono<Void> authenticated(ServerWebExchange exchange, GatewayFilterChain chain, String scope, String user, int limit) {
        long minute = minute();
        return count(scope,user,minute)
                .onErrorResume(error -> AiGatewayResponse.reject(exchange,HttpStatus.SERVICE_UNAVAILABLE).then(Mono.empty()))
                .flatMap(count -> count > limit ? limited(exchange,minute) : chain.filter(exchange));
    }

    private Mono<Void> list(ServerWebExchange exchange, GatewayFilterChain chain) {
        // Socket peer is trusted. Client-supplied forwarding headers do not select the quota.
        var remote = exchange.getRequest().getRemoteAddress();
        String ip = remote == null || remote.getAddress() == null ? "unknown" : remote.getAddress().getHostAddress();
        long minute = minute();
        return count("community-list",ip,minute).map(count -> count <= 120)
                .onErrorResume(error -> Mono.fromSupplier(() -> allowLocalRead(ip)))
                .flatMap(allowed -> allowed ? chain.filter(exchange) : limited(exchange,minute));
    }

    private Mono<Long> count(String scope, String subject, long minute) {
        String key = "lc:"+environment+":rate:"+scope+":"+subject+":"+minute;
        return Mono.fromCallable(() -> redis.execute(COUNTER,List.of(key)))
                .subscribeOn(Schedulers.boundedElastic())
                .switchIfEmpty(Mono.error(new IllegalStateException("Missing rate counter result")));
    }

    private synchronized boolean allowLocalRead(String ip) {
        long minute = minute();
        if (localMinute != minute) {
            localReads.clear();
            localMinute = minute;
        }
        if (localReads.size() >= 4096 && !localReads.containsKey(ip)) return false;
        int count = localReads.getOrDefault(ip,0);
        if (count >= 30) return false;
        localReads.put(ip,count+1);
        return true;
    }

    private static long minute() {
        return System.currentTimeMillis()/60_000;
    }

    private static Mono<Void> limited(ServerWebExchange exchange, long minute) {
        long seconds = Math.max(1,(minute+1)*60-System.currentTimeMillis()/1000);
        exchange.getResponse().getHeaders().set(HttpHeaders.RETRY_AFTER,Long.toString(seconds));
        return AiGatewayResponse.reject(exchange,HttpStatus.TOO_MANY_REQUESTS);
    }

    private static boolean withdrawal(byte[] body) {
        try {
            java.util.Map<?,?> input = JSON.parseObject(body,java.util.Map.class);
            return input != null && Boolean.FALSE.equals(input.get("listed"));
        } catch (RuntimeException malformed) { return false; }
    }
}
