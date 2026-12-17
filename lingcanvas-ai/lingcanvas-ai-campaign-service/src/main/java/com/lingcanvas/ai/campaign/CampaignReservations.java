package com.lingcanvas.ai.campaign;

import java.time.LocalDateTime;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import com.lingcanvas.ai.trade.Trade.Snapshot;

import static com.lingcanvas.ai.trade.Trade.id;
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

    LocalDateTime reserve(Snapshot snapshot, long user, String purchase, String reservation) {
        long campaign=id(snapshot.campaignId()), packageId=id(snapshot.packageId()), number=id(reservation);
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
                throw new ResponseStatusException(CONFLICT,"SOLD".equals(quota.status()) ? "ALREADY_PURCHASED" : "ALREADY_RESERVED");
            }
            requireOne(db.update("""
                    UPDATE campaign_user_quota SET reservation_id=?,status='RESERVED',version=version+1
                     WHERE campaign_id=? AND user_id=? AND reservation_id=? AND status='RELEASED'
                    """,number,campaign,user,quota.reservation()));
        }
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
        db.update("""
                INSERT INTO campaign_reservation(reservation_id,purchase_no,campaign_id,user_id,status,create_by,next_check_at)
                VALUES (?,?,?,?,'RESERVED',?,UTC_TIMESTAMP(3)+INTERVAL 15 SECOND)
                """,number,id(purchase),campaign,user,createBy);
        return createBy;
    }

    static void requireOne(int changed) {
        if (changed!=1) throw new IllegalStateException("Inconsistent campaign reservation");
    }
}
