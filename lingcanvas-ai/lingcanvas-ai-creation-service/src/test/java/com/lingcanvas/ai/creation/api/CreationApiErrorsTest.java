package com.lingcanvas.ai.creation.api;

import com.lingcanvas.ai.trade.Trade;
import java.sql.SQLTransientConnectionException;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.server.ResponseStatusException;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class CreationApiErrorsTest {
    private static final String KEY = "test-key";
    private static final String TRACE = "11111111-2222-4333-8444-555555555555";
    private static final String URL = "/api/contract/";
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new ContractController())
            .setControllerAdvice(new CreationApiErrors())
            .addFilters(new CreationTraceFilter(KEY))
            .build();

    @Test
    void sameTraceForGatewayRequestAndNewBusinessError() throws Exception {
        mvc.perform(post(URL + "price").header(Trade.USER, 12).header(Trade.INTERNAL, KEY)
                        .header(CreationTraceFilter.HEADER, TRACE).contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isConflict())
                .andExpect(header().string(CreationTraceFilter.HEADER, TRACE))
                .andExpect(jsonPath("$.traceId").value(TRACE))
                .andExpect(jsonPath("$.code").value("PRICE_CHANGED"))
                .andExpect(jsonPath("$.details.quote.costCredits").value(20))
                .andExpect(jsonPath("$.quote").doesNotExist());
        assertNull(MDC.get("traceId"));
    }

    @Test
    void malformedJsonAndMissingIdentityHaveSafeErrors() throws Exception {
        var malformed = mvc.perform(post(URL + "price").header(Trade.USER, 12)
                        .header(CreationTraceFilter.HEADER, TRACE).contentType(MediaType.APPLICATION_JSON).content("{"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_ARGUMENT"))
                .andReturn();
        assertNotEquals(TRACE, trace(malformed));
        var unauthorized = mvc.perform(post(URL + "price").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"))
                .andReturn();
        assertNotEquals(trace(malformed), trace(unauthorized));
    }

    @Test
    void retryAfterAndUnexpectedMessage() throws Exception {
        var limited = mvc.perform(post(URL + "busy").header(Trade.USER, 12)
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string("Retry-After", "5"))
                .andExpect(jsonPath("$.code").value("BATCH_BACKLOG_LIMIT"))
                .andReturn();
        trace(limited);
        var unknown = mvc.perform(post(URL + "unknown").header(Trade.USER, 12)
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value("INTERNAL_ERROR"))
                .andReturn();
        trace(unknown);
        assertFalse(unknown.getResponse().getContentAsString().contains("upstream secret"));
    }

    private static String trace(MvcResult result) throws java.io.UnsupportedEncodingException {
        String traceId = result.getResponse().getHeader(CreationTraceFilter.HEADER);
        assertNotNull(traceId);
        assertTrue(result.getResponse().getContentAsString().contains("\"" + traceId + "\""));
        return traceId;
    }

    @Test
    void transactionStartDistinguishesUnavailableConnectionFromOtherFailures() throws Exception {
        var error = mvc.perform(post(URL + "pool").header(Trade.USER, 12)
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("SERVICE_UNAVAILABLE")).andReturn();
        trace(error);
        assertFalse(error.getResponse().getContentAsString().contains("database credentials"));
        mvc.perform(post(URL + "transaction").header(Trade.USER, 12)
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value("INTERNAL_ERROR"));
    }

    @Test
    void onlyAllowlistedBusinessReasonsAreExposed() throws Exception {
        mvc.perform(post(URL + "model").header(Trade.USER, 12)
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("MODEL_UNAVAILABLE"));
        var error = mvc.perform(post(URL + "internal-reason").header(Trade.USER, 12)
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND")).andReturn();
        assertFalse(error.getResponse().getContentAsString().contains("database credentials"));
    }

    @CreationApi
    static class ContractController {
        @PostMapping(URL + "{scenario}")
        void post(@PathVariable("scenario") String scenario, @RequestHeader(Trade.USER) long user,
                  @RequestBody Map<String, Object> input) {
            assertNotNull(MDC.get("traceId"));
            switch (scenario) {
                case "price" -> throw new ApiException(HttpStatus.CONFLICT, "PRICE_CHANGED", "请确认新报价。",
                        Map.of("quote", Map.of("costCredits", 20)));
                case "busy" -> throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "BATCH_BACKLOG_LIMIT",
                        "待处理批次已满。", Map.of("current", 3, "limit", 3), 5);
                case "pool" -> throw new CannotCreateTransactionException("Cannot open transaction",
                        new SQLTransientConnectionException("database credentials"));
                case "transaction" -> throw new CannotCreateTransactionException("Cannot open transaction",
                        new IllegalStateException("Invalid transaction configuration"));
                case "model" -> throw new ResponseStatusException(HttpStatus.NOT_FOUND, "MODEL_UNAVAILABLE");
                case "internal-reason" -> throw new ResponseStatusException(HttpStatus.NOT_FOUND, "database credentials");
                default -> throw new IllegalStateException("upstream secret");
            }
        }
    }
}
