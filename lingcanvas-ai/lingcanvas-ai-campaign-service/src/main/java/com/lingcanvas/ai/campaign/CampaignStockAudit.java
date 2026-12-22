package com.lingcanvas.ai.campaign;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import static com.lingcanvas.ai.campaign.CampaignDbBudget.Work.QUEUE;

@Component
class CampaignStockAudit {
    record Hold(long reservation,long purchase,long user,String request,String hash,String state) {}
    record Snapshot(CampaignQueueRedis.Offer offer,int available,int reserved,int sold,boolean ended,
                    Map<Long,Hold> holds) {}
    record Rejected(long reservation,String purchase) {}

    private record Stock(CampaignQueueRedis.Offer offer,int available,boolean ended) {}

    private final JdbcTemplate db;
    private final CampaignDbBudget budget;
    private final TransactionTemplate snapshot;

    CampaignStockAudit(JdbcTemplate db,CampaignDbBudget budget,TransactionTemplate transaction) {
        this.db=db;
        this.budget=budget;
        snapshot=new TransactionTemplate(transaction.getTransactionManager());
        snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        snapshot.setReadOnly(true);
        snapshot.setTimeout(5);
    }

    Snapshot read(long campaign,int maxHolds) {
        return budget.runWithPermit(QUEUE,() -> snapshot.execute(status -> capture(campaign,maxHolds)));
    }

    List<Rejected> rejected(long campaign,long after) {
        return budget.runWithPermit(QUEUE,() -> db.query("""
                SELECT reservation_id,purchase_no FROM campaign_intent
                 WHERE campaign_id=? AND state='REJECTED' AND reservation_id>? ORDER BY reservation_id LIMIT 100
                """,(r,i) -> new Rejected(r.getLong(1),r.getString(2)),campaign,after));
    }

    private Snapshot capture(long campaign,int maxHolds) {
        var stock=db.queryForObject("""
                SELECT c.package_id,c.package_version,c.price_fen,p.credits,c.start_at,c.end_at,c.total,c.available,
                       c.status<>'ACTIVE' OR p.status<>'ACTIVE' OR p.version<>c.package_version OR c.end_at<=UTC_TIMESTAMP(3)
                  FROM campaign c JOIN credit_package p ON p.package_id=c.package_id WHERE c.campaign_id=?
                """,(r,i) -> new Stock(new CampaignQueueRedis.Offer(r.getString(1),r.getLong(2),r.getLong(3),r.getLong(4),
                r.getObject(5,LocalDateTime.class).toInstant(ZoneOffset.UTC),
                r.getObject(6,LocalDateTime.class).toInstant(ZoneOffset.UTC),r.getInt(7)),r.getInt(8),r.getBoolean(9)),campaign);
        checkBusiness(campaign);
        Map<Long,Hold> holds=new LinkedHashMap<>();
        var rows=db.query("""
                SELECT r.reservation_id,r.purchase_no,r.user_id,p.request_id,LOWER(HEX(p.payload_hash)),r.status
                  FROM campaign_reservation r JOIN purchase_request p ON p.purchase_no=r.purchase_no
                 WHERE r.campaign_id=? AND r.status IN ('RESERVED','SOLD') ORDER BY r.reservation_id LIMIT ?
                """,(r,i) -> new Hold(r.getLong(1),r.getLong(2),r.getLong(3),r.getString(4),r.getString(5),
                "RESERVED".equals(r.getString(6)) ? "CONFIRMED" : "SOLD"),campaign,(long) maxHolds+1);
        if (rows.size()>maxHolds) throw fault("CAPACITY");
        if (stock.available()+rows.size()!=stock.offer().total()) throw fault("STOCK_NOT_CONSERVED");
        int sold=0;
        for (var row : rows) {
            holds.put(row.reservation(),row);
            if ("SOLD".equals(row.state())) sold++;
        }
        return new Snapshot(stock.offer(),stock.available(),rows.size()-sold,sold,stock.ended(),holds);
    }

    private void checkBusiness(long campaign) {
        String issue=db.queryForObject("""
                SELECT CASE WHEN EXISTS(
                    SELECT 1 FROM purchase_request p LEFT JOIN campaign_intent i ON i.purchase_no=p.purchase_no
                     WHERE p.queue_campaign_id=CAST(? AS CHAR) AND i.purchase_no IS NULL
                ) OR EXISTS(
                    SELECT 1 FROM campaign_hold_guard g LEFT JOIN campaign_intent i ON i.reservation_id=g.reservation_id
                     WHERE g.campaign_id=? AND g.decision='COMMITTED' AND i.reservation_id IS NULL
                ) THEN 'MISSING_INTENT' WHEN EXISTS(
                    SELECT 1 FROM purchase_request p JOIN campaign_intent i ON i.purchase_no=p.purchase_no
                     WHERE p.queue_campaign_id=CAST(? AS CHAR) AND (i.campaign_id<>? OR NOT(i.reservation_id<=>p.reservation_id))
                ) OR EXISTS(
                    SELECT 1 FROM campaign_hold_guard g JOIN campaign_intent i ON i.reservation_id=g.reservation_id
                     WHERE g.campaign_id=? AND g.decision='COMMITTED' AND (i.campaign_id<>g.campaign_id OR i.epoch<>g.epoch)
                ) THEN 'PURCHASE_MISMATCH' WHEN EXISTS(
                    SELECT 1 FROM campaign_reservation r LEFT JOIN campaign_user_quota q
                        ON q.reservation_id=r.reservation_id AND q.campaign_id=r.campaign_id AND q.user_id=r.user_id
                     WHERE r.campaign_id=? AND r.status IN ('RESERVED','SOLD') AND (q.status IS NULL OR q.status<>r.status)
                ) OR EXISTS(
                    SELECT 1 FROM campaign_user_quota q LEFT JOIN campaign_reservation r ON r.reservation_id=q.reservation_id
                     WHERE q.campaign_id=? AND (r.status IS NULL OR r.status<>q.status OR r.user_id<>q.user_id
                                               OR r.campaign_id<>q.campaign_id)
                ) THEN 'QUOTA_MISMATCH' WHEN EXISTS(
                    SELECT 1 FROM campaign_intent i LEFT JOIN campaign_reservation r ON r.reservation_id=i.reservation_id
                      LEFT JOIN purchase_request p ON p.purchase_no=i.purchase_no
                      LEFT JOIN campaign_hold_guard g ON g.reservation_id=i.reservation_id
                     WHERE i.campaign_id=? AND (p.purchase_no IS NULL OR p.user_id<>i.user_id OR p.admission_mode<>'REDIS_MQ'
                       OR NOT(p.reservation_id<=>i.reservation_id) OR NOT(p.snapshot->>'$.campaignId'<=>CAST(i.campaign_id AS CHAR))
                       OR g.decision IS NULL OR g.decision<>'COMMITTED' OR g.epoch<>i.epoch OR g.campaign_id<>i.campaign_id
                       OR (i.state='CONFIRMED' AND (r.purchase_no IS NULL OR r.purchase_no<>i.purchase_no
                                                   OR r.user_id<>i.user_id OR r.campaign_id<>i.campaign_id))
                       OR (i.state='REJECTED' AND (r.reservation_id IS NOT NULL OR EXISTS(
                            SELECT 1 FROM outbox_event e WHERE e.topic='ai-order-create' AND e.biz_id=CAST(i.purchase_no AS CHAR)))))
                ) OR EXISTS(
                    SELECT 1 FROM campaign_reservation r LEFT JOIN campaign_intent i ON i.reservation_id=r.reservation_id
                     WHERE r.campaign_id=? AND (i.state IS NULL OR i.state<>'CONFIRMED')
                ) THEN 'PURCHASE_MISMATCH' WHEN EXISTS(
                    SELECT 1 FROM campaign_reservation r
                      LEFT JOIN campaign_stock_flow held ON held.reservation_id=r.reservation_id AND held.operation='RESERVE'
                      LEFT JOIN campaign_stock_flow sold ON sold.reservation_id=r.reservation_id AND sold.operation='SELL'
                      LEFT JOIN campaign_stock_flow released ON released.reservation_id=r.reservation_id AND released.operation='RELEASE'
                     WHERE r.campaign_id=? AND (held.campaign_id IS NULL OR held.campaign_id<>r.campaign_id
                       OR NOT(sold.campaign_id<=>IF(r.status='SOLD',r.campaign_id,NULL))
                       OR NOT(released.campaign_id<=>IF(r.status='RELEASED',r.campaign_id,NULL)))
                ) OR EXISTS(
                    SELECT 1 FROM campaign_stock_flow f LEFT JOIN campaign_reservation r ON r.reservation_id=f.reservation_id
                     WHERE f.campaign_id=? AND (r.campaign_id IS NULL OR r.campaign_id<>f.campaign_id)
                ) THEN 'STOCK_FLOW_MISMATCH' END
                """,String.class,campaign,campaign,campaign,campaign,campaign,
                campaign,campaign,campaign,campaign,campaign,campaign);
        if (issue!=null) throw fault(issue);
    }

    static Fault fault(String reason) { return new Fault(reason); }

    static final class Fault extends RuntimeException {
        Fault(String reason) { super(reason); }
    }
}
