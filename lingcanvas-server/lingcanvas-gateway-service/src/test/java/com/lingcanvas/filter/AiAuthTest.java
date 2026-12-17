package com.lingcanvas.filter;

import com.alibaba.fastjson.JSON;
import com.lingcanvas.enums.BaseCode;
import com.lingcanvas.exception.AiGatewayResponse;
import com.lingcanvas.exception.GatewayDefaultExceptionHandler;
import com.lingcanvas.exception.LingCanvasFrameException;
import io.jsonwebtoken.MalformedJwtException;
import java.net.ConnectException;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Mono;

import static com.lingcanvas.filter.RequestValidationFilter.aiAuthStatus;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.cloud.gateway.support.ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR;
import static org.springframework.http.HttpStatus.*;

class AiAuthTest {
    @Test
    void invalidSession() {
        assertEquals(UNAUTHORIZED, aiAuthStatus(new LingCanvasFrameException(BaseCode.TOKEN_EXPIRE)));
        assertEquals(UNAUTHORIZED, aiAuthStatus(new LingCanvasFrameException(BaseCode.LOGIN_USER_NOT_EXIST)));
        assertEquals(UNAUTHORIZED, aiAuthStatus(new MalformedJwtException("invalid")));
    }

    @Test
    void unavailableDependency() {
        assertEquals(SERVICE_UNAVAILABLE, aiAuthStatus(new RedisConnectionFailureException("unavailable")));
        assertEquals(SERVICE_UNAVAILABLE, aiAuthStatus(new LingCanvasFrameException(BaseCode.EXECUTE_TIME_OUT)));
        assertEquals(SERVICE_UNAVAILABLE, aiAuthStatus(new LingCanvasFrameException(BaseCode.SYSTEM_ERROR)));
    }

    @Test
    void unexpectedFailure() {
        assertEquals(INTERNAL_SERVER_ERROR, aiAuthStatus(new IllegalStateException()));
    }

    @Test
    void traceExistsBeforeAuthAndLegacyRejectionKeepsItsEmptyBody() {
        var filter = filter();
        var current = exchange("user", true);
        filter.filter(current, ignored -> fail("Unauthenticated request was forwarded")).block();
        assertEquals(UNAUTHORIZED, current.getResponse().getStatusCode());
        String traceId = current.getResponse().getHeaders().getFirst(AiGatewayResponse.TRACE_HEADER);
        assertNotNull(traceId);
        assertNotEquals("external", traceId);
        var body = JSON.parseObject(current.getResponse().getBodyAsString().block());
        assertEquals(traceId, body.getString("traceId"));
        assertEquals("UNAUTHORIZED", body.getString("code"));

        var legacy = exchange("user", false);
        filter.filter(legacy, ignored -> fail("Unauthenticated request was forwarded")).block();
        assertEquals(UNAUTHORIZED, legacy.getResponse().getStatusCode());
        assertEquals("", legacy.getResponse().getBodyAsString().block());
        assertNotEquals(traceId, legacy.getResponse().getHeaders().getFirst(AiGatewayResponse.TRACE_HEADER));
    }

    @Test
    void forwardsOneGatewayTraceAndReportsUnavailableUpstream() {
        var exchange = exchange("public", true);
        filter().filter(exchange, forwarded -> {
            String traceId = exchange.getResponse().getHeaders().getFirst(AiGatewayResponse.TRACE_HEADER);
            assertNotNull(traceId);
            assertEquals(java.util.List.of(traceId), forwarded.getRequest().getHeaders().get(AiGatewayResponse.TRACE_HEADER));
            assertNull(forwarded.getRequest().getHeaders().getFirst("X-AI-User"));
            return Mono.error(new ConnectException("private upstream address"));
        }).onErrorResume(error -> new GatewayDefaultExceptionHandler().handle(exchange, error)).block();
        assertEquals(SERVICE_UNAVAILABLE, exchange.getResponse().getStatusCode());
        String raw = exchange.getResponse().getBodyAsString().block();
        assertFalse(raw.contains("private upstream address"));
        var body = JSON.parseObject(raw);
        assertEquals(exchange.getResponse().getHeaders().getFirst(AiGatewayResponse.TRACE_HEADER),
                body.getString("traceId"));
    }

    private static RequestValidationFilter filter() {
        var filter = new RequestValidationFilter();
        ReflectionTestUtils.setField(filter, "aiInternalKey", "test-key");
        return filter;
    }

    private static MockServerWebExchange exchange(String access, boolean v4) {
        var exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/api/contract")
                .header(AiGatewayResponse.TRACE_HEADER, "external", "another")
                .header("X-AI-User", "123").build());
        var route = Route.async().id("ai-contract").uri("http://creation:16104")
                .predicate(ignored -> true).metadata("ai-access", access);
        if (v4) route.metadata("ai-error-format", "v4");
        exchange.getAttributes().put(GATEWAY_ROUTE_ATTR, route.build());
        return exchange;
    }
}
