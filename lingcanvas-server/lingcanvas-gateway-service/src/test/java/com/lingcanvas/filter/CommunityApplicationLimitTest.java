package com.lingcanvas.filter;

import com.alibaba.fastjson.JSON;
import com.lingcanvas.exception.AiGatewayResponse;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import reactor.core.publisher.Mono;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.cloud.gateway.support.ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR;
import static org.springframework.http.HttpStatus.*;

class CommunityApplicationLimitTest {
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    private final CommunityApplicationLimit filter = new CommunityApplicationLimit(redis,"test");

    @Test
    void counterIsScopedToTrustedUserAndBodyReachesTheServiceUnchanged() {
        when(redis.execute(any(RedisScript.class),anyList())).thenReturn(1L);
        String body = "{\"shareVersion\":3,\"revision\":0,\"listed\":true,\"title\":\"白瓷杯\"}";
        var exchange = exchange(body);
        var forwarded = new AtomicReference<String>();
        filter.filter(exchange,next -> DataBufferUtils.join(next.getRequest().getBody()).doOnNext(buffer -> {
            forwarded.set(buffer.toString(StandardCharsets.UTF_8));
            DataBufferUtils.release(buffer);
        }).then()).block();
        assertEquals(body,forwarded.get());
        verify(redis).execute(any(RedisScript.class),argThat(keys -> keys.size()==1
                && keys.get(0).startsWith("lc:test:rate:post-apply:12:")));
        assertNull(exchange.getResponse().getStatusCode());
    }

    @Test
    void limitReturnsTraceAndRemainingMinuteAndWithdrawalsBypassTheCounter() {
        when(redis.execute(any(RedisScript.class),anyList())).thenReturn(6L);
        var exchange = exchange("{\"listed\":true}");
        filter.filter(exchange,ignored -> fail("Over-limit request reached Creation")).block();
        assertEquals(TOO_MANY_REQUESTS,exchange.getResponse().getStatusCode());
        int seconds = Integer.parseInt(exchange.getResponse().getHeaders().getFirst("Retry-After"));
        assertTrue(seconds >= 1 && seconds <= 60);
        var error = JSON.parseObject(exchange.getResponse().getBodyAsString().block());
        assertEquals("GATEWAY_BUSY",error.getString("code"));
        assertEquals(exchange.getResponse().getHeaders().getFirst(AiGatewayResponse.TRACE_HEADER),error.getString("traceId"));
        clearInvocations(redis);
        var withdrawal = exchange("{\"listed\":false,\"revision\":3,\"shareVersion\":3}");
        filter.filter(withdrawal,ignored -> Mono.empty()).block();
        verifyNoInteractions(redis);
        assertNull(withdrawal.getResponse().getStatusCode());
    }

    @Test
    void failedRateDependencyRejectsApplicationsAndKeepsWithdrawalAvailable() {
        when(redis.execute(any(RedisScript.class),anyList())).thenThrow(new RedisConnectionFailureException("fixture unavailable"));
        var application = exchange("{\"listed\":true}");
        filter.filter(application,ignored -> fail("Unavailable rate check reached Creation")).block();
        assertEquals(SERVICE_UNAVAILABLE,application.getResponse().getStatusCode());
        var withdrawal = exchange("{\"listed\":false}");
        filter.filter(withdrawal,ignored -> Mono.empty()).block();
        assertNull(withdrawal.getResponse().getStatusCode());
        var tooLarge = exchange("x".repeat(8193));
        filter.filter(tooLarge,ignored -> fail("Oversized body reached Creation")).block();
        assertEquals(PAYLOAD_TOO_LARGE,tooLarge.getResponse().getStatusCode());
    }

    @Test
    void publicListUsesTheSocketPeerAndFallsBackToAConservativeLocalQuota() {
        when(redis.execute(any(RedisScript.class),anyList())).thenReturn(121L);
        var remote = new InetSocketAddress("127.0.0.1",12345);
        var distributedLimit = listing(remote);
        filter.filter(distributedLimit,ignored -> fail("Distributed quota was ignored")).block();
        assertEquals(TOO_MANY_REQUESTS,distributedLimit.getResponse().getStatusCode());
        verify(redis).execute(any(RedisScript.class),argThat(keys -> keys.get(0).startsWith(
                "lc:test:rate:community-list:127.0.0.1:")));

        when(redis.execute(any(RedisScript.class),anyList())).thenThrow(new RedisConnectionFailureException("fixture unavailable"));
        var fallback = listing(remote);
        filter.filter(fallback,ignored -> Mono.empty()).block();
        assertNull(fallback.getResponse().getStatusCode());
        // The extra minute's allowance makes this test independent of a UTC minute boundary.
        boolean refused = false;
        for (int i = 0; i < 61 && !refused; i++) {
            var request = listing(remote);
            filter.filter(request,ignored -> Mono.empty()).block();
            refused = TOO_MANY_REQUESTS.equals(request.getResponse().getStatusCode());
        }
        assertTrue(refused);
    }

    private static MockServerWebExchange listing(InetSocketAddress address) {
        var exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/api/community/posts")
                .header("X-Forwarded-For","192.0.2.1").remoteAddress(address).build());
        exchange.getAttributes().put(GATEWAY_ROUTE_ATTR,Route.async().id("community-list").uri("http://creation:16104")
                .predicate(ignored -> true).metadata("ai-error-format","v4").metadata("ai-community-list",true).build());
        return exchange;
    }

    private static MockServerWebExchange exchange(String body) {
        var exchange = MockServerWebExchange.from(MockServerHttpRequest.put("/api/assets/123/post").header("X-AI-User","12")
                .body(body));
        exchange.getAttributes().put(GATEWAY_ROUTE_ATTR,Route.async().id("community").uri("http://creation:16104")
                .predicate(ignored -> true).metadata("ai-error-format","v4").metadata("ai-community-application",true).build());
        return exchange;
    }
}
