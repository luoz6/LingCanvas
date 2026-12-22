package com.lingcanvas.ai.campaign;

import com.lingcanvas.ai.mq.RocketTransport;
import com.lingcanvas.ai.outbox.LocalEvents;
import com.lingcanvas.ai.trade.Trade;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.rocketmq.client.apis.consumer.ConsumeResult;
import org.apache.rocketmq.client.apis.consumer.FilterExpression;
import org.apache.rocketmq.client.apis.consumer.MessageListener;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;
import org.springframework.web.server.ResponseStatusException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@EnabledIfEnvironmentVariable(named = "AI_V0_TEST", matches = "true")
class InfrastructureTest {
    @Autowired LocalEvents events;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired RocketTransport transport;
    @Autowired ObjectMapper json;
    @Autowired RestClient client;
    @Autowired MeterRegistry meters;

    @ParameterizedTest
    @ValueSource(strings = {"ACTIVE", "DRAFT"})
    void originalPurchaseWinsOverConcurrentRepricingOrWithdrawal(String newStatus) {
        String product = Trade.newId();
        String key = UUID.randomUUID().toString();
        long user = Trade.id(Trade.newId());
        var input = new PurchaseController.Purchase("NORMAL", product, null, 1L);
        // No real creation event should escape this test fixture.
        var isolated = mock(LocalEvents.class);
        var orderLookup = new CampaignOrders(client,"http://localhost");
        var reservations = new CampaignReservations(jdbc);
        var admission = mock(CampaignAdmission.class);
        var winner = new PurchaseController(jdbc, tx, isolated, json, orderLookup,reservations,admission,
                new PurchaseReplay(jdbc,meters,1,100,300,1),meters,new CampaignDbBudget(meters,5,1,1,200),new CampaignRuntime(jdbc),mock(CampaignQueue.class));
        var gatedTx = new TransactionTemplate(tx.getTransactionManager()) {
            @Override
            public <T> T execute(TransactionCallback<T> action) {
                // Precisely after the first miss and before the second request locks the package.
                winner.submit(user, key, input);
                jdbc.update("UPDATE credit_package SET version=2, price_fen=999, status=? WHERE package_id=?",
                        newStatus, Trade.id(product));
                return super.execute(action);
            }
        };
        var retry = new PurchaseController(jdbc, gatedTx, isolated, json, orderLookup,reservations,admission,
                new PurchaseReplay(jdbc,meters,1,100,300,1),meters,new CampaignDbBudget(meters,5,1,1,200),new CampaignRuntime(jdbc),mock(CampaignQueue.class));
        jdbc.update("INSERT INTO credit_package(package_id,version,price_fen,credits,status) VALUES (?,1,100,10,'ACTIVE')",
                Trade.id(product));
        try {
            var accepted = retry.submit(user, key, input);
            assertEquals(winner.submit(user, key, input), accepted);
            assertEquals(100L, jdbc.queryForObject("""
                    SELECT snapshot->>'$.amountFen' FROM purchase_request WHERE user_id=? AND request_id=?
                    """, Long.class, user, key));
            var conflict = assertThrows(ResponseStatusException.class, () -> winner.submit(user, key,
                    new PurchaseController.Purchase("NORMAL", product, null, 2L)));
            assertEquals("IDEMPOTENCY_CONFLICT", conflict.getReason());
            verify(isolated, times(1)).append(eq(Trade.CREATE), eq(accepted.purchaseNo()), anyString(), any(), isNull());
        } finally {
            jdbc.update("DELETE FROM purchase_request WHERE user_id=? AND request_id=?", user, key);
            jdbc.update("DELETE FROM credit_package WHERE package_id=?", Trade.id(product));
        }
    }

    @Test
    void transactionsRollbackAndConsumersDeduplicate() {
        var id = UUID.randomUUID().toString();
        assertThrows(IllegalStateException.class, () -> events.append("ai-v0-probe", id, id, "test", null));
        tx.executeWithoutResult(status -> {
            events.append("ai-v0-probe", id, id, "test", null);
            status.setRollbackOnly();
        });
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM outbox_event WHERE biz_id=?", Integer.class, id));
        assertThrows(IllegalStateException.class, () -> events.consumeOnce("v0-idempotency", id, () -> {
            throw new IllegalStateException("simulated business failure");
        }));
        var count = new AtomicInteger();
        events.consumeOnce("v0-idempotency", id, count::incrementAndGet);
        events.consumeOnce("v0-idempotency", id, count::incrementAndGet);
        assertEquals(1, count.get());
    }

    @Test
    @EnabledIfEnvironmentVariable(named="AI_DLQ_TEST", matches="true")
    void verifiedDeadLetterReplayRetainsTheOriginalEnvelope() throws Exception {
        String group = "ai-v1b-check";
        // All consumers in the group apply the same rule, including across concurrent test processes.
        MessageListener listener=message -> {
            try {
                var envelope=json.readTree(StandardCharsets.UTF_8.decode(message.getBody()).toString());
                if (!envelope.path("payload").path("dlqProbe").asBoolean()) return ConsumeResult.SUCCESS;
                String id=envelope.path("eventId").asText();
                if (jdbc.queryForObject("SELECT COUNT(*) FROM outbox_replay WHERE event_id=?",Integer.class,id)==0) {
                    return ConsumeResult.FAILURE;
                }
                events.consumeOnce(group,id,()->{});
                return ConsumeResult.SUCCESS;
            } catch (Exception failure) {
                return ConsumeResult.FAILURE;
            }
        };
        var topics=Map.of("ai-v1b-probe",FilterExpression.SUB_ALL);
        try (var first=transport.subscribe(group,topics,listener);
             var second=transport.subscribe(group,topics,listener)) {
            var probes=new java.util.LinkedHashMap<String,String>();
            for (int i=0;i<2;i++) {
                String business=Trade.newId();
                String id=tx.execute(s -> events.append("ai-v1b-probe",business,UUID.randomUUID().toString(),
                        Map.of("orderNo",business,"dlqProbe",true),null));
                probes.put(id,business);
            }
            assertEquals(2,probes.size());
            var script=java.nio.file.Path.of("../../scripts/ai/Test-DeadLetter.ps1").toAbsolutePath().normalize();
            var jobs=new java.util.ArrayList<Process>();
            try {
                for (var probe : probes.entrySet()) {
                    jobs.add(new ProcessBuilder("pwsh","-NoProfile","-File",script.toString(),probe.getKey(),probe.getValue())
                            .redirectErrorStream(true).start());
                }
                for (var process : jobs) {
                    assertTrue(process.waitFor(180,TimeUnit.SECONDS),"DLQ replay timed out");
                    assertEquals(0,process.exitValue(),new String(process.getInputStream().readAllBytes(),StandardCharsets.UTF_8));
                }
            } finally {
                jobs.forEach(Process::destroy);
            }
            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(45);
            for (var probe : probes.entrySet()) {
                while (jdbc.queryForObject("""
                        SELECT COUNT(*) FROM outbox_replay r JOIN consumed_event c USING(event_id,consumer_group)
                         WHERE r.event_id=? AND r.consumer_group=? AND r.dlq_offset_id IS NOT NULL
                           AND r.previous_state='SENT' AND r.biz_id=?
                        """,Integer.class,probe.getKey(),group,probe.getValue())!=1) {
                    assertTrue(System.nanoTime()<deadline,"Missing replay or consumption for "+probe.getKey());
                    Thread.sleep(250);
                }
            }
        }
    }

    @Test
    void relayDeliversNormalScheduledAndOverdueMessages() throws Exception {
        String run = UUID.randomUUID().toString();
        // These adjacent IDs round to the same double. Check the JSON type as well as the value.
        String first = "992950774744588290";
        String second = "992950774744588291";
        Map<String, String> ids = new ConcurrentHashMap<>();
        Map<String, Long> received = new ConcurrentHashMap<>();
        CountDownLatch done = new CountDownLatch(3);
        String group = "ai-v0-check";
        try (var consumer = transport.subscribe(group, Map.of(
                "ai-v0-probe", FilterExpression.SUB_ALL, "ai-v0-delay", FilterExpression.SUB_ALL), message -> {
            try {
                var envelope = json.readTree(StandardCharsets.UTF_8.decode(message.getBody()).toString());
                if (run.equals(envelope.path("traceId").asText())) {
                    var kind = envelope.path("payload").asText();
                    var bizId = envelope.path("bizId");
                    ids.put(kind, bizId.isTextual() ? bizId.textValue() : "<non-string>");
                    events.consumeOnce(group, envelope.path("eventId").asText(), () -> {});
                    if (received.putIfAbsent(kind, System.currentTimeMillis()) == null) done.countDown();
                }
                return ConsumeResult.SUCCESS;
            } catch (Exception e) {
                return ConsumeResult.FAILURE;
            }
        })) {
            Instant due = Instant.now().plusSeconds(6);
            tx.executeWithoutResult(status -> {
                events.append("ai-v0-probe", first, run, "normal", null);
                events.append("ai-v0-delay", second, run, "scheduled", due);
                events.append("ai-v0-delay", first, run, "overdue", Instant.now().minusSeconds(5));
            });
            assertTrue(done.await(60, TimeUnit.SECONDS), () -> "Received " + received.keySet());
            assertEquals(Map.of("normal", first, "scheduled", second, "overdue", first), ids);
            assertTrue(received.get("scheduled") >= due.toEpochMilli() - 1000);
            assertEquals(3, jdbc.queryForObject("""
                    SELECT COUNT(*) FROM outbox_event o JOIN consumed_event c ON o.event_id=c.event_id
                     WHERE o.payload->>'$.traceId'=? AND o.state='SENT' AND c.consumer_group=?
                    """, Integer.class, run, group));
        }
    }
}
