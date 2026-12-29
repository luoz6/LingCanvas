package com.lingcanvas.ai.order;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.client.RestClient;

import static com.lingcanvas.ai.trade.Trade.*;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "AI_CREATION_TEST_PORT", matches = "[0-9]+")
class OrderBatchLookupV2Test {
    private final ObjectMapper json = new ObjectMapper();
    private HikariDataSource dataSource;
    private JdbcTemplate db;
    private SimpleMeterRegistry meters;
    private OrderController controller;
    private final List<Long> insertedOrders = new ArrayList<>();

    @BeforeEach
    void setUp() {
        var pool = new HikariConfig();
        pool.setJdbcUrl("jdbc:mysql://127.0.0.1:" + System.getenv("AI_CREATION_TEST_PORT")
                + "/ai_order_db?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&allowPublicKeyRetrieval=true&useSSL=false");
        pool.setUsername("task_test");
        pool.setPassword(System.getenv("AI_CREATION_TEST_PASSWORD"));
        pool.setMaximumPoolSize(4);
        dataSource = new HikariDataSource(pool);
        db = new JdbcTemplate(dataSource);
        meters = new SimpleMeterRegistry();
        var beans = new StaticListableBeanFactory();
        beans.addBean("meters", meters);
        controller = new OrderController(db, RestClient.builder().build(), "http://pay",
                beans.getBeanProvider(io.micrometer.core.instrument.MeterRegistry.class));
    }

    @AfterEach
    void tearDown() {
        try {
            for (Long orderNo : insertedOrders) {
                db.update("DELETE FROM orders WHERE order_no=?", orderNo);
            }
        } finally {
            if (meters != null) meters.close();
            if (dataSource != null) dataSource.close();
        }
    }

    private OrderController.PurchaseNumbers req(String... purchaseNos) {
        List<JsonNode> nodes = new ArrayList<>(purchaseNos.length);
        for (String p : purchaseNos) {
            nodes.add(json.getNodeFactory().textNode(p));
        }
        return new OrderController.PurchaseNumbers(nodes);
    }

    @Test
    void batchLookupV2ReturnsExplicitFoundWithUserIdAndExplicitNotFoundWhileKeepingV1Compatible() {
        long order1 = id(newId()), purchase1 = id(newId()), user1 = id(newId()), res1 = id(newId());
        long order2 = id(newId()), purchase2 = id(newId()), user2 = id(newId()), res2 = id(newId());
        long missingPurchase = id(newId());
        insertedOrders.add(order1);
        insertedOrders.add(order2);

        Instant expire1 = Instant.parse("2026-06-01T12:15:00Z");
        db.update("""
                INSERT INTO orders(order_no,purchase_no,user_id,order_type,reservation_id,snapshot,amount_fen,credits,status,fulfillment_status,expire_at)
                VALUES (?,?,?,'SECKILL',?,'{"packageId":"1","packageVersion":1,"amountFen":45,"credits":20,"campaignId":"2"}',45,20,'PENDING_PAYMENT','NONE',?)
                """, order1, purchase1, user1, res1, LocalDateTime.ofInstant(expire1, ZoneOffset.UTC));
        db.update("""
                INSERT INTO orders(order_no,purchase_no,user_id,order_type,reservation_id,snapshot,amount_fen,credits,status,fulfillment_status,expire_at)
                VALUES (?,?,?,'SECKILL',?,'{"packageId":"1","packageVersion":1,"amountFen":45,"credits":20,"campaignId":"2"}',45,20,'CLOSED','NONE',NULL)
                """, order2, purchase2, user2, res2);

        // Request includes duplicate purchase1 + missingPurchase to verify deduplication & explicit NOT_FOUND.
        var items = controller.batchLookupV2(req(
                Long.toString(purchase1),
                Long.toString(missingPurchase),
                Long.toString(purchase2),
                Long.toString(purchase1)));

        assertEquals(3, items.size());

        var first = items.get(0);
        assertEquals(Long.toString(purchase1), first.purchaseNo());
        assertEquals(Long.toString(user1), first.userId());
        assertEquals(BatchOrderItem.FOUND, first.result());
        assertNotNull(first.order());
        assertEquals(Long.toString(order1), first.order().orderNo());
        assertEquals("PENDING_PAYMENT", first.order().orderStatus());
        assertEquals("NONE", first.order().fulfillmentStatus());
        assertEquals(expire1, first.order().expireAt());
        assertEquals(45L, first.order().amountFen());
        assertEquals(20L, first.order().credits());
        assertEquals(Long.toString(res1), first.order().reservationId());

        var second = items.get(1);
        assertEquals(Long.toString(missingPurchase), second.purchaseNo());
        assertNull(second.userId());
        assertEquals(BatchOrderItem.NOT_FOUND, second.result());
        assertNull(second.order());

        var third = items.get(2);
        assertEquals(Long.toString(purchase2), third.purchaseNo());
        assertEquals(Long.toString(user2), third.userId());
        assertEquals(BatchOrderItem.FOUND, third.result());
        assertNotNull(third.order());
        assertEquals(Long.toString(order2), third.order().orderNo());
        assertEquals("CLOSED", third.order().orderStatus());
        assertNull(third.order().expireAt());

        assertEquals(1L, meters.get("ai.order.stage").tag("stage", "batch_lookup_v2").tag("outcome", "ok").timer().count());

        // Legacy v1 endpoint remains completely intact for rolling upgrades.
        var v1 = controller.batchLookup(req(Long.toString(purchase1), Long.toString(missingPurchase), Long.toString(purchase2)));
        assertEquals(2, v1.size());
        assertEquals(Long.toString(order1), v1.get(Long.toString(purchase1)).orderNo());
        assertEquals(Long.toString(order2), v1.get(Long.toString(purchase2)).orderNo());
        assertFalse(v1.containsKey(Long.toString(missingPurchase)));
    }

    @Test
    void batchLookupV2RejectsInvalidInputs() {
        assertThrows(IllegalArgumentException.class, () -> controller.batchLookupV2(null));
        assertThrows(IllegalArgumentException.class, () -> controller.batchLookupV2(new OrderController.PurchaseNumbers(List.of())));
        assertThrows(IllegalArgumentException.class, () -> controller.batchLookupV2(
                new OrderController.PurchaseNumbers(List.of(json.getNodeFactory().numberNode(123)))));
        assertThrows(IllegalArgumentException.class, () -> controller.batchLookupV2(req("0")));
        var tooMany = new ArrayList<JsonNode>();
        for (int i = 1; i <= 65; i++) tooMany.add(json.getNodeFactory().textNode(Integer.toString(i)));
        assertThrows(IllegalArgumentException.class, () -> controller.batchLookupV2(new OrderController.PurchaseNumbers(tooMany)));
        assertEquals(5L, meters.get("ai.order.stage").tag("stage", "batch_lookup_v2").tag("outcome", "error").timer().count());
    }
}
