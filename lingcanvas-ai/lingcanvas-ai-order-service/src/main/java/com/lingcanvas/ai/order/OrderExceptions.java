package com.lingcanvas.ai.order;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.lingcanvas.ai.trade.TradeMessages;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;

import static com.lingcanvas.ai.trade.Trade.id;

/** Record evidence in the same transaction as the consumer marker or exhausted check. */
final class OrderExceptions {
    private OrderExceptions() {}

    static void record(JdbcTemplate db, TradeMessages messages, String order, String reason, Object evidence) {
        String json;
        try {
            json = messages.json().writeValueAsString(evidence);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Invalid reconciliation evidence", e);
        }
        db.update("""
                INSERT INTO order_exception(order_no,reason,evidence,fingerprint)
                VALUES (?,?,?,UNHEX(SHA2(?,256)))
                ON DUPLICATE KEY UPDATE exception_id=exception_id
                """,id(order),reason,json,json);
        LoggerFactory.getLogger(OrderExceptions.class).warn("Order {} requires review: {}",order,reason);
    }
}
