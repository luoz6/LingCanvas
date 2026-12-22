package com.lingcanvas.ai.order;

import com.lingcanvas.ai.trade.ReconciliationOrders;
import com.lingcanvas.ai.trade.Trade;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/internal/reconciliation")
class ReconciliationController {
    private final ReconciliationOrders records;
    private final NamedParameterJdbcTemplate db;

    ReconciliationController(JdbcTemplate db) {
        records=new ReconciliationOrders(db,true);
        this.db=new NamedParameterJdbcTemplate(db);
    }

    @GetMapping("/changes")
    ReconciliationOrders.Page changes(@RequestParam("after") @DateTimeFormat(iso=DateTimeFormat.ISO.DATE_TIME) LocalDateTime after,
                                      @RequestParam("afterNo") String afterNo,
                                      @RequestParam("until") @DateTimeFormat(iso=DateTimeFormat.ISO.DATE_TIME) LocalDateTime until) {
        return records.changes(after,Long.parseLong(afterNo),until);
    }

    @PostMapping("/lookup")
    List<ReconciliationOrders.Fact> lookup(@RequestBody ReconciliationOrders.Lookup input) {
        return records.lookup(input);
    }

    record Purchases(List<String> purchaseNos) {}
    record PurchasePresence(boolean hasOrder) {}

    @PostMapping("/purchases")
    PurchasePresence purchases(@RequestBody Purchases input) {
        if (input==null || input.purchaseNos()==null || input.purchaseNos().isEmpty()
                || input.purchaseNos().size()>ReconciliationOrders.PAGE_SIZE) throw new IllegalArgumentException();
        var ids=input.purchaseNos().stream().map(Trade::id).distinct().toList();
        boolean present=Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM orders WHERE purchase_no IN (:purchases))
                """,Map.of("purchases",ids),Boolean.class));
        return new PurchasePresence(present);
    }
}
