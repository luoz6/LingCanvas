package com.lingcanvas.ai.campaign;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.PreparedStatement;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementSetter;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.web.server.ResponseStatusException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class PurchaseReplayTest {
    @Test
    void sharedWaiterTimesOutWithoutCancellingTheQueryOrStartingAnotherOne() throws Exception {
        var db = mock(JdbcTemplate.class);
        var statement = mock(PreparedStatement.class);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var hit = new PurchaseReplay.Committed("42",new byte[32]);
        doAnswer(invocation -> {
            invocation.getArgument(1,PreparedStatementSetter.class).setValues(statement);
            entered.countDown();
            assertTrue(release.await(5,TimeUnit.SECONDS));
            return List.of(hit);
        }).when(db).query(anyString(),any(PreparedStatementSetter.class),any(RowMapper.class));
        var workers = Executors.newFixedThreadPool(2);
        var meters = new SimpleMeterRegistry();
        try {
            var replay = new PurchaseReplay(db,meters,1,100,300,1);
            var key = new PurchaseReplay.Key(7,"one");
            var leader = workers.submit(() -> replay.find(key));
            assertTrue(entered.await(5,TimeUnit.SECONDS));
            var follower = workers.submit(() -> assertThrows(ResponseStatusException.class,() -> replay.find(key)));
            var error = follower.get(2,TimeUnit.SECONDS);
            assertEquals(503,error.getStatusCode().value());
            assertEquals("PURCHASE_RESULT_UNKNOWN",error.getReason());
            assertFalse(leader.isDone());
            release.countDown();
            assertSame(hit,leader.get(5,TimeUnit.SECONDS).orElseThrow());
            assertSame(hit,replay.find(key).orElseThrow());
            verify(statement).setQueryTimeout(1);
            verify(db).query(anyString(),any(PreparedStatementSetter.class),any(RowMapper.class));
        } finally {
            release.countDown();
            workers.shutdownNow();
            meters.close();
        }
    }
}
