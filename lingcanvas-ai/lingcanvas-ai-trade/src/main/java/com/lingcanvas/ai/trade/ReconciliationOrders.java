package com.lingcanvas.ai.trade;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;

/** Each service reads its own schema and projects only facts needed for reconciliation. */
public final class ReconciliationOrders {
    public static final int PAGE_SIZE = 100;
    public record Fact(String orderNo,long amountFen,String status,LocalDateTime updatedAt,
                       String userId,Long credits,String fulfillmentStatus,LocalDateTime paidAt) {}
    public record Page(List<Fact> items,boolean hasMore) {}
    public record Lookup(List<String> orderNos) {}

    private final JdbcTemplate db;
    private final boolean order;
    private final String select;

    public ReconciliationOrders(JdbcTemplate db,boolean order) {
        this.db=db;
        this.order=order;
        select=order ? """
                SELECT order_no,amount_fen,status,updated_at,user_id,credits,fulfillment_status,paid_at FROM orders
                """ : """
                SELECT order_no,amount_fen,status,updated_at FROM payment
                """;
    }

    public Page changes(LocalDateTime after,long afterNo,LocalDateTime until) {
        if (after==null || until==null || after.isAfter(until) || afterNo<0) throw new IllegalArgumentException();
        var rows=db.query(select+"""
                 WHERE (updated_at>? OR (updated_at=? AND order_no>?)) AND updated_at<=?
                 ORDER BY updated_at,order_no LIMIT 101
                """,this::fact,after,after,afterNo,until);
        return new Page(List.copyOf(rows.subList(0,Math.min(rows.size(),PAGE_SIZE))),rows.size()>PAGE_SIZE);
    }

    public List<Fact> lookup(Lookup request) {
        if (request==null || request.orderNos()==null || request.orderNos().size()>PAGE_SIZE)
            throw new IllegalArgumentException();
        if (request.orderNos().isEmpty()) return List.of();
        Object[] ids=request.orderNos().stream().map(Trade::id).distinct().toArray();
        return db.query(select+" WHERE order_no IN ("+String.join(",",java.util.Collections.nCopies(ids.length,"?"))+")",
                this::fact,ids);
    }

    private Fact fact(ResultSet row,int number) throws SQLException {
        return new Fact(row.getString(1),row.getLong(2),row.getString(3),row.getObject(4,LocalDateTime.class),
                order ? row.getString(5) : null,order ? row.getLong(6) : null,order ? row.getString(7) : null,
                order ? row.getObject(8,LocalDateTime.class) : null);
    }
}
