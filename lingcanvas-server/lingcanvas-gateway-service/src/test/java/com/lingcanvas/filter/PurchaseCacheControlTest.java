package com.lingcanvas.filter;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;

import static org.junit.jupiter.api.Assertions.*;

class PurchaseCacheControlTest {
    @Test
    void setsNoStoreEvenWhenTheGatewayRejectsBeforeProxying() {
        var filter = new PurchaseCacheControl();
        for (var status : new HttpStatus[]{HttpStatus.OK,HttpStatus.NOT_FOUND,HttpStatus.TOO_MANY_REQUESTS}) {
            var exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/api/purchases/test"));
            filter.filter(exchange, request -> {
                request.getResponse().setStatusCode(status);
                return request.getResponse().setComplete();
            }).block();
            assertEquals(status,exchange.getResponse().getStatusCode());
            assertEquals("no-store",exchange.getResponse().getHeaders().getFirst(HttpHeaders.CACHE_CONTROL));
        }
    }
}
