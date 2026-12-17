package com.lingcanvas.exception;

import com.alibaba.fastjson.JSON;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import static org.springframework.cloud.gateway.support.ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR;

public final class AiGatewayResponse {
    public static final String TRACE_HEADER = "X-Trace-Id";
    private static final String TRACE_ATTRIBUTE = AiGatewayResponse.class.getName() + ".traceId";
    private static final Logger LOG = LoggerFactory.getLogger(AiGatewayResponse.class);

    private AiGatewayResponse() {}

    public static String startTrace(ServerWebExchange exchange) {
        String traceId = (String) exchange.getAttributes().computeIfAbsent(
                TRACE_ATTRIBUTE, key -> UUID.randomUUID().toString());
        var response = exchange.getResponse();
        response.getHeaders().set(TRACE_HEADER, traceId);
        response.beforeCommit(() -> {
            // Replace any duplicate value copied from the upstream response.
            response.getHeaders().set(TRACE_HEADER, traceId);
            return Mono.empty();
        });
        return traceId;
    }

    public static String traceId(ServerWebExchange exchange) {
        return exchange.getAttribute(TRACE_ATTRIBUTE);
    }

    public static boolean usesErrorBody(ServerWebExchange exchange) {
        Route route = exchange.getAttribute(GATEWAY_ROUTE_ATTR);
        return route != null && "v4".equals(route.getMetadata().get("ai-error-format"));
    }

    public static Mono<Void> reject(ServerWebExchange exchange, HttpStatus status) {
        String traceId = traceId(exchange);
        if (traceId == null) traceId = startTrace(exchange);
        logStatus(exchange, traceId, status.value());
        var response = exchange.getResponse();
        response.setStatusCode(status);
        if (!usesErrorBody(exchange)) return response.setComplete();
        String code = switch (status) {
            case BAD_REQUEST -> "INVALID_ARGUMENT";
            case UNAUTHORIZED -> "UNAUTHORIZED";
            case FORBIDDEN -> "FORBIDDEN";
            case NOT_FOUND -> "NOT_FOUND";
            case CONFLICT -> "CONFLICT";
            case TOO_MANY_REQUESTS -> "GATEWAY_BUSY";
            case SERVICE_UNAVAILABLE -> "SERVICE_UNAVAILABLE";
            default -> status.name();
        };
        String message = switch (status) {
            case BAD_REQUEST -> "请求参数无效。";
            case UNAUTHORIZED -> "请先登录。";
            case FORBIDDEN -> "没有权限执行此操作。";
            case NOT_FOUND -> "未找到请求的资源。";
            case CONFLICT -> "请求与当前状态冲突。";
            case TOO_MANY_REQUESTS -> "请求过于频繁，请稍后重试。";
            case SERVICE_UNAVAILABLE -> "服务暂不可用，请稍后重试。";
            default -> "请求失败，请稍后重试。";
        };
        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
        response.getHeaders().remove(HttpHeaders.CONTENT_LENGTH);
        if (status == HttpStatus.TOO_MANY_REQUESTS && !response.getHeaders().containsKey(HttpHeaders.RETRY_AFTER)) {
            response.getHeaders().set(HttpHeaders.RETRY_AFTER, "1");
        }
        byte[] body = JSON.toJSONBytes(Map.of("code", code, "message", message, "traceId", traceId));
        return response.writeWith(Mono.fromSupplier(() -> response.bufferFactory().wrap(body)));
    }

    public static void logStatus(ServerWebExchange exchange, String traceId, int status) {
        Route route = exchange.getAttribute(GATEWAY_ROUTE_ATTR);
        try (var ignored = MDC.putCloseable("traceId", traceId)) {
            LOG.info("AI request method={} route={} status={} traceId={}", exchange.getRequest().getMethod(),
                    route == null ? null : route.getId(), status, traceId);
        }
    }
}
