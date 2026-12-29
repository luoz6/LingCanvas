package com.lingcanvas.ai.trade;

import com.lingcanvas.ai.mq.RocketTransport;
import com.lingcanvas.ai.outbox.LocalEvents;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.io.IOException;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import org.apache.rocketmq.client.apis.ClientException;
import org.apache.rocketmq.client.apis.consumer.ConsumeResult;
import org.apache.rocketmq.client.apis.consumer.FilterExpression;
import org.apache.rocketmq.client.apis.consumer.PushConsumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.retry.support.RetryTemplate;

public final class TradeMessages {
    private static final Logger LOG = LoggerFactory.getLogger(TradeMessages.class);
    private static final RetryTemplate LOCK_RETRY = RetryTemplate.builder().maxAttempts(3)
            .uniformRandomBackoff(15, 60).retryOn(PessimisticLockingFailureException.class).build();

    private final RocketTransport transport;
    private final LocalEvents events;
    private final ObjectMapper json;
    private final MeterRegistry meters;

    public TradeMessages(RocketTransport transport, LocalEvents events, ObjectMapper json) {
        this(transport, events, json, null);
    }

    public TradeMessages(RocketTransport transport, LocalEvents events, ObjectMapper json, MeterRegistry meters) {
        this.transport = transport;
        this.events = events;
        this.json = json;
        this.meters = meters;
    }

    public RocketTransport transport() { return transport; }
    public LocalEvents events() { return events; }
    public ObjectMapper json() { return json; }
    public MeterRegistry meters() { return meters; }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof TradeMessages other)) return false;
        return Objects.equals(transport, other.transport) && Objects.equals(events, other.events)
                && Objects.equals(json, other.json);
    }

    @Override
    public int hashCode() {
        return Objects.hash(transport, events, json);
    }

    private static String text(JsonNode node, String field) {
        String value = node.path(field).textValue();
        if (value == null || value.isBlank()) throw new IllegalArgumentException("Invalid " + field);
        return value;
    }

    private static void validate(String topic, JsonNode envelope) {
        var version = envelope.path("schemaVersion");
        if (!version.isIntegralNumber() || !version.canConvertToInt() || version.intValue() != 1) {
            throw new IllegalArgumentException("Unsupported schemaVersion");
        }
        String eventId = text(envelope, "eventId");
        if (!UUID.fromString(eventId).toString().equals(eventId)) throw new IllegalArgumentException("Invalid eventId");
        String trace = text(envelope, "traceId");
        if (trace.length() > 128 || !trace.equals(trace.strip())) throw new IllegalArgumentException("Invalid traceId");
        String biz = text(envelope, "bizId");
        Trade.id(biz);
        var payload = envelope.path("payload");
        String key = switch (topic) {
            case Trade.CREATE, Trade.TERMINATE, Trade.CAMPAIGN_CONFIRM -> "purchaseNo";
            case Trade.EXPIRE, Trade.CLOSE_REQUEST, Trade.PAYMENT_CLOSED, Trade.ORDER_CLOSED,
                    Trade.PAID, Trade.CONFIRMED, Trade.GRANTED -> "orderNo";
            case Trade.READY -> "taskId";
            default -> throw new IllegalArgumentException("Unsupported trade topic");
        };
        if (!biz.equals(text(payload, key))) throw new IllegalArgumentException("Mismatched bizId");
    }

    public record Parsed<T>(String eventId, String traceId, T payload) {}

    public <T> Parsed<T> parse(String topic, Class<T> type,
                               org.apache.rocketmq.client.apis.message.MessageView message) throws IOException {
        ObjectReader reader = json.readerFor(JsonNode.class)
                .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        var buffer = message.getBody();
        byte[] bytes = new byte[buffer.remaining()];
        buffer.get(bytes);
        JsonNode envelope = reader.readTree(bytes);
        validate(topic, envelope);
        String eventId = envelope.get("eventId").textValue();
        String trace = envelope.get("traceId").textValue();
        T value = json.treeToValue(envelope.get("payload"), type);
        return new Parsed<>(eventId, trace, value);
    }

    public <T> PushConsumer listen(String group, String topic, Class<T> type,
                                   BiConsumer<T, String> apply) throws ClientException {
        return listen(group,topic,type,Runnable::run,apply);
    }

    public <T> PushConsumer listen(String group, String topic, Class<T> type, Consumer<Runnable> databaseBudget,
                                   BiConsumer<T, String> apply) throws ClientException {
        return listen(group,topic,type,(value,work) -> databaseBudget.accept(work),apply);
    }

    public <T> PushConsumer listen(String group, String topic, Class<T> type, BiConsumer<T,Runnable> databaseBudget,
                                   BiConsumer<T, String> apply) throws ClientException {
        return listen(group,topic,type,databaseBudget,apply,() -> {});
    }

    public <T> PushConsumer listen(String group, String topic, Class<T> type, BiConsumer<T,Runnable> databaseBudget,
                                   BiConsumer<T, String> apply,Runnable onDelivery) throws ClientException {
        return listen(group,topic,type,databaseBudget,apply,message -> onDelivery.run());
    }

    public <T> PushConsumer listen(String group, String topic, Class<T> type, BiConsumer<T,Runnable> databaseBudget,
                                   BiConsumer<T, String> apply,
                                   Consumer<org.apache.rocketmq.client.apis.message.MessageView> onDelivery) throws ClientException {
        ObjectReader reader = json.readerFor(JsonNode.class)
                .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        return transport.subscribe(group, Map.of(topic, FilterExpression.SUB_ALL), message -> {
            onDelivery.accept(message);
            if (meters != null) {
                boolean redelivery = message.getDeliveryAttempt() > 1;
                meters.counter("ai.trade.consume.deliveries", "group", group, "topic", topic,
                        "redelivery", Boolean.toString(redelivery)).increment();
                long scheduledOrBorn = message.getDeliveryTimestamp().orElse(message.getBornTimestamp());
                long ageMs = System.currentTimeMillis() - scheduledOrBorn;
                if (scheduledOrBorn > 0 && ageMs >= 0) {
                    meters.timer("ai.trade.consume.delivery.age", "group", group, "topic", topic)
                            .record(ageMs, TimeUnit.MILLISECONDS);
                }
            }
            String eventId;
            String trace;
            T value;
            try {
                var buffer = message.getBody();
                byte[] bytes = new byte[buffer.remaining()];
                buffer.get(bytes);
                JsonNode envelope = reader.readTree(bytes);
                validate(topic, envelope);
                eventId = envelope.get("eventId").textValue();
                trace = envelope.get("traceId").textValue();
                value = json.treeToValue(envelope.get("payload"), type);
            } catch (IOException | IllegalArgumentException invalid) {
                // Do not register malformed input as consumed or retry it in this process.
                LOG.error("Rejected trade event topic={} message={} type={}", topic, message.getMessageId(),
                        invalid.getClass().getSimpleName());
                if (meters != null) {
                    meters.counter("ai.trade.consume.ack", "group", group, "topic", topic, "outcome", "invalid").increment();
                }
                return ConsumeResult.FAILURE;
            }
            var txSample = meters == null ? null : Timer.start(meters);
            String txOutcome = "rolled_back";
            try {
                // LocalEvents starts a new transaction on each attempt, including the deduplication insert.
                LOCK_RETRY.execute(context -> {
                    if (meters != null) {
                        meters.counter("ai.trade.consume.attempts", "group", group, "topic", topic,
                                "retry", Boolean.toString(context.getRetryCount() > 0)).increment();
                    }
                    databaseBudget.accept(value,() -> events.consumeOnce(group,eventId,() -> apply.accept(value,trace)));
                    return null;
                });
                txOutcome = "committed";
                if (meters != null) {
                    meters.counter("ai.trade.consume.ack", "group", group, "topic", topic, "outcome", "success").increment();
                }
                return ConsumeResult.SUCCESS;
            } catch (RejectedExecutionException busy) {
                txOutcome = "busy";
                if (meters != null) {
                    meters.counter("ai.trade.consume.ack", "group", group, "topic", topic, "outcome", "busy").increment();
                }
                return ConsumeResult.FAILURE;
            } catch (Exception e) {
                LOG.error("Transaction failed on {} message {}", topic, message.getMessageId(), e);
                if (meters != null) {
                    meters.counter("ai.trade.consume.ack", "group", group, "topic", topic, "outcome", "failure").increment();
                }
                return ConsumeResult.FAILURE;
            } finally {
                if (txSample != null) {
                    txSample.stop(meters.timer("ai.trade.consume.transaction", "group", group, "topic", topic,
                            "outcome", txOutcome));
                }
            }
        });
    }
}
