package com.lingcanvas.ai.campaign;

import com.lingcanvas.ai.outbox.LocalEvents;
import java.time.LocalDateTime;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import com.lingcanvas.ai.trade.Trade.Snapshot;

import static com.lingcanvas.ai.trade.Trade.id;
import static com.lingcanvas.ai.trade.Trade.newId;
import static org.springframework.http.HttpStatus.*;

@Component
class CampaignReservations {
    private final JdbcTemplate db;
    CampaignReservations(JdbcTemplate db) { this.db=db; }

    private record Activity(long version,long price,int available) {}

    private Activity activity(long campaign,long packageId,boolean lock) {
        String sql="""
                SELECT package_version,price_fen,available FROM campaign WHERE campaign_id=? AND package_id=?
                """;
        return db.query(sql+(lock ? " FOR UPDATE" : ""),
                        (row,i)->new Activity(row.getLong(1),row.getLong(2),row.getInt(3)),campaign,packageId)
                .stream().findFirst().orElseThrow(()->new ResponseStatusException(NOT_FOUND,"CAMPAIGN_UNAVAILABLE"));
    }

    Snapshot quote(long campaign, Snapshot product) {
        var activity=activity(campaign,id(product.packageId()),false);
        if (activity.version()!=product.packageVersion()) throw new ResponseStatusException(CONFLICT,"PRICE_CHANGED");
        return new Snapshot(product.packageId(),product.packageVersion(),activity.price(),product.credits(),Long.toString(campaign));
    }

    LocalDateTime acceptedAt(Snapshot snapshot) {
        return db.query("""
                SELECT UTC_TIMESTAMP(3) FROM campaign WHERE campaign_id=? AND package_id=? AND package_version=?
                   AND price_fen=? AND status='ACTIVE' AND start_at<=UTC_TIMESTAMP(3) AND end_at>UTC_TIMESTAMP(3)
                """,(r,i) -> r.getObject(1,LocalDateTime.class),id(snapshot.campaignId()),id(snapshot.packageId()),
                snapshot.packageVersion(),snapshot.amountFen()).stream().findFirst()
                .orElseThrow(() -> new ResponseStatusException(CONFLICT,"CAMPAIGN_NOT_OPEN"));
    }

    LocalDateTime reserve(Snapshot snapshot, long user, String purchase, String reservation) {
        long campaign=id(snapshot.campaignId()), packageId=id(snapshot.packageId()), number=id(reservation);
        claimQuota(campaign,user,number);
        var activity=activity(campaign,packageId,true);
        if (activity.version()!=snapshot.packageVersion() || activity.price()!=snapshot.amountFen()) {
            throw new ResponseStatusException(CONFLICT,"PRICE_CHANGED");
        }
        int changed=db.update("""
                UPDATE campaign SET available=available-1 WHERE campaign_id=? AND package_id=? AND package_version=?
                   AND status='ACTIVE' AND start_at<=UTC_TIMESTAMP(3) AND end_at>UTC_TIMESTAMP(3) AND available>0
                """,campaign,packageId,snapshot.packageVersion());
        if (changed!=1) {
            boolean open=Boolean.TRUE.equals(db.queryForObject("""
                    SELECT status='ACTIVE' AND start_at<=UTC_TIMESTAMP(3) AND end_at>UTC_TIMESTAMP(3)
                      FROM campaign WHERE campaign_id=?
                    """,Boolean.class,campaign));
            throw new ResponseStatusException(CONFLICT,open && activity.available()==0 ? "CAMPAIGN_SOLD_OUT" : "CAMPAIGN_NOT_OPEN");
        }
        var createBy=db.queryForObject("SELECT UTC_TIMESTAMP(3)+INTERVAL 2 MINUTE",LocalDateTime.class);
        recordReservation(campaign,number,id(purchase),user,createBy);
        return createBy;
    }

    static final class Refused extends ResponseStatusException {
        Refused(String reason) { super(CONFLICT,reason); }
    }

    void confirm(Snapshot snapshot,long user,long purchase,long reservation,LocalDateTime acceptedAt,
                 LocalDateTime confirmBy,LocalDateTime createBy) {
        long campaign=id(snapshot.campaignId()), packageId=id(snapshot.packageId());
        record Product(String status,long version,long credits) {}
        var packageStatus=db.query("""
                SELECT status,version,credits FROM credit_package WHERE package_id=? FOR SHARE
                """,(r,i) -> new Product(r.getString(1),r.getLong(2),r.getLong(3)),packageId);
        if (packageStatus.isEmpty() || !"ACTIVE".equals(packageStatus.get(0).status())) {
            throw new Refused("PACKAGE_UNAVAILABLE");
        }
        var product=packageStatus.get(0);
        if (product.version()!=snapshot.packageVersion() || product.credits()!=snapshot.credits()) throw new Refused("PRICE_CHANGED");
        claimQuota(campaign,user,reservation);
        int changed=db.update("""
                UPDATE campaign SET available=available-1
                 WHERE campaign_id=? AND package_id=? AND package_version=? AND price_fen=?
                   AND status='ACTIVE' AND start_at<=? AND end_at>? AND UTC_TIMESTAMP(3)<? AND available>0
                """,campaign,packageId,snapshot.packageVersion(),snapshot.amountFen(),acceptedAt,acceptedAt,confirmBy);
        // The UPDATE may have waited on the stock lock. Re-read the clock while holding it.
        if (Boolean.TRUE.equals(db.queryForObject("SELECT UTC_TIMESTAMP(3)>=?",Boolean.class,confirmBy))) {
            throw new Refused("QUEUE_EXPIRED");
        }
        if (changed!=1) throw stockRefusal(snapshot,acceptedAt);
        recordReservation(campaign,reservation,purchase,user,createBy);
    }

    private Refused stockRefusal(Snapshot snapshot,LocalDateTime acceptedAt) {
        var rows=db.query("""
                SELECT CASE
                    WHEN package_id<>? OR package_version<>? OR price_fen<>? THEN 'PRICE_CHANGED'
                    WHEN status<>'ACTIVE' OR start_at>? OR end_at<=? THEN 'CAMPAIGN_NOT_OPEN'
                    WHEN available=0 THEN 'CAMPAIGN_SOLD_OUT'
                    ELSE NULL END
                  FROM campaign WHERE campaign_id=? FOR UPDATE
                """,(r,i) -> r.getString(1),id(snapshot.packageId()),snapshot.packageVersion(),snapshot.amountFen(),
                acceptedAt,acceptedAt,id(snapshot.campaignId()));
        if (rows.isEmpty()) return new Refused("CAMPAIGN_UNAVAILABLE");
        if (rows.get(0)==null) throw new IllegalStateException("Unexplained Campaign stock update failure");
        return new Refused(rows.get(0));
    }

    private void claimQuota(long campaign,long user,long number) {
        db.update("""
                INSERT INTO campaign_user_quota(campaign_id,user_id,reservation_id,status)
                VALUES (?,?,?,'RESERVED') ON DUPLICATE KEY UPDATE version=version
                """,campaign,user,number);
        record Quota(long reservation, String status) {}
        var quota=db.queryForObject("""
                SELECT reservation_id,status FROM campaign_user_quota WHERE campaign_id=? AND user_id=? FOR UPDATE
                """,(row,i)->new Quota(row.getLong(1),row.getString(2)),campaign,user);
        if (quota.reservation()!=number) {
            if (!"RELEASED".equals(quota.status())) {
                throw new Refused("SOLD".equals(quota.status()) ? "ALREADY_PURCHASED" : "ALREADY_RESERVED");
            }
            requireOne(db.update("""
                    UPDATE campaign_user_quota SET reservation_id=?,status='RESERVED',version=version+1
                     WHERE campaign_id=? AND user_id=? AND reservation_id=? AND status='RELEASED'
                    """,number,campaign,user,quota.reservation()));
        }
    }

    private void recordReservation(long campaign,long number,long purchase,long user,LocalDateTime createBy) {
        db.update("""
                INSERT INTO campaign_reservation(reservation_id,purchase_no,campaign_id,user_id,status,create_by,next_check_at)
                VALUES (?,?,?,?,'RESERVED',?,LEAST(?,UTC_TIMESTAMP(3)+INTERVAL 3 SECOND))
                """,number,purchase,campaign,user,createBy,createBy);
        recordStock(campaign,number,"RESERVE",-1);
    }

    void recordReservationsBatch(long campaign, java.util.List<BatchReservation> items) {
        if (items.isEmpty()) return;
        var resRows = new java.util.ArrayList<Object[]>(items.size());
        var flowRows = new java.util.ArrayList<Object[]>(items.size());
        for (var item : items) {
            resRows.add(new Object[]{item.reservation(), item.purchase(), campaign, item.user(), item.createBy(), item.createBy()});
            flowRows.add(new Object[]{id(newId()), campaign, item.reservation(), "RESERVE", -1});
        }
        int[] resCounts = db.batchUpdate("""
                INSERT INTO campaign_reservation(reservation_id,purchase_no,campaign_id,user_id,status,create_by,next_check_at)
                VALUES (?,?,?,?,'RESERVED',?,LEAST(?,UTC_TIMESTAMP(3)+INTERVAL 3 SECOND))
                """, resRows);
        LocalEvents.verifyExactOnes("campaign_reservation.insertBatch", resCounts, items.size());
        int[] flowCounts = db.batchUpdate("""
                INSERT INTO campaign_stock_flow(flow_id,campaign_id,reservation_id,operation,delta) VALUES (?,?,?,?,?)
                """, flowRows);
        LocalEvents.verifyExactOnes("campaign_stock_flow.insertBatch", flowCounts, items.size());
    }

    record BatchReservation(long reservation, long purchase, long user, LocalDateTime createBy) {}

    void recordStock(long campaign,long number,String operation,int delta) {
        requireOne(db.update("""
                INSERT INTO campaign_stock_flow(flow_id,campaign_id,reservation_id,operation,delta) VALUES (?,?,?,?,?)
                """,id(newId()),campaign,number,operation,delta));
    }

    static void requireOne(int changed) {
        if (changed!=1) throw new IllegalStateException("Inconsistent campaign reservation");
    }
}
