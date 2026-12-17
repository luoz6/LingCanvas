package com.lingcanvas.ai.order;

import com.lingcanvas.ai.trade.ReconciliationOrders;
import java.time.LocalDateTime;
import java.util.List;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/internal/reconciliation")
class ReconciliationController {
    private final ReconciliationOrders records;

    ReconciliationController(JdbcTemplate db) {
        records=new ReconciliationOrders(db,true);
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
}
