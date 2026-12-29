package com.lingcanvas.ai.campaign;

import com.lingcanvas.ai.trade.ReconciliationReservations;
import com.lingcanvas.ai.trade.Trade;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Read-only internal endpoints exposing reservation, stock flow, and stock audit facts for reconciliation. */
@RestController
@RequestMapping("/internal/reconciliation")
class CampaignReconciliationController {
    record StockAuditSummary(String campaignId, int total, int available, int reserved, int sold,
                             boolean conserved, String fault) {}

    private final JdbcTemplate db;
    private final CampaignDbBudget budget;
    private final CampaignStockAudit stockAudit;
    private final int maxHolds;

    CampaignReconciliationController(JdbcTemplate db, CampaignDbBudget budget, CampaignStockAudit stockAudit,
                                     @Value("${AI_CAMPAIGN_MAX_HOLDS:10000}") int maxHolds) {
        this.db = db;
        this.budget = budget;
        this.stockAudit = stockAudit;
        this.maxHolds = maxHolds;
    }

    @PostMapping("/reservations")
    List<ReconciliationReservations.Fact> reservations(@RequestBody ReconciliationReservations.Lookup input) {
        return budget.call(CampaignDbBudget.Work.DETAIL, () -> ReconciliationReservations.lookup(db, input));
    }

    @GetMapping("/campaigns/{campaignId}/audit")
    StockAuditSummary audit(@PathVariable("campaignId") String campaignId) {
        long cid = Trade.id(campaignId);
        try {
            var snap = stockAudit.read(cid, maxHolds);
            int total = snap.offer().total();
            boolean conserved = snap.available() + snap.reserved() + snap.sold() == total;
            return new StockAuditSummary(campaignId, total, snap.available(), snap.reserved(), snap.sold(), conserved, null);
        } catch (CampaignStockAudit.Fault fault) {
            return new StockAuditSummary(campaignId, 0, 0, 0, 0, false, fault.getMessage());
        }
    }
}
