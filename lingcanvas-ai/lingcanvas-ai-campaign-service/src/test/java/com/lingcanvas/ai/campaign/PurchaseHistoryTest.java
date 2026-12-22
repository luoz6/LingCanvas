package com.lingcanvas.ai.campaign;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.client.ResponseActions;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.client.RestClient;

import static com.lingcanvas.ai.trade.Trade.USER;
import static org.springframework.http.HttpMethod.POST;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "AI_CREATION_TEST_PORT", matches = "[0-9]+")
class PurchaseHistoryTest {
    private static final String ROUTE = "/api/purchases";
    private static final String OWNER = "9007199254741011";
    private static final String STRANGER = "9007199254741013";
    private static final String FIRST = "9007199254741105";
    private static final String SECOND = "9007199254741103";
    private static final String THIRD = "9007199254741101";
    private static final String TRACE = "8206e937-1a9e-4472-874d-185526b9cb47";
    private final JdbcTemplate db = new JdbcTemplate(new DriverManagerDataSource(
            "jdbc:mysql://127.0.0.1:" + System.getenv("AI_CREATION_TEST_PORT") + "/ai_campaign_db",
            "task_test", System.getenv("AI_CREATION_TEST_PASSWORD")));
    private MockRestServiceServer order;
    private MockMvc mvc;

    @BeforeEach
    void setup() {
        var client = RestClient.builder().defaultHeader("X-AI-Internal", "local-only");
        order = MockRestServiceServer.bindTo(client).build();
        var history = new PurchaseHistoryController(db, new CampaignOrders(client.build(), "http://orders"),
                new CampaignDbBudget(new io.micrometer.core.instrument.simple.SimpleMeterRegistry(),5,1,1,100), "secret");
        mvc = MockMvcBuilders.standaloneSetup(history).setControllerAdvice(new PurchaseHistoryErrors()).build();
        insert(FIRST, OWNER, "normal-1", "NORMAL", null);
        insert(SECOND, OWNER, "flash-2", "SECKILL", 123L);
        insert(THIRD, OWNER, "normal-3", "NORMAL", null);
        insert("9007199254741107", STRANGER, "foreign", "NORMAL", null);
    }

    @AfterEach
    void cleanup() {
        db.update("DELETE FROM purchase_request WHERE user_id IN (?,?)", Long.parseLong(OWNER), Long.parseLong(STRANGER));
    }

    @Test
    void listsBothOrderTypesWithLosslessKeysetAndRejectsForeignOrTamperedCursors() throws Exception {
        expectPage(FIRST, SECOND).andRespond(withSuccess("""
                {"9007199254741105":{"orderNo":"9007199254741199","orderStatus":"PAID",
                  "fulfillmentStatus":"GRANTED","expireAt":"2026-12-17T03:15:00Z"}}
                """, MediaType.APPLICATION_JSON));
        expectPage(THIRD).andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));

        var response = mvc.perform(get(ROUTE).header(USER, OWNER).param("limit", "2"))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.items[0].purchaseNo").value(FIRST))
                .andExpect(jsonPath("$.items[0].orderNo").value("9007199254741199"))
                .andExpect(jsonPath("$.items[0].fulfillmentStatus").value("GRANTED"))
                .andExpect(jsonPath("$.items[1].orderType").value("SECKILL"))
                .andExpect(jsonPath("$.items[1].orderStatus").value("ACCEPTED"))
                .andReturn().getResponse();
        String cursor = com.jayway.jsonpath.JsonPath.read(response.getContentAsString(), "$.nextCursor");
        assertEquals(64, cursor.length());
        mvc.perform(get(ROUTE).header(USER, OWNER).param("cursor", cursor))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].purchaseNo").value(THIRD))
                .andExpect(jsonPath("$.nextCursor").doesNotExist());
        mvc.perform(get(ROUTE).header(USER, STRANGER).header("X-Trace-Id", TRACE).param("cursor", cursor))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_CURSOR"))
                .andExpect(jsonPath("$.traceId").value(TRACE));
        String tampered = (cursor.startsWith("A") ? "B" : "A") + cursor.substring(1);
        mvc.perform(get(ROUTE).header(USER, OWNER).param("cursor", tampered))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_CURSOR"));
        order.verify();
    }

    @Test
    void timeoutPreservesRequestWithUnknownStatusAndCanBeRechecked() throws Exception {
        expectPage(FIRST, SECOND, THIRD).andRespond(withException(new java.net.SocketTimeoutException()));
        expectPage(FIRST, SECOND, THIRD).andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));
        mvc.perform(get(ROUTE).header(USER, OWNER))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(3))
                .andExpect(jsonPath("$.items[0].requestId").value("normal-1"))
                .andExpect(jsonPath("$.items[0].lookupStatus").value("UNAVAILABLE"))
                .andExpect(jsonPath("$.items[0].orderStatus").doesNotExist())
                .andExpect(jsonPath("$.items[0].fulfillmentStatus").doesNotExist());
        mvc.perform(get(ROUTE).header(USER, OWNER))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].lookupStatus").value("AVAILABLE"))
                .andExpect(jsonPath("$.items[0].orderStatus").value("ACCEPTED"));
        order.verify();
    }

    @Test
    void rejectsUnauthenticatedOrInvalidRequestsAndSkipsOrderLookupForEmptyPages() throws Exception {
        mvc.perform(get(ROUTE)).andExpect(status().isUnauthorized());
        for (String invalid : new String[]{"0", "51", "1.5"}) {
            mvc.perform(get(ROUTE).header(USER, OWNER).param("limit", invalid))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_ARGUMENT"));
        }
        mvc.perform(get(ROUTE).header(USER, "88"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items").isEmpty());
        order.verify();
    }

    private ResponseActions expectPage(String... purchases) {
        String numbers = "\"" + String.join("\",\"", purchases) + "\"";
        return order.expect(requestTo("http://orders/internal/orders/by-purchases"))
                .andExpect(method(POST))
                .andExpect(org.springframework.test.web.client.match.MockRestRequestMatchers.header(USER, OWNER))
                .andExpect(org.springframework.test.web.client.match.MockRestRequestMatchers.header("X-AI-Internal", "local-only"))
                .andExpect(content().json("{\"purchaseNos\":[" + numbers + "]}", true));
    }

    private void insert(String number, String user, String key, String orderType, Long reservation) {
        db.update("""
                INSERT INTO purchase_request (purchase_no,user_id,request_id,payload_hash,order_type,package_id,
                  snapshot,reservation_id,created_at)
                VALUES (?,?,?,UNHEX(REPEAT('00',32)),?,201,JSON_OBJECT('amountFen',99,'credits',25),?,
                  '2026-12-17 03:00:00.123')
                """, Long.parseLong(number), Long.parseLong(user), key, orderType, reservation);
    }
}
