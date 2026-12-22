package com.lingcanvas.ai.trade;

import com.lingcanvas.ai.mq.RocketTransport;
import com.lingcanvas.ai.outbox.LocalEvents;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.apache.rocketmq.client.apis.consumer.ConsumeResult;
import org.apache.rocketmq.client.apis.consumer.MessageListener;
import org.apache.rocketmq.client.apis.message.MessageView;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.CannotAcquireLockException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TradeMessagesTest {
    private static final String VALID = """
            {"eventId":"77974e16-d699-47b7-963c-c2fd11d1929a","traceId":"run","bizId":"123",
             "schemaVersion":1,"payload":{"orderNo":"123","userId":"8","credits":10}}
            """;
    private final LocalEvents events = mock(LocalEvents.class);
    private final AtomicInteger calls = new AtomicInteger();
    private MessageListener listener;

    @BeforeEach
    void setup() throws Exception {
        configure(Runnable::run);
    }

    private void configure(Consumer<Runnable> budget) throws Exception {
        var broker = mock(RocketTransport.class);
        var messages = new TradeMessages(broker, events, new ObjectMapper());
        messages.listen("group", Trade.PAID, Trade.Paid.class, budget, (p, trace) -> calls.incrementAndGet());
        var capture = ArgumentCaptor.forClass(MessageListener.class);
        verify(broker).subscribe(eq("group"), anyMap(), capture.capture());
        listener = capture.getValue();
    }

    private ConsumeResult receive(String body) {
        var message = mock(MessageView.class);
        when(message.getBody()).thenReturn(ByteBuffer.wrap(body.getBytes(StandardCharsets.UTF_8)));
        return listener.consume(message);
    }

    @ParameterizedTest
    @ValueSource(strings = {"1.0", "1.9", "\"1\"", "4294967297", "2", "null", "true"})
    void rejectsInvalidVersionBeforeDeduplication(String version) {
        assertEquals(ConsumeResult.FAILURE, receive(VALID.replace("Version\":1", "Version\":" + version)));
        verifyNoInteractions(events);
    }

    @Test
    void rejectsInvalidIdentifiers() {
        for (var bad : new String[]{
                VALID.replace("77974e16", "x"), VALID.replace("\"run\"", "\" \""),
                VALID.replace("bizId\":\"123\"", "bizId\":\"124\""),
                VALID.replace("orderNo\":\"123\"", "orderNo\":123"),
                VALID.replace("bizId\":\"123\"", "bizId\":123")}) {
            assertEquals(ConsumeResult.FAILURE, receive(bad));
        }
        verifyNoInteractions(events);
    }

    @Test
    void retriesLockFailuresAroundTheEntireTransaction() {
        doThrow(new CannotAcquireLockException("deadlock")).doAnswer(call -> {
            call.getArgument(2, Runnable.class).run();
            return null;
        }).when(events).consumeOnce(anyString(), anyString(), any());
        assertEquals(ConsumeResult.SUCCESS, receive(VALID));
        verify(events, times(2)).consumeOnce(anyString(), anyString(), any());
        assertEquals(1, calls.get());
    }

    @Test
    void exhaustedLockRetriesReturnFailure() {
        doThrow(new CannotAcquireLockException("deadlock")).when(events).consumeOnce(anyString(), anyString(), any());
        assertEquals(ConsumeResult.FAILURE, receive(VALID));
        verify(events, times(3)).consumeOnce(anyString(), anyString(), any());
    }

    @Test
    void exhaustedBudgetRequestsBrokerRetryBeforeCreatingDeduplicationRecord() throws Exception {
        configure(work -> { throw new RejectedExecutionException("budget exhausted"); });
        assertEquals(ConsumeResult.FAILURE,receive(VALID));
        verifyNoInteractions(events);
        assertEquals(0,calls.get());
    }
}
