package com.lingcanvas.ai.trade;

import java.time.LocalDateTime;
import java.util.Collections;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;

/** Read-only projection of campaign_reservation + campaign_stock_flow facts for reconciliation. */
public final class ReconciliationReservations {
    public static final int PAGE_SIZE = 100;

    public record Fact(String reservationId, String campaignId, String purchaseNo, String userId,
                       String status, String orderNo, int reserveFlows, int sellFlows, int releaseFlows,
                       LocalDateTime updatedAt) {}

    public record Lookup(List<String> reservationIds) {}

    private ReconciliationReservations() {}

    public static List<Fact> lookup(JdbcTemplate db, Lookup request) {
        if (request == null || request.reservationIds() == null || request.reservationIds().size() > PAGE_SIZE) {
            throw new IllegalArgumentException();
        }
        if (request.reservationIds().isEmpty()) return List.of();
        Object[] ids = request.reservationIds().stream().map(Trade::id).distinct().toArray();
        String placeholders = String.join(",", Collections.nCopies(ids.length, "?"));
        return db.query("""
                SELECT r.reservation_id, r.campaign_id, r.purchase_no, r.user_id, r.status, r.order_no,
                       COALESCE(SUM(CASE WHEN f.operation='RESERVE' THEN 1 ELSE 0 END), 0),
                       COALESCE(SUM(CASE WHEN f.operation='SELL' THEN 1 ELSE 0 END), 0),
                       COALESCE(SUM(CASE WHEN f.operation='RELEASE' THEN 1 ELSE 0 END), 0),
                       r.updated_at
                  FROM campaign_reservation r
                  LEFT JOIN campaign_stock_flow f ON f.reservation_id = r.reservation_id
                 WHERE r.reservation_id IN (""" + placeholders + """
                )
                 GROUP BY r.reservation_id, r.campaign_id, r.purchase_no, r.user_id, r.status, r.order_no, r.updated_at
                """,
                (rs, i) -> new Fact(
                        rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                        rs.getString(5), rs.getString(6),
                        rs.getInt(7), rs.getInt(8), rs.getInt(9),
                        rs.getObject(10, LocalDateTime.class)),
                ids);
    }
}
