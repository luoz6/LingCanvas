package com.lingcanvas.ai.creation;

import com.lingcanvas.ai.outbox.LocalEvents;
import com.lingcanvas.ai.trade.TradeMessages;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import static com.lingcanvas.ai.trade.Trade.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

@EnabledIfEnvironmentVariable(named = "AI_V0_TEST", matches = "true")
class GrantConcurrencyTest {
    @Test
    void differentUsersMayInsertAdjacentGrantsConcurrently() throws Exception {
        var source = new DriverManagerDataSource(
                "jdbc:mysql://127.0.0.1:13316/ai_creation_db?allowPublicKeyRetrieval=true&useSSL=false",
                "ai_creation", System.getenv("AI_TEST_CREATION_PASSWORD"));
        var tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        // Rendezvous after any prior reads so the former gap-lock cycle is deterministic.
        var beforeInsert = new CyclicBarrier(2);
        var db = new JdbcTemplate(source) {
            @Override
            public int update(String sql, Object... args) {
                if (sql.contains("INSERT INTO credit_ledger")) {
                    try {
                        beforeInsert.await(5, TimeUnit.SECONDS);
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                }
                return super.update(sql, args);
            }
        };
        var events = mock(LocalEvents.class);
        var account = new CreditAccount(db, new TradeMessages(null, events, null), new GrantReceipts(db, events));
        long base = id(newId()) / 2;
        var pool = Executors.newFixedThreadPool(2);
        try {
            var futures = new java.util.ArrayList<Future<?>>();
            for (int i = 0; i < 2; i++) {
                var order = Long.toString(base + i);
                String user = newId();
                futures.add(pool.submit(() -> tx.executeWithoutResult(status -> {
                    status.setRollbackOnly();
                    account.grant(new Paid(order, user, null, 100), order);
                    assertEquals(100, account.balance(id(user)).granted());
                    assertEquals(1, account.ledger(id(user)).size());
                })));
            }
            for (var future : futures) future.get(12, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
    }
}
