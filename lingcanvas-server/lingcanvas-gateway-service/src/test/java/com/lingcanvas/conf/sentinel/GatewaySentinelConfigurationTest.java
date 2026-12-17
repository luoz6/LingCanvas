package com.lingcanvas.conf.sentinel;

import com.alibaba.csp.sentinel.slots.block.flow.FlowException;
import com.alibaba.fastjson.JSON;
import com.lingcanvas.exception.AiGatewayResponse;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.cloud.gateway.support.ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR;

class GatewaySentinelConfigurationTest {
    @Test
    void rendersSentinelRejectionWithSpringSixResponse() {
        var config=new GatewaySentinelConfiguration(1,1,1,1,1);
        var exchange=MockServerWebExchange.from(MockServerHttpRequest.post("/api/purchases").build());
        config.sentinelGatewayBlockExceptionHandler().handle(exchange,new FlowException("ai-purchase-submit")).block();
        assertEquals(HttpStatus.TOO_MANY_REQUESTS,exchange.getResponse().getStatusCode());
        assertEquals("1",exchange.getResponse().getHeaders().getFirst("Retry-After"));
        assertEquals("{\"code\":\"GATEWAY_BUSY\"}",exchange.getResponse().getBodyAsString().block());
    }

    @Test
    void rendersNewRouteLimitWithTraceAndRetryAfter() {
        var config = new GatewaySentinelConfiguration(1, 1, 1, 1, 1);
        var exchange = MockServerWebExchange.from(MockServerHttpRequest.post("/api/batches").build());
        exchange.getAttributes().put(GATEWAY_ROUTE_ATTR, Route.async().id("ai-batch-submit")
                .uri("http://creation:16104").predicate(ignored -> true)
                .metadata("ai-access", "user").metadata("ai-error-format", "v4").build());
        String traceId = AiGatewayResponse.startTrace(exchange);
        config.sentinelGatewayBlockExceptionHandler().handle(exchange, new FlowException("ai-batch-submit")).block();
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, exchange.getResponse().getStatusCode());
        assertEquals("1", exchange.getResponse().getHeaders().getFirst("Retry-After"));
        assertEquals(traceId, exchange.getResponse().getHeaders().getFirst(AiGatewayResponse.TRACE_HEADER));
        var body = JSON.parseObject(exchange.getResponse().getBodyAsString().block());
        assertEquals("GATEWAY_BUSY", body.getString("code"));
        assertEquals(traceId, body.getString("traceId"));
    }
}
