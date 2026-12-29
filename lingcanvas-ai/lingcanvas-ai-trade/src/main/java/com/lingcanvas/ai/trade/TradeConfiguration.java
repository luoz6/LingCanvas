package com.lingcanvas.ai.trade;

import com.lingcanvas.ai.mq.RocketTransport;
import com.lingcanvas.ai.outbox.LocalEvents;
import com.lingcanvas.ai.outbox.OutboxConfiguration;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.cfg.CoercionAction;
import com.fasterxml.jackson.databind.cfg.CoercionInputShape;
import com.fasterxml.jackson.databind.type.LogicalType;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.Filter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Map;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.jackson.Jackson2ObjectMapperBuilderCustomizer;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.http.ResponseEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.server.ResponseStatusException;

@Configuration(proxyBeanMethods = false)
@Import({OutboxConfiguration.class, TradeConfiguration.Errors.class, OutboxInspection.class})
public class TradeConfiguration {
    @Bean
    TradeMessages tradeMessages(RocketTransport transport, LocalEvents events, ObjectMapper mapper,
                                ObjectProvider<MeterRegistry> meters) {
        return new TradeMessages(transport, events, mapper, meters.getIfAvailable());
    }

    @Bean
    Jackson2ObjectMapperBuilderCustomizer strictInputs() {
        return builder -> builder.featuresToEnable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .featuresToDisable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
                .postConfigurer(mapper -> mapper.coercionConfigFor(LogicalType.Integer)
                        .setCoercion(CoercionInputShape.String, CoercionAction.Fail)
                        .setCoercion(CoercionInputShape.EmptyString, CoercionAction.Fail));
    }

    @Bean
    FilterRegistrationBean<Filter> internalAccess(@Value("${AI_INTERNAL_KEY}") String key) {
        if (key.isBlank()) throw new IllegalArgumentException("Missing AI internal key");
        byte[] expected = key.getBytes(StandardCharsets.UTF_8);
        Filter filter = (request, response, chain) -> {
            String supplied = ((HttpServletRequest) request).getHeader(Trade.INTERNAL);
            if (supplied == null || !MessageDigest.isEqual(expected, supplied.getBytes(StandardCharsets.UTF_8))) {
                ((HttpServletResponse) response).setStatus(403);
                return;
            }
            chain.doFilter(request, response);
        };
        var registration = new FilterRegistrationBean<>(filter);
        registration.addUrlPatterns("/api/*", "/internal/*");
        return registration;
    }

    @Bean
    RestClient internalClient(@Value("${AI_INTERNAL_KEY}") String key) {
        var request = new SimpleClientHttpRequestFactory();
        request.setConnectTimeout(Duration.ofSeconds(2));
        request.setReadTimeout(Duration.ofSeconds(4));
        return RestClient.builder().requestFactory(request).defaultHeader(Trade.INTERNAL, key).build();
    }

    @RestControllerAdvice
    static class Errors {
        @ExceptionHandler(ResponseStatusException.class)
        ResponseEntity<?> business(ResponseStatusException e) {
            var response = ResponseEntity.status(e.getStatusCode()).headers(e.getHeaders());
            if (e.getStatusCode().value() == 429 && !e.getHeaders().containsKey(HttpHeaders.RETRY_AFTER)) {
                response.header(HttpHeaders.RETRY_AFTER, "1");
            }
            return response.body(Map.of("code", String.valueOf(e.getReason())));
        }

        @ExceptionHandler(IllegalArgumentException.class)
        ResponseEntity<?> badRequest() {
            return ResponseEntity.badRequest().body(Map.of("code", "INVALID_ARGUMENT"));
        }

        @ExceptionHandler(RestClientException.class)
        ResponseEntity<?> upstream(RestClientException e) {
            if (e instanceof RestClientResponseException r && r.getStatusCode().value() == 409) {
                return ResponseEntity.status(409).body(Map.of("code", "PAYMENT_CONFLICT"));
            }
            return ResponseEntity.status(503).body(Map.of("code", "STATUS_UNAVAILABLE"));
        }
    }
}
