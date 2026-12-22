package com.lingcanvas.ai.campaign;

import com.lingcanvas.ai.outbox.OutboxDeadlines;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import static com.lingcanvas.ai.trade.Trade.CREATE;
import static com.lingcanvas.ai.trade.Trade.CAMPAIGN_CONFIRM;
import static com.lingcanvas.ai.trade.Trade.id;

@Component
class CampaignOutboxDeadlines implements OutboxDeadlines {
    private final NamedParameterJdbcTemplate db;

    CampaignOutboxDeadlines(NamedParameterJdbcTemplate db) {
        this.db = db;
    }

    @Override
    public Map<Key, Resolution> find(List<Key> keys) {
        var cutoffs = new HashMap<Key, Resolution>();
        var ids = new ArrayList<Long>();
        var confirmations = new ArrayList<Long>();
        for (Key key : keys) {
            if (CAMPAIGN_CONFIRM.equals(key.topic())) {
                confirmations.add(id(key.businessId()));
                continue;
            }
            if (!CREATE.equals(key.topic()) && !"ai-order-create-probe".equals(key.topic())) continue;
            ids.add(id(key.businessId()));
            cutoffs.put(key,new Resolution(null,true));
        }
        if (!confirmations.isEmpty()) db.query("""
                SELECT purchase_no,confirm_by FROM campaign_intent WHERE purchase_no IN (:purchases)
                """,Map.of("purchases",confirmations),row -> {
            cutoffs.put(new Key(CAMPAIGN_CONFIRM,row.getString(1)),new Resolution(row.getObject(2,LocalDateTime.class),false));
        });
        if (!ids.isEmpty()) db.query("""
                SELECT p.purchase_no,p.order_type,r.create_by
                  FROM purchase_request p LEFT JOIN campaign_reservation r
                    ON r.purchase_no=p.purchase_no AND r.reservation_id=p.reservation_id
                 WHERE p.purchase_no IN (:purchases)
                """, Map.of("purchases",ids), row -> {
            var deadline = row.getObject(3,LocalDateTime.class);
            var result = new Resolution(deadline,deadline == null && !"NORMAL".equals(row.getString(2)));
            cutoffs.computeIfPresent(new Key(CREATE,row.getString(1)),(key,previous) -> result);
            cutoffs.computeIfPresent(new Key("ai-order-create-probe",row.getString(1)),(key,previous) -> result);
        });
        return cutoffs;
    }
}
