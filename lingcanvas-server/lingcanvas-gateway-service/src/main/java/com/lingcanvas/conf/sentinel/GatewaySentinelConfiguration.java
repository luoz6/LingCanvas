package com.lingcanvas.conf.sentinel;

import com.alibaba.csp.sentinel.adapter.gateway.sc.SentinelGatewayFilter;
import com.alibaba.csp.sentinel.slots.block.BlockException;
import com.alibaba.csp.sentinel.adapter.gateway.common.rule.GatewayFlowRule;
import com.alibaba.csp.sentinel.adapter.gateway.common.rule.GatewayRuleManager;
import com.lingcanvas.exception.AiGatewayResponse;
import jakarta.annotation.PostConstruct;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.context.annotation.Bean;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.server.WebExceptionHandler;
import reactor.core.publisher.Mono;
import java.nio.charset.StandardCharsets;
import java.util.Set;

/**
 * @description: sentinel 配置
 * @author: 阿星不是程序员
 **/
@Configuration(proxyBeanMethods=false)
@Profile("ai")
@ConditionalOnProperty(name="spring.cloud.sentinel.enabled",havingValue="true")
public class GatewaySentinelConfiguration {

    private final Set<GatewayFlowRule> rules;


    public GatewaySentinelConfiguration(@Value("${AI_GATEWAY_PURCHASE_QPS:200}") int purchases,
                                @Value("${AI_GATEWAY_STATUS_QPS:100}") int status,
                                @Value("${AI_GATEWAY_PAYMENT_QPS:100}") int payments,
                                @Value("${AI_GATEWAY_CANCEL_QPS:100}") int cancellations,
                                @Value("${AI_GATEWAY_SHARED_ASSET_QPS:10}") int sharedAssets) {
        rules=Set.of(rule("ai-purchase-submit",purchases),rule("ai-purchase-status",status),
                rule("ai-payments",payments),rule("ai-cancellations",cancellations),
                rule("ai-shared-asset",sharedAssets));
    }

    private static GatewayFlowRule rule(String route,int qps) {
        if (qps<1) throw new IllegalArgumentException("Gateway QPS must be positive");
        return new GatewayFlowRule(route).setCount(qps);
    }

    @PostConstruct
    void installRules() {
        GatewayRuleManager.loadRules(rules);
    }
    @Bean
    @Order(Ordered.HIGHEST_PRECEDENCE)
    public WebExceptionHandler sentinelGatewayBlockExceptionHandler() {
        // The bundled Sentinel handler invokes a ServerResponse overload removed in Spring 6.
        return (exchange,error)->{
            var response=exchange.getResponse();
            if (!BlockException.isBlockException(error) || response.isCommitted()) return Mono.error(error);
            if (AiGatewayResponse.usesErrorBody(exchange)) {
                return AiGatewayResponse.reject(exchange,HttpStatus.TOO_MANY_REQUESTS);
            }
            response.setStatusCode(HttpStatus.TOO_MANY_REQUESTS);
            response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
            response.getHeaders().set(HttpHeaders.RETRY_AFTER,"1");
            byte[] body="{\"code\":\"GATEWAY_BUSY\"}".getBytes(StandardCharsets.UTF_8);
            return response.writeWith(Mono.fromSupplier(()->response.bufferFactory().wrap(body)));
        };
    }

    @Bean
    @Order(-1)
    public GlobalFilter sentinelGatewayFilter() {
        return new SentinelGatewayFilter();
    }
}
