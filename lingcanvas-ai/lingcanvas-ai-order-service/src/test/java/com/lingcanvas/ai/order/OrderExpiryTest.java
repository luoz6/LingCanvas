package com.lingcanvas.ai.order;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lingcanvas.ai.outbox.LocalEvents;
import com.lingcanvas.ai.trade.TradeMessages;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import static com.lingcanvas.ai.trade.Trade.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.http.HttpMethod.GET;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withNoContent;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

@EnabledIfEnvironmentVariable(named = "AI_CREATION_TEST_PORT", matches = "[0-9]+")
class OrderExpiryTest {
    private final DriverManagerDataSource source = new DriverManagerDataSource(
            "jdbc:mysql://127.0.0.1:" + System.getenv("AI_CREATION_TEST_PORT")
                    + "/ai_order_db?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&allowPublicKeyRetrieval=true&useSSL=false",
            "task_test",System.getenv("AI_CREATION_TEST_PASSWORD"));
    private final JdbcTemplate db = new JdbcTemplate(source);
    private final TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(source));
    private final LocalEvents events = mock(LocalEvents.class);
    private final TradeMessages messages = new TradeMessages(null,events,new ObjectMapper().findAndRegisterModules());
    private final OrderEvents orders = new OrderEvents(db,messages);
    private final OrderExpiry expiry = new OrderExpiry(db,messages,tx);
    private final Create create = new Create(newId(),newId(),"NORMAL",new Snapshot("123",1,100,20,null),null);
    private final String flashNumber=newId();

    @AfterEach
    void clear() {
        db.update("DELETE FROM orders WHERE purchase_no=?",id(create.purchaseNo()));
        db.update("DELETE FROM orders WHERE purchase_no=?",id(flashNumber));
    }

    private Expire createOrder(boolean expired) {
        tx.executeWithoutResult(s -> orders.create(create,"trace"));
        if (expired) db.update("""
                UPDATE orders SET expire_at=UTC_TIMESTAMP(3)-INTERVAL 60 SECOND WHERE purchase_no=?
                """,id(create.purchaseNo()));
        return db.queryForObject("SELECT order_no,expire_at FROM orders WHERE purchase_no=?",
                (r,i) -> new Expire(r.getString(1),r.getObject(2,LocalDateTime.class).toInstant(ZoneOffset.UTC)),
                id(create.purchaseNo()));
    }

    private String state(Expire e) {
        return db.queryForObject("SELECT status FROM orders WHERE order_no=?",String.class,id(e.orderNo()));
    }

    @Test
    void terminatedPurchaseCannotBeRecreatedByDelayedCreate() {
        var deadline=db.queryForObject("SELECT UTC_TIMESTAMP(3)-INTERVAL 1 MINUTE",LocalDateTime.class)
                .toInstant(ZoneOffset.UTC);
        var flash=new Create(flashNumber,newId(),"SECKILL",new Snapshot("123",1,45,20,"987"),newId(),deadline);
        tx.executeWithoutResult(s->orders.terminate(flash,"trace"));
        tx.executeWithoutResult(s->orders.create(flash,"trace"));
        tx.executeWithoutResult(s->orders.terminate(flash,"trace"));
        var view=new OrderController(db,RestClient.create(),"http://localhost").byPurchase(id(flashNumber),id(flash.userId())).getBody();
        assertNotNull(view);
        assertEquals("CLOSED",view.orderStatus());
        assertNull(view.expireAt());
        assertEquals(flash.reservationId(),view.reservationId());
        verify(events).append(ORDER_CLOSED,view.orderNo(),"trace",new OrderClosed(view.orderNo(),flashNumber,flash.reservationId()),null);
        verifyNoMoreInteractions(events);
    }

    @Test
    void campaignPaymentCarriesReservationAndPurchaseIdentity() {
        var deadline=db.queryForObject("SELECT UTC_TIMESTAMP(3)+INTERVAL 1 MINUTE",LocalDateTime.class)
                .toInstant(ZoneOffset.UTC);
        var flash=new Create(flashNumber,newId(),"SECKILL",new Snapshot("123",1,45,20,"987"),newId(),deadline);
        tx.executeWithoutResult(s->orders.terminate(flash,"trace"));
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM orders WHERE purchase_no=?",Integer.class,id(flashNumber)));
        tx.executeWithoutResult(s->orders.create(flash,"trace"));
        String number=db.queryForObject("SELECT order_no FROM orders WHERE purchase_no=?",String.class,id(flashNumber));
        tx.executeWithoutResult(s->orders.confirm(new Confirmed(number,"12","MOCK-12",45),"trace"));
        verify(events).append(PAID,number,"trace",new Paid(number,flash.userId(),flash.reservationId(),20,flashNumber),null);
    }

    @Test
    void ownerCancellationWaitsForPaymentClosureBeforePublishingFinalResult() {
        var e=createOrder(false);
        assertThrows(org.springframework.web.server.ResponseStatusException.class,()->expiry.cancel(e.orderNo(),id(newId())));
        assertEquals("PENDING_PAYMENT",state(e));
        expiry.cancel(e.orderNo(),id(create.userId()));
        expiry.cancel(e.orderNo(),id(create.userId()));
        assertEquals("CLOSING",state(e));
        verify(events).append(CLOSE_REQUEST,e.orderNo(),e.orderNo(),new CloseRequest(e.orderNo(),100,e.expireAt(),true),null);
        verify(events,never()).append(eq(ORDER_CLOSED),any(),any(),any(),any());
        tx.executeWithoutResult(s->expiry.closed(new PaymentClosed(e.orderNo(),100,e.expireAt(),null,
                e.expireAt().minusSeconds(1),true),"trace"));
        assertEquals("CLOSED",state(e));
        verify(events).append(ORDER_CLOSED,e.orderNo(),"trace",new OrderClosed(e.orderNo(),create.purchaseNo(),null),null);
    }

    @Test
    void replayPreservesDeadlineAndEarlyMessageCannotClose() {
        var e = createOrder(false);
        assertEquals(e,createOrder(false));
        tx.executeWithoutResult(s -> expiry.expire(e,"trace"));
        expiry.scan();
        assertEquals("PENDING_PAYMENT",state(e));
        verify(events).append(EXPIRE,e.orderNo(),"trace",e,e.expireAt());
        verifyNoMoreInteractions(events);
    }

    @Test
    void concurrentExpiryAndScanCloseOnlyOnce() throws Exception {
        var e = createOrder(true);
        var timer = CompletableFuture.runAsync(() -> tx.executeWithoutResult(s -> expiry.expire(e,"trace")));
        var scanner = CompletableFuture.runAsync(expiry::scan);
        CompletableFuture.allOf(timer,scanner).get(10,TimeUnit.SECONDS);
        assertEquals("CLOSING",state(e));
        verify(events).append(eq(CLOSE_REQUEST),eq(e.orderNo()),anyString(),
                eq(new CloseRequest(e.orderNo(),100,e.expireAt())),isNull());
        var closed = new PaymentClosed(e.orderNo(),100,e.expireAt(),null,Instant.now());
        for (int i=0;i<2;i++) tx.executeWithoutResult(s -> expiry.closed(closed,"trace"));
        assertEquals("CLOSED",state(e));
        verify(events).append(ORDER_CLOSED,e.orderNo(),"trace",new OrderClosed(e.orderNo(),create.purchaseNo(),null),null);
        for (int i=0;i<2;i++) tx.executeWithoutResult(s ->
                orders.confirm(new Confirmed(e.orderNo(),"12","MOCK-12",100),"trace"));
        assertEquals(1,exceptions(e,"PAYMENT_AFTER_CLOSE"));
        verify(events,never()).append(eq(PAID),any(),any(),any(),any());
        assertEquals("CLOSED",state(e));
    }

    @Test
    void staleClosingRechecksAndDelayedPaidConfirmationGrantsOnlyOnce() {
        var e = createOrder(true);
        expiry.scan();
        due(e);
        expiry.scan();
        expiry.scan();
        verify(events,times(2)).append(eq(CLOSE_REQUEST),eq(e.orderNo()),any(),any(),isNull());
        var paid = new Confirmed(e.orderNo(),"12","MOCK-12",100);
        for (int i=0;i<2;i++) tx.executeWithoutResult(s -> orders.confirm(paid,"trace"));
        tx.executeWithoutResult(s -> expiry.expire(e,"trace"));
        tx.executeWithoutResult(s -> expiry.closed(new PaymentClosed(e.orderNo(),100,e.expireAt(),null,Instant.now()),"trace"));
        assertEquals(1,exceptions(e,"CLOSURE_MISMATCH"));
        var conflict = new Confirmed(e.orderNo(),"13","MOCK-13",100);
        for (int i=0;i<2;i++) tx.executeWithoutResult(s -> orders.confirm(conflict,"trace"));
        assertEquals(1,exceptions(e,"PAYMENT_MISMATCH"));
        assertEquals("MOCK-12",db.queryForObject("SELECT channel_trade_no FROM orders WHERE order_no=?",String.class,id(e.orderNo())));
        assertEquals("PAID",state(e));
        verify(events).append(eq(PAID),eq(e.orderNo()),any(),any(),isNull());
    }

    @Test
    void timerAloneStartsClosure() {
        var e = createOrder(true);
        tx.executeWithoutResult(s -> expiry.expire(e,"timer"));
        assertEquals("CLOSING",state(e));
        verify(events).append(eq(CLOSE_REQUEST),eq(e.orderNo()),eq("timer"),any(),isNull());
    }

    private void due(Expire e) {
        db.update("UPDATE orders SET next_check_at=UTC_TIMESTAMP(3) WHERE order_no=?",id(e.orderNo()));
    }

    private int exceptions(Expire e,String reason) {
        return db.queryForObject("SELECT COUNT(*) FROM order_exception WHERE order_no=? AND reason=?",
                Integer.class,id(e.orderNo()),reason);
    }

    @Test
    void scanAloneBacksOffAndEscalatesWithoutClosing() {
        var e = createOrder(true);
        expiry.scan();
        assertEquals("CLOSING",state(e));
        for (int i=0;i<OrderExpiry.MAX_RECHECKS;i++) {
            due(e);
            expiry.scan();
            int seconds=db.queryForObject("SELECT TIMESTAMPDIFF(SECOND,updated_at,next_check_at) FROM orders WHERE order_no=?",
                    Integer.class,id(e.orderNo()));
            assertEquals(Math.min(1800,120 << i),seconds);
        }
        due(e);
        expiry.scan();
        expiry.scan();
        verify(events,times(1+OrderExpiry.MAX_RECHECKS)).append(eq(CLOSE_REQUEST),eq(e.orderNo()),any(),any(),isNull());
        assertEquals("CLOSING",state(e));
        assertEquals(1,exceptions(e,"CLOSE_UNRESOLVED"));
        tx.executeWithoutResult(s -> orders.confirm(new Confirmed(e.orderNo(),"12","MOCK-12",100),"trace"));
        assertEquals("PAID",state(e));
    }

    @Test
    void twoScannersCanClaimDisjointBatches() throws Exception {
        long owner=id(create.userId());
        var held=new java.util.concurrent.CountDownLatch(1);
        var release=new java.util.concurrent.CountDownLatch(1);
        var first=new java.util.concurrent.atomic.AtomicBoolean(true);
        doAnswer(call -> {
            if (first.getAndSet(false)) {
                held.countDown();
                assertTrue(release.await(15,TimeUnit.SECONDS));
            }
            return newId();
        }).when(events).append(eq(CLOSE_REQUEST),any(),any(),any(),any());
        for (int i=0;i<96;i++) db.update("""
                INSERT INTO orders(order_no,purchase_no,user_id,order_type,snapshot,amount_fen,credits,status,expire_at,next_check_at)
                VALUES (?,?,?,'NORMAL','{}',100,20,'CLOSING',UTC_TIMESTAMP(3)-INTERVAL 5 MINUTE,UTC_TIMESTAMP(3)-INTERVAL 1 MINUTE)
                """,id(newId()),id(newId()),owner);
        var worker=CompletableFuture.runAsync(expiry::scan);
        try {
            assertTrue(held.await(5,TimeUnit.SECONDS));
            expiry.scan();
            String claimed="SELECT COUNT(*) FROM orders WHERE user_id=? AND check_count=1";
            assertEquals(32,db.queryForObject(claimed,Integer.class,owner));
            release.countDown();
            worker.get(5,TimeUnit.SECONDS);
            assertEquals(64,db.queryForObject(claimed,Integer.class,owner));
        } finally {
            release.countDown();
            worker.join();
            db.update("DELETE FROM orders WHERE user_id=?",owner);
        }
    }

    @Test
    void grantRecoveryRequiresDefinitiveAbsenceAndKeepsOriginalEvent() {
        var e = createOrder(false);
        tx.executeWithoutResult(s -> orders.confirm(new Confirmed(e.orderNo(),"12","MOCK-12",100),"trace"));
        var event=java.util.UUID.randomUUID().toString();
        db.update("""
                INSERT INTO outbox_event(event_id,topic,biz_id,payload,state,attempts)
                VALUES (?,?,?,JSON_OBJECT('eventId',?,'bizId',?,'schemaVersion',1,'traceId','trace',
                    'payload',JSON_OBJECT('orderNo',?,'userId',?,'credits',20)),'FAILED',10)
                """,event,PAID,e.orderNo(),event,e.orderNo(),e.orderNo(),create.userId());
        var builder = RestClient.builder();
        var server = MockRestServiceServer.bindTo(builder).build();
        String url="http://creation/internal/grants/"+e.orderNo();
        server.expect(requestTo(url)).andRespond(withServerError());
        for(int i=0;i<5;i++) server.expect(requestTo(url)).andRespond(withNoContent());
        var recovery=new GrantRecovery(db,tx,builder.build(),messages,orders,"http://creation");
        String query="SELECT CONCAT(state,attempts) FROM outbox_event WHERE event_id=?";
        due(e);
        recovery.scan();
        assertEquals("FAILED10",db.queryForObject(query,String.class,event));
        for(int i=0;i<3;i++) {
            due(e);
            recovery.scan();
            assertEquals("PENDING"+(10+i),db.queryForObject(query,String.class,event));
            if (i==0) {
                due(e);
                recovery.scan();
                assertEquals(1,db.queryForObject("SELECT check_count FROM orders WHERE order_no=?",Integer.class,id(e.orderNo())));
            }
            db.update("UPDATE outbox_event SET state='FAILED',attempts=attempts+1 WHERE event_id=?",event);
        }
        due(e);
        recovery.scan();
        recovery.scan();
        assertEquals("FAILED13",db.queryForObject(query,String.class,event));
        assertEquals(1,exceptions(e,"GRANT_UNRESOLVED"));
        server.verify();
    }

    @Test
    void existingLedgerCompletesOrderWithoutReissuingGrant() {
        var e = createOrder(false);
        tx.executeWithoutResult(s -> orders.confirm(new Confirmed(e.orderNo(),"12","MOCK-12",100),"trace"));
        due(e);
        var builder = RestClient.builder();
        var server = MockRestServiceServer.bindTo(builder).build();
        server.expect(method(GET)).andRespond(withSuccess("""
                {"orderNo":"%s","userId":"%s","ledgerId":"25","credits":20}
                """.formatted(e.orderNo(),create.userId()),APPLICATION_JSON));
        var recovery=new GrantRecovery(db,tx,builder.build(),messages,orders,"http://creation");
        recovery.scan();
        recovery.scan();
        assertEquals("GRANTED",db.queryForObject("SELECT fulfillment_status FROM orders WHERE order_no=?",
                String.class,id(e.orderNo())));
        verify(events).append(eq(PAID),eq(e.orderNo()),any(),any(),isNull());
        server.verify();
    }

    @Test
    void closingOrderRetryOnlyLooksUpExistingPayment() {
        var e = createOrder(true);
        expiry.scan();
        var builder = RestClient.builder();
        var server = MockRestServiceServer.bindTo(builder).build();
        server.expect(method(GET)).andRespond(withSuccess("""
                    {"orderNo":"%s","paymentNo":"75","status":"PAID"}
                    """.formatted(e.orderNo()),APPLICATION_JSON));
        var controller = new OrderController(db,builder.build(),"http://pay");
        assertEquals(new Payment(e.orderNo(),"75","PAID"),controller.submit(id(create.userId()),e.orderNo(),null));
        server.verify();
        assertEquals("CLOSING",state(e));
    }

    @Test
    void staleDeadlineAndOutboxFailureCannotChangeOrder() {
        var e = createOrder(true);
        tx.executeWithoutResult(s -> expiry.expire(new Expire(e.orderNo(),e.expireAt().minusSeconds(1)),"trace"));
        assertEquals("PENDING_PAYMENT",state(e));
        doThrow(new IllegalStateException("injected")).when(events)
                .append(eq(CLOSE_REQUEST),any(),any(),any(),any());
        assertThrows(IllegalStateException.class,expiry::scan);
        assertEquals("PENDING_PAYMENT",state(e));
    }

    @Test
    void reviewRerunningMigrationKeepsMismatchedGrantOnManualHold() throws Exception {
        var order = createOrder(false);
        tx.executeWithoutResult(s -> orders.confirm(new Confirmed(order.orderNo(), "12", "MOCK-12", 100), "trace"));
        due(order);
        var builder = RestClient.builder();
        var server = MockRestServiceServer.bindTo(builder).build();
        server.expect(method(GET)).andRespond(withSuccess("""
                {"orderNo":"%s","userId":"%s","ledgerId":"25","credits":21}
                """.formatted(order.orderNo(), create.userId()), APPLICATION_JSON));
        new GrantRecovery(db, tx, builder.build(), messages, orders, "http://creation").scan();
        server.verify();
        assertEquals(1, exceptions(order, "GRANT_MISMATCH"));
        String stopped = "SELECT next_check_at IS NULL FROM orders WHERE order_no=?";
        assertTrue(db.queryForObject(stopped, Boolean.class, id(order.orderNo())));

        var migration = new org.springframework.core.io.FileSystemResource("../../sql/ai/08-order-recovery.sql");
        new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(migration).execute(source);
        assertTrue(db.queryForObject(stopped, Boolean.class, id(order.orderNo())),
                "Restart must not schedule automatic recovery after a grant mismatch");
    }
}
