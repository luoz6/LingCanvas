package com.lingcanvas.ai.campaign;

import com.lingcanvas.ai.trade.Trade.BatchOrderItem;
import java.io.IOException;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.server.ResponseStatusException;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.http.HttpMethod.POST;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

class CampaignOrdersBatchV2ProtocolTest {
    private final RestClient.Builder builder = RestClient.builder();
    private final MockRestServiceServer orderServer = MockRestServiceServer.bindTo(builder).build();
    private final CampaignOrders orders = new CampaignOrders(builder.build(), "http://order");

    @Test
    void parsesValidFoundAndExplicitNotFoundItems() {
        orderServer.expect(requestTo("http://order/internal/orders/batch-lookup-v2"))
                .andExpect(method(POST))
                .andRespond(withSuccess("""
                        [
                          {
                            "purchaseNo": "101",
                            "userId": "501",
                            "result": "FOUND",
                            "order": {
                              "orderNo": "901",
                              "orderStatus": "PENDING_PAYMENT",
                              "fulfillmentStatus": "NONE",
                              "expireAt": "2026-06-01T12:15:00Z",
                              "amountFen": 45,
                              "credits": 20,
                              "reservationId": "701"
                            }
                          },
                          {
                            "purchaseNo": "102",
                            "result": "NOT_FOUND"
                          }
                        ]
                        """, APPLICATION_JSON));

        var batch = orders.lookupBatchV2(List.of("101", "102"));
        assertEquals(2, batch.items().size());
        assertEquals(BatchOrderItem.FOUND, batch.items().get("101").result());
        assertEquals("501", batch.items().get("101").userId());
        assertEquals("901", batch.items().get("101").order().orderNo());
        assertEquals(BatchOrderItem.NOT_FOUND, batch.items().get("102").result());
        assertNull(batch.items().get("102").order());
        orderServer.verify();
    }

    @Test
    void legacyOrderServerStatusTriggersUnsupportedExceptionForBoundedSingleFallback() {
        for (HttpStatus status : List.of(HttpStatus.NOT_FOUND, HttpStatus.METHOD_NOT_ALLOWED, HttpStatus.NOT_IMPLEMENTED)) {
            orderServer.reset();
            orderServer.expect(requestTo("http://order/internal/orders/batch-lookup-v2"))
                    .andExpect(method(POST))
                    .andRespond(withStatus(status));
            assertThrows(CampaignOrders.BatchLookupV2UnsupportedException.class,
                    () -> orders.lookupBatchV2(List.of("101", "102")));
            orderServer.verify();
        }
    }

    @Test
    void missingDuplicateOrIncompleteItemsFailAsUnavailableAndNeverAsNotFound() {
        // 1. Missing requested item 102
        orderServer.reset();
        orderServer.expect(requestTo("http://order/internal/orders/batch-lookup-v2"))
                .andRespond(withSuccess("""
                        [{"purchaseNo":"101","result":"NOT_FOUND"}]
                        """, APPLICATION_JSON));
        assertUnavailable(() -> orders.lookupBatchV2(List.of("101", "102")));
        orderServer.verify();

        // 2. Duplicate purchaseNo 101
        orderServer.reset();
        orderServer.expect(requestTo("http://order/internal/orders/batch-lookup-v2"))
                .andRespond(withSuccess("""
                        [{"purchaseNo":"101","result":"NOT_FOUND"},{"purchaseNo":"101","result":"NOT_FOUND"}]
                        """, APPLICATION_JSON));
        assertUnavailable(() -> orders.lookupBatchV2(List.of("101", "102")));
        orderServer.verify();

        // 3. Unexpected purchaseNo 999
        orderServer.reset();
        orderServer.expect(requestTo("http://order/internal/orders/batch-lookup-v2"))
                .andRespond(withSuccess("""
                        [{"purchaseNo":"101","result":"NOT_FOUND"},{"purchaseNo":"999","result":"NOT_FOUND"}]
                        """, APPLICATION_JSON));
        assertUnavailable(() -> orders.lookupBatchV2(List.of("101", "102")));
        orderServer.verify();

        // 4. FOUND missing userId
        orderServer.reset();
        orderServer.expect(requestTo("http://order/internal/orders/batch-lookup-v2"))
                .andRespond(withSuccess("""
                        [{"purchaseNo":"101","result":"FOUND","order":{"orderNo":"901","orderStatus":"PAID","fulfillmentStatus":"GRANTED","amountFen":45,"credits":20,"reservationId":"701"}}]
                        """, APPLICATION_JSON));
        assertUnavailable(() -> orders.lookupBatchV2(List.of("101")));
        orderServer.verify();

        // 5. FOUND with invalid orderStatus
        orderServer.reset();
        orderServer.expect(requestTo("http://order/internal/orders/batch-lookup-v2"))
                .andRespond(withSuccess("""
                        [{"purchaseNo":"101","userId":"501","result":"FOUND","order":{"orderNo":"901","orderStatus":"MYSTERY","fulfillmentStatus":"NONE","amountFen":45,"credits":20,"reservationId":"701"}}]
                        """, APPLICATION_JSON));
        assertUnavailable(() -> orders.lookupBatchV2(List.of("101")));
        orderServer.verify();

        // 6. NOT_FOUND carrying unexpected order payload
        orderServer.reset();
        orderServer.expect(requestTo("http://order/internal/orders/batch-lookup-v2"))
                .andRespond(withSuccess("""
                        [{"purchaseNo":"101","userId":"501","result":"NOT_FOUND"}]
                        """, APPLICATION_JSON));
        assertUnavailable(() -> orders.lookupBatchV2(List.of("101")));
        orderServer.verify();

        // 7. Unknown result string
        orderServer.reset();
        orderServer.expect(requestTo("http://order/internal/orders/batch-lookup-v2"))
                .andRespond(withSuccess("""
                        [{"purchaseNo":"101","result":"PARTIAL"}]
                        """, APPLICATION_JSON));
        assertUnavailable(() -> orders.lookupBatchV2(List.of("101")));
        orderServer.verify();

        // 8. Timeout / IO error -> RestClientException (NOT BatchLookupV2UnsupportedException)
        orderServer.reset();
        orderServer.expect(requestTo("http://order/internal/orders/batch-lookup-v2"))
                .andRespond(withException(new IOException("read timed out")));
        assertThrows(RestClientException.class, () -> orders.lookupBatchV2(List.of("101")));
        orderServer.verify();
    }

    private static void assertUnavailable(Runnable call) {
        var error = assertThrows(ResponseStatusException.class, call::run);
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, error.getStatusCode());
        assertEquals("ORDER_STATUS_UNAVAILABLE", error.getReason());
    }
}
