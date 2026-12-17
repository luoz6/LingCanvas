package com.lingcanvas.ai.order;

import java.io.IOException;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.server.ResponseStatusException;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.http.HttpMethod.GET;
import static org.springframework.http.HttpStatus.*;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

class PaymentLookupTest {
    private final RestClient.Builder builder = RestClient.builder();
    private final MockRestServiceServer pay = MockRestServiceServer.bindTo(builder).build();
    private final OrderController orders = new OrderController(null, builder.build(), "http://pay");

    @Test
    void lateRetryIsReadOnly() {
        for (String state : new String[]{"PAID", "PAYING", "UNKNOWN"}) {
            pay.expect(requestTo("http://pay/internal/payments/42")).andExpect(method(GET))
                    .andRespond(withSuccess("""
                            {"orderNo":"42","paymentNo":"73","status":"%s"}
                            """.formatted(state), APPLICATION_JSON));
        }
        for (String state : new String[]{"PAID", "PAYING", "UNKNOWN"}) {
            var result = orders.existingPayment("42", false);
            assertEquals("73", result.paymentNo());
            assertEquals(state, result.status());
        }
        pay.verify();
    }

    @Test
    void onlyConfirmedAbsenceRejectsLatePayment() {
        pay.expect(method(GET)).andRespond(withStatus(NOT_FOUND).contentType(APPLICATION_JSON)
                .body("{\"code\":\"PAYMENT_NOT_FOUND\"}"));
        var error = assertThrows(ResponseStatusException.class, () -> orders.existingPayment("42", false));
        assertEquals(CONFLICT, error.getStatusCode());
        assertEquals("ORDER_NOT_PAYABLE", error.getReason());
    }

    @Test
    void lookupFailureIsNotARefusal() {
        pay.expect(method(GET)).andRespond(withException(new IOException("timeout")));
        pay.expect(method(GET)).andRespond(withStatus(NOT_FOUND).contentType(APPLICATION_JSON)
                .body("{\"code\":\"NO_ROUTE\"}"));
        pay.expect(method(GET)).andRespond(withStatus(NOT_FOUND).contentType(APPLICATION_JSON)
                .body("{\"code\":\"PAYMENT_NOT_FOUND\"}"));
        assertThrows(RestClientException.class, () -> orders.existingPayment("42", false));
        assertThrows(RestClientException.class, () -> orders.existingPayment("42", false));
        assertThrows(RestClientException.class, () -> orders.existingPayment("42", true));
        pay.verify();
    }
}
