package com.lingcanvas.ai.pay;

import com.lingcanvas.ai.outbox.LocalEvents;
import com.lingcanvas.ai.trade.TradeMessages;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import static com.lingcanvas.ai.trade.Trade.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@EnabledIfEnvironmentVariable(named = "AI_CREATION_TEST_PORT", matches = "[0-9]+")
class PaymentConcurrencyTest {
    private final DriverManagerDataSource source = new DriverManagerDataSource(
            "jdbc:mysql://127.0.0.1:" + System.getenv("AI_CREATION_TEST_PORT") + "/ai_pay_db?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&allowPublicKeyRetrieval=true&useSSL=false",
            "task_test", System.getenv("AI_CREATION_TEST_PASSWORD"));
    private final TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(source));
    private final JdbcTemplate db = new JdbcTemplate(source);
    private final LocalEvents events = mock(LocalEvents.class);
    private final MockPaymentController pay = new MockPaymentController(db, tx, events);
    private final PaymentClosure closure = new PaymentClosure(db,new TradeMessages(null,events,null));

    private void close(PaymentRequest request) {
        tx.executeWithoutResult(status -> closure.close(
                new CloseRequest(request.orderNo(),request.amountFen(),request.expireAt()),"trace"));
    }

    @Test
    void twoNeverInitiatedPaymentsCloseWithoutNumbersAndRejectLateSubmissions() {
        for (int i=0; i<2; i++) {
            var request = new PaymentRequest(newId(),100,Instant.now().minusSeconds(60).truncatedTo(ChronoUnit.MILLIS));
            close(request);
            close(request);
            var payment = pay.lookup(request.orderNo());
            assertEquals("CLOSED",payment.status());
            assertNull(payment.paymentNo());
            assertThrows(ResponseStatusException.class,() -> pay.pay(request));
            assertThrows(ResponseStatusException.class,() -> pay.pay(
                    new PaymentRequest(request.orderNo(),100,Instant.now().plusSeconds(60))));
            assertEquals(payment,pay.lookup(request.orderNo()));
            verify(events,never()).append(eq(CONFIRMED),eq(request.orderNo()),any(),any(),any());
        }
    }

    @Test
    void closeRejectsWrongAmountOrDeadlineAndCanCloseUnclaimedInit() {
        var request = new PaymentRequest(newId(),100,Instant.now().minusSeconds(60).truncatedTo(ChronoUnit.MILLIS));
        db.update("""
                INSERT INTO payment(order_no,payment_no,channel,amount_fen,expire_at,status)
                VALUES (?,?,'MOCK',100,?,'INIT')
                """,id(request.orderNo()),id(newId()),java.sql.Timestamp.from(request.expireAt()));
        assertThrows(org.springframework.dao.EmptyResultDataAccessException.class, () ->
                close(new PaymentRequest(request.orderNo(),101,request.expireAt())));
        assertThrows(org.springframework.dao.EmptyResultDataAccessException.class, () ->
                close(new PaymentRequest(request.orderNo(),100,request.expireAt().minusSeconds(1))));
        assertEquals("INIT",pay.lookup(request.orderNo()).status());
        verifyNoInteractions(events);
        close(request);
        assertEquals("CLOSED",pay.lookup(request.orderNo()).status());
        verify(events).append(eq(PAYMENT_CLOSED),eq(request.orderNo()),eq("trace"),any(PaymentClosed.class),isNull());
    }

    @Test
    void pendingResultNeverBecomesClosedByTimeoutAlone() {
        var request = new PaymentRequest(newId(),100,Instant.now().minusSeconds(60).truncatedTo(ChronoUnit.MILLIS));
        long order = id(request.orderNo());
        db.update("""
                INSERT INTO payment(order_no,payment_no,channel,amount_fen,expire_at,status)
                VALUES (?,?,'MOCK',100,?,'PAYING')
                """,order,id(newId()),java.sql.Timestamp.from(request.expireAt()));
        close(request);
        close(request);
        assertEquals("CLOSING",pay.lookup(request.orderNo()).status());
        verifyNoInteractions(events);
        db.update("UPDATE payment SET status='PAID',channel_trade_no=CONCAT('MOCK-',payment_no) WHERE order_no=?",order);
        close(request);
        verify(events).append(eq(CONFIRMED),eq(request.orderNo()),eq("trace"),any(Confirmed.class),isNull());
        assertEquals("PAID",pay.lookup(request.orderNo()).status());
    }

    @Test
    void closeWaitsForInFlightPaymentAndRecoversReceipt() throws Exception {
        Instant deadline = db.queryForObject("SELECT UTC_TIMESTAMP(3)+INTERVAL 2 SECOND",
                java.time.LocalDateTime.class).toInstant(java.time.ZoneOffset.UTC);
        var request = new PaymentRequest(newId(),100,deadline);
        var held = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var payment = CompletableFuture.supplyAsync(() -> tx.execute(status -> {
            var paid = pay.pay(request);
            held.countDown();
            try {
                if (!release.await(10,TimeUnit.SECONDS)) throw new IllegalStateException("timeout");
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
            return paid;
        }));
        try {
            assertTrue(held.await(5,TimeUnit.SECONDS));
            // The deadline is evaluated on the database clock, not the Windows host clock.
            long until = System.nanoTime()+TimeUnit.SECONDS.toNanos(8);
            while (!db.queryForObject("SELECT UTC_TIMESTAMP(3)>=?",Boolean.class,
                    java.time.LocalDateTime.ofInstant(request.expireAt(),java.time.ZoneOffset.UTC))) {
                assertTrue(System.nanoTime()<until,"Database deadline was not reached");
                Thread.sleep(50);
            }
            var closing = CompletableFuture.runAsync(() -> close(request));
            assertThrows(TimeoutException.class,() -> closing.get(200,TimeUnit.MILLISECONDS));
            release.countDown();
            var paid = payment.get(5,TimeUnit.SECONDS);
            closing.get(5,TimeUnit.SECONDS);
            assertEquals(paid,pay.lookup(request.orderNo()));
            verify(events).append(eq(CONFIRMED),eq(request.orderNo()),eq("trace"),
                    eq(new Confirmed(request.orderNo(),paid.paymentNo(),"MOCK-"+paid.paymentNo(),100)),isNull());
            verify(events,never()).append(eq(PAYMENT_CLOSED),any(),any(),any(),any());
        } finally {
            release.countDown();
        }
    }

    @Test
    void retryWaitsForPaymentCommit() throws Exception {
        String order = newId();
        var worker = Executors.newSingleThreadExecutor();
        var written = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var request = new PaymentRequest(order, 100, Instant.now().plusSeconds(30).truncatedTo(ChronoUnit.MILLIS));
        var writer = worker.submit(() -> tx.execute(status -> {
            var result = pay.pay(request);
            written.countDown();
            try {
                if (!release.await(8, TimeUnit.SECONDS)) throw new IllegalStateException("commit latch");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
            return result;
        }));
        try {
            assertTrue(written.await(8, TimeUnit.SECONDS));
            CompletableFuture<Payment> lookup = CompletableFuture.supplyAsync(() -> pay.lookup(order));
            assertThrows(TimeoutException.class, () -> lookup.get(300, TimeUnit.MILLISECONDS));
            release.countDown();
            Payment paid = writer.get(4, TimeUnit.SECONDS);
            assertEquals("PAID", paid.status());
            assertEquals(paid, lookup.get(4, TimeUnit.SECONDS));
        } finally {
            release.countDown();
            worker.shutdown();
            if (worker.awaitTermination(10, TimeUnit.SECONDS) && !writer.isCancelled()) {
                Payment saved = writer.get();
                db.update("DELETE FROM payment WHERE order_no=? AND payment_no=? AND channel='MOCK'",
                        id(order), id(saved.paymentNo()));
            }
        }
    }

    @Test
    void lockTimeoutDoesNotMeanPaymentMissing() {
        String order = newId();
        tx.executeWithoutResult(status -> {
            status.setRollbackOnly();
            pay.pay(new PaymentRequest(order, 100, Instant.now().plusSeconds(30).truncatedTo(ChronoUnit.MILLIS)));
            var lookup = CompletableFuture.supplyAsync(() -> pay.lookup(order));
            var failure = assertThrows(ExecutionException.class, () -> lookup.get(6, TimeUnit.SECONDS));
            var error = assertInstanceOf(ResponseStatusException.class, failure.getCause());
            assertEquals(503, error.getStatusCode().value());
        });
    }
}
