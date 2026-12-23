package com.lingcanvas.ai.trade;

import com.lingcanvas.ai.mq.RocketTransport;
import com.lingcanvas.ai.outbox.LocalEvents;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import java.io.IOException;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;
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

public record TradeMessages(RocketTransport transport, LocalEvents events, ObjectMapper json) {
    private static final Logger LOG = LoggerFactory.getLogger(TradeMessages.class);
    private static final RetryTemplate LOCK_RETRY = RetryTemplate.builder().maxAttempts(3)
            .uniformRandomBackoff(15, 60).retryOn(PessimisticLockingFailureException.class).build();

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
                return ConsumeResult.FAILURE;
            }
            try {
                // LocalEvents starts a new transaction on each attempt, including the deduplication insert.
                LOCK_RETRY.execute(context -> {
                    databaseBudget.accept(value,() -> events.consumeOnce(group,eventId,() -> apply.accept(value,trace)));
                    return null;
                });
                return ConsumeResult.SUCCESS;
            } catch (RejectedExecutionException busy) {
                return ConsumeResult.FAILURE;
            } catch (Exception e) {
                LOG.error("Transaction failed on {} message {}", topic, message.getMessageId(), e);
                return ConsumeResult.FAILURE;
            }
        });
    }
}
