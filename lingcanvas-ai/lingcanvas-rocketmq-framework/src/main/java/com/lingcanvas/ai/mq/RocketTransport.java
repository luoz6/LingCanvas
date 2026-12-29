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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** One producer per process. The subscriber owns and closes the returned consumer. */
public final class RocketTransport implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(RocketTransport.class);
    private static final int SDK_DEFAULT_PUSH_THREADS = 20;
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
        publish(topic, key, body, deliverAt, Map.of());
    }

    public void publish(String topic, String key, byte[] body, Instant deliverAt, Map<String, String> properties) throws ClientException {
        producer.send(message(topic,key,body,deliverAt,properties));
    }

    /** Callers must keep completion callbacks nonblocking and free of JDBC work. */
    public CompletableFuture<?> publishAsync(String topic, String key, byte[] body, Instant deliverAt, Duration timeout) {
        return publishAsync(topic, key, body, deliverAt, timeout, Map.of());
    }

    public CompletableFuture<?> publishAsync(String topic, String key, byte[] body, Instant deliverAt, Duration timeout,
                                             Map<String, String> properties) {
        return deadlineProducer.sendAsync(message(topic,key,body,deliverAt,properties))
                .orTimeout(timeout.toNanos(),TimeUnit.NANOSECONDS);
    }

    public void publishWithin(String topic, String key, byte[] body, Instant deliverAt, Duration timeout)
            throws ExecutionException, InterruptedException, TimeoutException {
        publishWithin(topic, key, body, deliverAt, timeout, Map.of());
    }

    public void publishWithin(String topic, String key, byte[] body, Instant deliverAt, Duration timeout,
                              Map<String, String> properties)
            throws ExecutionException, InterruptedException, TimeoutException {
        var send = deadlineProducer.sendAsync(message(topic,key,body,deliverAt,properties));
        try {
            send.get(timeout.toNanos(),TimeUnit.NANOSECONDS);
        } catch (InterruptedException | TimeoutException notAcknowledged) {
            send.cancel(false);
            throw notAcknowledged;
        }
    }

    private Message message(String topic, String key, byte[] body, Instant deliverAt, Map<String, String> properties) {
        var message = provider.newMessageBuilder().setTopic(topic).setKeys(key).setBody(body);
        if (deliverAt != null) {
            message.setDeliveryTimestamp(deliverAt.toEpochMilli());
        }
        if (properties != null && !properties.isEmpty()) {
            properties.forEach(message::addProperty);
        }
        return message.build();
    }

    public int configuredConsumerThreads(String group) {
        int threads = consumerThreads.applyAsInt(group);
        if (threads < 0) throw new IllegalArgumentException("Invalid RocketMQ consumption thread count for " + group);
        return threads;
    }

    public PushConsumer subscribe(String group, Map<String, FilterExpression> topics,
                                  MessageListener listener) throws ClientException {
        int threads = configuredConsumerThreads(group);
        var builder = provider.newPushConsumerBuilder().setClientConfiguration(config)
                .setConsumerGroup(group).setSubscriptionExpressions(topics)
                .setMessageListener(listener);
        if (threads > 0) builder.setConsumptionThreadCount(threads);
        LOG.info("Starting RocketMQ PushConsumer group={} topics={} configuredThreads={} effectiveThreads={}",
                group, topics.keySet(), threads,
                threads > 0 ? Integer.toString(threads) : SDK_DEFAULT_PUSH_THREADS + " (sdk-default)");
        return builder.build();
    }

    public SimpleConsumer simpleSubscribe(String group, Map<String, FilterExpression> topics,
                                          Duration awaitDuration) throws ClientException {
        LOG.info("Starting RocketMQ SimpleConsumer group={} topics={} awaitSeconds={}",
                group, topics.keySet(), awaitDuration.toSeconds());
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
