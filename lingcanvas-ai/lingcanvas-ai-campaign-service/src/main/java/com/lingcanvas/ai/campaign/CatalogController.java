package com.lingcanvas.ai.campaign;

import java.util.ArrayList;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.http.ResponseEntity;
import org.springframework.web.server.ResponseStatusException;

import static com.lingcanvas.ai.trade.Trade.id;
import static org.springframework.http.HttpStatus.BAD_REQUEST;

@RestController
class CatalogController {
    private final JdbcTemplate db;

    CatalogController(JdbcTemplate db) { this.db = db; }

    record Application(String appId, String title, String description, String cover, List<String> modelIds) {}
    record CreditPackage(String packageId, long version, long priceFen, long credits) {}
    record Campaign(String campaignId,String packageId,long packageVersion,long priceFen,long credits,
                    Instant startAt,Instant endAt,int available) {}

    @GetMapping("/api/applications")
    List<Application> applications() {
        var apps = new LinkedHashMap<String, Application>();
        db.query("""
                SELECT a.app_id,a.title,a.description,a.cover,m.model_id
                FROM ai_application a LEFT JOIN application_model m ON a.app_id=m.app_id
                WHERE a.status='ACTIVE' ORDER BY a.app_id,m.display_order,m.model_id
                """, (RowCallbackHandler) row -> {
            String id = row.getString(1);
            if (!apps.containsKey(id)) {
                apps.put(id, new Application(id, row.getString(2), row.getString(3), row.getString(4), new ArrayList<>()));
            }
            if (row.getString(5) != null) apps.get(id).modelIds().add(row.getString(5));
        });
        return List.copyOf(apps.values());
    }

    @GetMapping("/api/packages")
    List<CreditPackage> packages() {
        return db.query("""
                SELECT package_id,version,price_fen,credits FROM credit_package
                WHERE status='ACTIVE' ORDER BY price_fen,package_id
                """, (r, i) -> new CreditPackage(r.getString(1),r.getLong(2),r.getLong(3),r.getLong(4)));
    }

    @GetMapping("/api/campaigns")
    ResponseEntity<List<Campaign>> campaigns(@RequestParam(name="limit",defaultValue="100") int limit,
            @RequestParam(name="afterStartAt",required=false) String afterStartAt,
            @RequestParam(name="afterCampaignId",required=false) String afterCampaignId,
            @RequestParam(name="availableOnly",defaultValue="false") boolean availableOnly) {
        if (limit<1 || limit>100 || (afterStartAt==null)!=(afterCampaignId==null)) {
            throw new ResponseStatusException(BAD_REQUEST,"INVALID_CAMPAIGN_CURSOR");
        }
        LocalDateTime start=null;
        Long number=null;
        if (afterStartAt!=null) {
            try {
                start=LocalDateTime.ofInstant(Instant.parse(afterStartAt),ZoneOffset.UTC);
                number=id(afterCampaignId);
                if (start.getYear()<1000 || start.getYear()>9999 || start.getNano()%1_000_000!=0) {
                    throw new IllegalArgumentException("Campaign timestamp outside the database format");
                }
            } catch (DateTimeParseException | IllegalArgumentException invalid) {
                throw new ResponseStatusException(BAD_REQUEST,"INVALID_CAMPAIGN_CURSOR");
            }
        }
        var rows=db.query("""
                SELECT c.campaign_id,c.package_id,c.package_version,c.price_fen,p.credits,c.start_at,c.end_at,c.available
                  FROM campaign c JOIN credit_package p ON p.package_id=c.package_id AND p.version=c.package_version
                 WHERE c.status='ACTIVE' AND p.status='ACTIVE' AND c.end_at>UTC_TIMESTAMP(3)
                   AND (NOT ? OR c.available>0)
                   AND (? IS NULL OR c.start_at>? OR (c.start_at=? AND c.campaign_id>?))
                 ORDER BY c.start_at,c.campaign_id LIMIT ?
                """,(r,i)->new Campaign(r.getString(1),r.getString(2),r.getLong(3),r.getLong(4),r.getLong(5),
                r.getObject(6,LocalDateTime.class).toInstant(ZoneOffset.UTC),r.getObject(7,LocalDateTime.class).toInstant(ZoneOffset.UTC),r.getInt(8)),
                availableOnly,number,start,start,number,limit+1);
        if (rows.size()<=limit) return ResponseEntity.ok(rows);
        var last=rows.get(limit-1);
        return ResponseEntity.ok().header("X-Next-Campaign-Start",last.startAt().toString())
                .header("X-Next-Campaign-Id",last.campaignId()).body(List.copyOf(rows.subList(0,limit)));
    }
}
