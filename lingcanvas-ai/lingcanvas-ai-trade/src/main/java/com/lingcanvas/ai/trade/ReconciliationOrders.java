package com.lingcanvas.ai.trade;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;

/** Each service reads its own schema and projects only facts needed for reconciliation. */
public final class ReconciliationOrders {
    public static final int PAGE_SIZE = 100;
    private static final ObjectMapper JSON = new ObjectMapper();

    public record LatePaymentEvidence(String paymentNo, String channelTradeNo, long amountFen,
                                      String exceptionStatus, String disposition) {}

    public record Fact(String orderNo, long amountFen, String status, LocalDateTime updatedAt,
                       String userId, Long credits, String fulfillmentStatus, LocalDateTime paidAt,
                       @JsonInclude(JsonInclude.Include.NON_NULL) String paymentNo,
                       @JsonInclude(JsonInclude.Include.NON_NULL) String channel,
                       @JsonInclude(JsonInclude.Include.NON_NULL) String channelTradeNo,
                       @JsonInclude(JsonInclude.Include.NON_NULL) String reservationId,
                       @JsonInclude(JsonInclude.Include.NON_NULL) String purchaseNo,
                       @JsonInclude(JsonInclude.Include.NON_NULL) LatePaymentEvidence latePayment) {
        public Fact(String orderNo, long amountFen, String status, LocalDateTime updatedAt,
                    String userId, Long credits, String fulfillmentStatus, LocalDateTime paidAt) {
            this(orderNo, amountFen, status, updatedAt, userId, credits, fulfillmentStatus, paidAt,
                    null, null, null, null, null, null);
        }

        Fact withLatePayment(LatePaymentEvidence late) {
            return new Fact(orderNo, amountFen, status, updatedAt, userId, credits, fulfillmentStatus, paidAt,
                    paymentNo, channel, channelTradeNo, reservationId, purchaseNo, late);
        }
    }

    public record Page(List<Fact> items, boolean hasMore) {}
    public record Lookup(List<String> orderNos) {}

    private final JdbcTemplate db;
    private final boolean order;
    private final String select;

    public ReconciliationOrders(JdbcTemplate db, boolean order) {
        this.db = db;
        this.order = order;
        select = order ? """
                SELECT order_no,amount_fen,status,updated_at,user_id,credits,fulfillment_status,paid_at,
                       payment_no,channel_trade_no,reservation_id,purchase_no FROM orders
                """ : """
                SELECT order_no,amount_fen,status,updated_at,payment_no,channel,channel_trade_no FROM payment
                """;
    }

    public Page changes(LocalDateTime after, long afterNo, LocalDateTime until) {
        if (after == null || until == null || after.isAfter(until) || afterNo < 0) throw new IllegalArgumentException();
        var rows = db.query(select + """
                 WHERE (updated_at>? OR (updated_at=? AND order_no>?)) AND updated_at<=?
                 ORDER BY updated_at,order_no LIMIT 101
                """, this::fact, after, after, afterNo, until);
        boolean hasMore = rows.size() > PAGE_SIZE;
        var page = rows.subList(0, Math.min(rows.size(), PAGE_SIZE));
        return new Page(enrichLatePayments(page), hasMore);
    }

    public List<Fact> lookup(Lookup request) {
        if (request == null || request.orderNos() == null || request.orderNos().size() > PAGE_SIZE)
            throw new IllegalArgumentException();
        if (request.orderNos().isEmpty()) return List.of();
        Object[] ids = request.orderNos().stream().map(Trade::id).distinct().toArray();
        var rows = db.query(select + " WHERE order_no IN (" + String.join(",", Collections.nCopies(ids.length, "?")) + ")",
                this::fact, ids);
        return enrichLatePayments(rows);
    }

    private List<Fact> enrichLatePayments(List<Fact> rows) {
        if (!order || rows.isEmpty()) return List.copyOf(rows);
        var closedIds = rows.stream()
                .filter(f -> "CLOSED".equals(f.status()))
                .map(f -> Trade.id(f.orderNo()))
                .distinct()
                .toList();
        if (closedIds.isEmpty()) return List.copyOf(rows);
        Map<String, LatePaymentEvidence> byOrder = new HashMap<>(closedIds.size() * 2);
        db.query("""
                SELECT order_no,status,evidence FROM order_exception
                 WHERE reason='PAYMENT_AFTER_CLOSE' AND order_no IN ("""
                + String.join(",", Collections.nCopies(closedIds.size(), "?"))
                + ") ORDER BY exception_id DESC",
                rs -> {
                    String orderNo = rs.getString(1);
                    if (byOrder.containsKey(orderNo)) return;
                    String exceptionStatus = rs.getString(2);
                    String raw = rs.getString(3);
                    byOrder.put(orderNo, parseLateEvidence(raw, exceptionStatus));
                }, closedIds.toArray());
        if (byOrder.isEmpty()) return List.copyOf(rows);
        var enriched = new ArrayList<Fact>(rows.size());
        for (var row : rows) {
            var late = byOrder.get(row.orderNo());
            enriched.add(late == null ? row : row.withLatePayment(late));
        }
        return List.copyOf(enriched);
    }

    private static LatePaymentEvidence parseLateEvidence(String raw, String exceptionStatus) {
        try {
            JsonNode node = raw == null ? null : JSON.readTree(raw);
            String paymentNo = node == null ? null : node.path("paymentNo").textValue();
            String tradeNo = node == null ? null : node.path("channelTradeNo").textValue();
            long amountFen = node == null ? 0L : node.path("amountFen").asLong(0L);
            String disposition = node == null ? null : node.path("disposition").textValue();
            if (disposition == null || disposition.isBlank()) {
                disposition = "PENDING_RECEIPT_VERIFICATION";
            }
            return new LatePaymentEvidence(paymentNo, tradeNo, amountFen, exceptionStatus, disposition);
        } catch (IOException ignored) {
            return new LatePaymentEvidence(null, null, 0L, exceptionStatus, "PENDING_RECEIPT_VERIFICATION");
        }
    }

    private Fact fact(ResultSet row, int number) throws SQLException {
        if (order) {
            return new Fact(
                    row.getString(1), row.getLong(2), row.getString(3), row.getObject(4, LocalDateTime.class),
                    row.getString(5), row.getLong(6), row.getString(7), row.getObject(8, LocalDateTime.class),
                    row.getString(9), null, row.getString(10), row.getString(11), row.getString(12), null);
        }
        return new Fact(
                row.getString(1), row.getLong(2), row.getString(3), row.getObject(4, LocalDateTime.class),
                null, null, null, null,
                row.getString(5), row.getString(6), row.getString(7), null, null, null);
    }
}
