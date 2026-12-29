package com.lingcanvas.ai.order;

import com.fasterxml.jackson.databind.JsonNode;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.server.ResponseStatusException;

import static com.lingcanvas.ai.trade.Trade.*;
import static org.springframework.http.HttpStatus.*;

@RestController
class OrderController {
    private record Payable(PaymentRequest request, boolean paid, boolean expired) {}
    private final JdbcTemplate db;
    private final RestClient pay;
    private final MeterRegistry meters;

    OrderController(JdbcTemplate db, RestClient client, @Value("${AI_PAY_URL:http://127.0.0.1:16103}") String url) {
        this(db, client, url, null);
    }

    @Autowired
    OrderController(JdbcTemplate db, RestClient client, @Value("${AI_PAY_URL:http://127.0.0.1:16103}") String url,
                    ObjectProvider<MeterRegistry> meters) {
        this.db = db;
        this.pay = client.mutate().baseUrl(url).build();
        this.meters = meters == null ? null : meters.getIfAvailable();
    }

    @GetMapping("/internal/orders/purchase/{no}")
    ResponseEntity<OrderView> byPurchase(@PathVariable("no") long purchase, @RequestHeader(USER) long user) {
        return db.query("""
                SELECT order_no,status,fulfillment_status,expire_at,amount_fen,credits,reservation_id
                  FROM orders WHERE purchase_no=? AND user_id=?
                """, (r, i) -> {
                    var expiry = r.getObject(4, LocalDateTime.class);
                    return new OrderView(r.getString(1),r.getString(2),r.getString(3),
                            expiry==null ? null : expiry.toInstant(ZoneOffset.UTC),r.getLong(5),r.getLong(6),r.getString(7));
                },
                purchase, user).stream().findFirst().map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.noContent().build());
    }

    record PurchaseNumbers(List<JsonNode> purchaseNos) {}

    @PostMapping("/internal/orders/by-purchases")
    Map<String, OrderSummary> byPurchases(@RequestHeader(USER) long user, @RequestBody PurchaseNumbers input) {
        var numbers = input.purchaseNos();
        if (user <= 0 || numbers == null || numbers.isEmpty() || numbers.size() > 50
                || numbers.stream().anyMatch(number -> Objects.isNull(number) || !number.isTextual())) {
            throw new IllegalArgumentException("Invalid purchase numbers");
        }
        var ids = numbers.stream().map(number -> id(number.textValue())).distinct().toList();
        Map<String, OrderSummary> items = new HashMap<>();
        new NamedParameterJdbcTemplate(db).query("""
                SELECT purchase_no,order_no,status,fulfillment_status,expire_at
                  FROM orders WHERE user_id=:user AND purchase_no IN (:ids)
                """, Map.of("user", user, "ids", ids), row -> {
            var expiry = row.getObject("expire_at", LocalDateTime.class);
            items.put(row.getString("purchase_no"), new OrderSummary(row.getString("order_no"),
                    row.getString("status"), row.getString("fulfillment_status"),
                    expiry == null ? null : expiry.toInstant(ZoneOffset.UTC)));
        });
        return items;
    }

    @PostMapping("/internal/orders/batch-lookup")
    Map<String, OrderView> batchLookup(@RequestBody PurchaseNumbers input) {
        var sample = meters == null ? null : Timer.start(meters);
        String outcome = "error";
        try {
            var numbers = input.purchaseNos();
            if (numbers == null || numbers.isEmpty() || numbers.size() > 64
                    || numbers.stream().anyMatch(number -> Objects.isNull(number) || !number.isTextual())) {
                throw new IllegalArgumentException("Invalid purchase numbers");
            }
            var ids = numbers.stream().map(number -> id(number.textValue())).distinct().toList();
            Map<String, OrderView> items = new HashMap<>(ids.size() * 2);
            new NamedParameterJdbcTemplate(db).query("""
                    SELECT purchase_no,order_no,status,fulfillment_status,expire_at,amount_fen,credits,reservation_id
                      FROM orders WHERE purchase_no IN (:ids)
                    """, Map.of("ids", ids), row -> {
                var expiry = row.getObject("expire_at", LocalDateTime.class);
                items.put(row.getString("purchase_no"), new OrderView(
                        row.getString("order_no"), row.getString("status"), row.getString("fulfillment_status"),
                        expiry == null ? null : expiry.toInstant(ZoneOffset.UTC),
                        row.getLong("amount_fen"), row.getLong("credits"), row.getString("reservation_id")));
            });
            outcome = "ok";
            return items;
        } finally {
            if (sample != null) sample.stop(meters.timer("ai.order.stage", "stage", "batch_lookup", "outcome", outcome));
        }
    }

    @PostMapping("/internal/orders/batch-lookup-v2")
    List<BatchOrderItem> batchLookupV2(@RequestBody PurchaseNumbers input) {
        var sample = meters == null ? null : Timer.start(meters);
        String outcome = "error";
        try {
            var numbers = input == null ? null : input.purchaseNos();
            if (numbers == null || numbers.isEmpty() || numbers.size() > 64
                    || numbers.stream().anyMatch(number -> Objects.isNull(number) || !number.isTextual())) {
                throw new IllegalArgumentException("Invalid purchase numbers");
            }
            var ids = numbers.stream().map(number -> id(number.textValue())).distinct().toList();
            Map<Long, BatchOrderItem> found = new HashMap<>(ids.size() * 2);
            new NamedParameterJdbcTemplate(db).query("""
                    SELECT purchase_no,user_id,order_no,status,fulfillment_status,expire_at,amount_fen,credits,reservation_id
                      FROM orders WHERE purchase_no IN (:ids)
                    """, Map.of("ids", ids), row -> {
                var expiry = row.getObject("expire_at", LocalDateTime.class);
                long purchaseNo = row.getLong("purchase_no");
                found.put(purchaseNo, new BatchOrderItem(
                        Long.toString(purchaseNo),
                        row.getString("user_id"),
                        BatchOrderItem.FOUND,
                        new OrderView(
                                row.getString("order_no"), row.getString("status"), row.getString("fulfillment_status"),
                                expiry == null ? null : expiry.toInstant(ZoneOffset.UTC),
                                row.getLong("amount_fen"), row.getLong("credits"), row.getString("reservation_id"))));
            });
            var items = new ArrayList<BatchOrderItem>(ids.size());
            for (long purchaseNo : ids) {
                var item = found.get(purchaseNo);
                items.add(item != null ? item
                        : new BatchOrderItem(Long.toString(purchaseNo), null, BatchOrderItem.NOT_FOUND, null));
            }
            outcome = "ok";
            return items;
        } finally {
            if (sample != null) sample.stop(meters.timer("ai.order.stage", "stage", "batch_lookup_v2", "outcome", outcome));
        }
    }

    @GetMapping("/api/payments/channels")
    PaymentChannels channels() {
        return pay.get().uri("/internal/payments/channels").retrieve().body(PaymentChannels.class);
    }

    @PostMapping("/api/orders/{orderNo}/payments/sync")
    Payment syncPayment(@RequestHeader(USER) long user, @PathVariable("orderNo") String no) {
        Integer owned = db.queryForObject("SELECT COUNT(*) FROM orders WHERE order_no=? AND user_id=?",
                Integer.class, id(no), user);
        if (owned == null || owned != 1) throw new ResponseStatusException(NOT_FOUND, "ORDER_NOT_FOUND");
        return pay.post().uri("/internal/payments/{no}/sync", no).retrieve().body(Payment.class);
    }

    Payment submit(long user, String no, String body) {
        return submit(user, no, null, body);
    }

    @PostMapping("/api/orders/{orderNo}/payments")
    Payment submit(@RequestHeader(USER) long user, @PathVariable("orderNo") String no,
                   @RequestParam(value = "channel", required = false) String channel,
                   @RequestBody(required = false) String body) {
        var sample = meters == null ? null : Timer.start(meters);
        String outcome = "error";
        try {
            if (body != null && !body.isBlank() && !"{}".equals(body.trim())) {
                throw new ResponseStatusException(BAD_REQUEST, "PAYMENT_BODY_NOT_ALLOWED");
            }
            String chosenChannel = channel == null || channel.isBlank() ? null : channel.trim().toUpperCase();
            if (chosenChannel != null && !"MOCK".equals(chosenChannel) && !"ALIPAY_SANDBOX".equals(chosenChannel)) {
                throw new ResponseStatusException(BAD_REQUEST, "UNSUPPORTED_PAYMENT_CHANNEL");
            }
            Payable target = db.query("""
                    SELECT amount_fen,expire_at,status,expire_at>UTC_TIMESTAMP(3) FROM orders
                    WHERE order_no=? AND user_id=?
                    """, (r, i) -> {
                String state = r.getString(3);
                if (!"PAID".equals(state) && !"PENDING_PAYMENT".equals(state) && !"CLOSING".equals(state)) {
                    throw new ResponseStatusException(CONFLICT, "ORDER_NOT_PAYABLE");
                }
                var request = new PaymentRequest(no, r.getLong(1),
                        r.getObject(2, LocalDateTime.class).toInstant(ZoneOffset.UTC), chosenChannel);
                return new Payable(request, "PAID".equals(state), "CLOSING".equals(state) || !r.getBoolean(4));
            }, id(no), user).stream().findFirst().orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "ORDER_NOT_FOUND"));
            // Payment may have committed before expiry while its confirmation is still in transit.
            Payment payment = (target.paid() || target.expired())
                    ? existingPayment(no, target.paid())
                    : pay.post().uri("/internal/payments").body(target.request()).retrieve().body(Payment.class);
            outcome = "ok";
            return payment;
        } finally {
            if (sample != null) sample.stop(meters.timer("ai.order.stage", "stage", "payment_submit", "outcome", outcome));
        }
    }

    Payment existingPayment(String no, boolean alreadyPaid) {
        Payment result;
        try {
            result = pay.get().uri("/internal/payments/{no}", no).retrieve().body(Payment.class);
        } catch (HttpClientErrorException.NotFound missing) {
            // A missing route or an inconsistent paid order must not look like a declined payment.
            JsonNode error = missing.getResponseBodyAs(JsonNode.class);
            if (!alreadyPaid && error != null && "PAYMENT_NOT_FOUND".equals(error.path("code").asText())) {
                throw new ResponseStatusException(CONFLICT, "ORDER_NOT_PAYABLE");
            }
            throw missing;
        }
        if (result == null || !no.equals(result.orderNo()) || result.status() == null
                || (alreadyPaid && !"PAID".equals(result.status()))) {
            throw new ResponseStatusException(SERVICE_UNAVAILABLE, "STATUS_UNAVAILABLE");
        }
        return switch (result.status()) {
            case "PAID", "PAYING", "UNKNOWN", "CLOSING" -> result;
            case "INIT", "CLOSED" -> throw new ResponseStatusException(CONFLICT, "ORDER_NOT_PAYABLE");
            default -> throw new ResponseStatusException(SERVICE_UNAVAILABLE, "STATUS_UNAVAILABLE");
        };
    }
}
