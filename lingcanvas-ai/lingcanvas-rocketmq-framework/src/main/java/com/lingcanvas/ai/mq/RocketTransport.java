package com.lingcanvas.ai.mq;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.ToIntFunction;
import org.apache.rocketmq.client.apis.ClientConfiguration;
import org.apache.rocketmq.client.apis.ClientException;
import org.apache.rocketmq.client.apis.ClientServiceProvider;
import org.apache.rocketmq.client.apis.consumer.FilterExpression;
import org.apache.rocketmq.client.apis.consumer.MessageListener;
import org.apache.rocketmq.client.apis.consumer.PushConsumer;
import org.apache.rocketmq.client.apis.consumer.SimpleConsumer;
import org.apache.rocketmq.client.apis.message.Message;
import org.apache.rocketmq.client.apis.producer.Producer;

/** One producer per process. The subscriber owns and closes the returned consumer. */
public final class RocketTransport implements AutoCloseable {
    private final ClientServiceProvider provider = ClientServiceProvider.loadService();
    private final ClientConfiguration config;
    private final Producer producer;
    private final Producer deadlineProducer;
    private final ToIntFunction<String> consumerThreads;

    public RocketTransport(String endpoints, boolean tls) throws ClientException {
        this(endpoints,tls,group -> 0);
    }

    public RocketTransport(String endpoints, boolean tls, ToIntFunction<String> consumerThreads) throws ClientException {
        config = ClientConfiguration.newBuilder().setEndpoints(endpoints).enableSsl(tls).build();
        this.consumerThreads = consumerThreads;
        producer = provider.newProducerBuilder().setClientConfiguration(config).setMaxAttempts(2).build();
        try {
            var bounded = ClientConfiguration.newBuilder().setEndpoints(endpoints).enableSsl(tls)
                    .setRequestTimeout(Duration.ofSeconds(5)).build();
            deadlineProducer = provider.newProducerBuilder().setClientConfiguration(bounded).setMaxAttempts(1).build();
        } catch (ClientException | RuntimeException failure) {
            try { producer.close(); } catch (IOException closeFailure) { failure.addSuppressed(closeFailure); }
            throw failure;
        }
    }

    public void publish(String topic, String key, byte[] body, Instant deliverAt) throws ClientException {
        producer.send(message(topic,key,body,deliverAt));
    }

    /** Callers must keep completion callbacks nonblocking and free of JDBC work. */
    public CompletableFuture<?> publishAsync(String topic, String key, byte[] body, Instant deliverAt, Duration timeout) {
        return deadlineProducer.sendAsync(message(topic,key,body,deliverAt))
                .orTimeout(timeout.toNanos(),TimeUnit.NANOSECONDS);
    }

    public void publishWithin(String topic, String key, byte[] body, Instant deliverAt, Duration timeout)
            throws ExecutionException, InterruptedException, TimeoutException {
        var send = deadlineProducer.sendAsync(message(topic,key,body,deliverAt));
        try {
            send.get(timeout.toNanos(),TimeUnit.NANOSECONDS);
        } catch (InterruptedException | TimeoutException notAcknowledged) {
            send.cancel(false);
            throw notAcknowledged;
        }
    }

    private Message message(String topic, String key, byte[] body, Instant deliverAt) {
        var message = provider.newMessageBuilder().setTopic(topic).setKeys(key).setBody(body);
        if (deliverAt != null) {
            message.setDeliveryTimestamp(deliverAt.toEpochMilli());
        }
        return message.build();
    }

    public PushConsumer subscribe(String group, Map<String, FilterExpression> topics,
                                  MessageListener listener) throws ClientException {
        int threads = consumerThreads.applyAsInt(group);
        if (threads < 0) throw new IllegalArgumentException("Invalid RocketMQ consumption thread count for " + group);
        var builder = provider.newPushConsumerBuilder().setClientConfiguration(config)
                .setConsumerGroup(group).setSubscriptionExpressions(topics)
                .setMessageListener(listener);
        if (threads > 0) builder.setConsumptionThreadCount(threads);
        return builder.build();
    }

    public SimpleConsumer simpleSubscribe(String group, Map<String, FilterExpression> topics,
                                          Duration awaitDuration) throws ClientException {
        return provider.newSimpleConsumerBuilder().setClientConfiguration(config)
                .setConsumerGroup(group).setSubscriptionExpressions(topics)
                .setAwaitDuration(awaitDuration).build();
    }

    @Override
    public void close() throws IOException {
        try (var bounded = deadlineProducer) {
            producer.close();
        }
    }
}
