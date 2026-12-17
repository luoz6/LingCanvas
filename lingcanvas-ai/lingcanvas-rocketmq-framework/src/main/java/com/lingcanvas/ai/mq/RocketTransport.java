package com.lingcanvas.ai.mq;

import java.io.IOException;
import java.time.Instant;
import java.util.Map;
import org.apache.rocketmq.client.apis.ClientConfiguration;
import org.apache.rocketmq.client.apis.ClientException;
import org.apache.rocketmq.client.apis.ClientServiceProvider;
import org.apache.rocketmq.client.apis.consumer.FilterExpression;
import org.apache.rocketmq.client.apis.consumer.MessageListener;
import org.apache.rocketmq.client.apis.consumer.PushConsumer;
import org.apache.rocketmq.client.apis.producer.Producer;

/** One producer per process. The subscriber owns and closes the returned consumer. */
public final class RocketTransport implements AutoCloseable {
    private final ClientServiceProvider provider = ClientServiceProvider.loadService();
    private final ClientConfiguration config;
    private final Producer producer;

    public RocketTransport(String endpoints, boolean tls) throws ClientException {
        config = ClientConfiguration.newBuilder().setEndpoints(endpoints).enableSsl(tls).build();
        producer = provider.newProducerBuilder().setClientConfiguration(config).setMaxAttempts(2).build();
    }

    public void publish(String topic, String key, byte[] body, Instant deliverAt) throws ClientException {
        var message = provider.newMessageBuilder().setTopic(topic).setKeys(key).setBody(body);
        if (deliverAt != null) {
            message.setDeliveryTimestamp(deliverAt.toEpochMilli());
        }
        producer.send(message.build());
    }

    public PushConsumer subscribe(String group, Map<String, FilterExpression> topics,
                                  MessageListener listener) throws ClientException {
        return provider.newPushConsumerBuilder().setClientConfiguration(config)
                .setConsumerGroup(group).setSubscriptionExpressions(topics)
                .setMessageListener(listener).build();
    }

    @Override
    public void close() throws IOException {
        producer.close();
    }
}
