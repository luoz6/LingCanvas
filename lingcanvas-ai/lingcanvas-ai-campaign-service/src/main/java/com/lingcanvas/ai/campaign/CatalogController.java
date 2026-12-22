package com.lingcanvas.ai.campaign;

import com.fasterxml.jackson.core.type.TypeReference;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Expiry;
import com.lingcanvas.ai.catalog.CatalogCache;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.http.ResponseEntity;
import org.springframework.web.server.ResponseStatusException;

import static com.lingcanvas.ai.trade.Trade.id;
import static org.springframework.http.HttpStatus.BAD_REQUEST;
import static org.springframework.http.HttpStatus.TOO_MANY_REQUESTS;

@RestController
class CatalogController {
    private final JdbcTemplate db;

    private final CatalogCache cache;
    private final MeterRegistry meters;
    private final CampaignDbBudget budget;
    private final CampaignRuntime runtime;
    private final CampaignQueueRedis redis;
    private final Duration firstPageTtl;
    private final Semaphore campaignReads;
    private final Cache<Boolean, CampaignPage> firstPage = Caffeine.newBuilder().maximumSize(1)
            .expireAfter(new Expiry<Boolean, CampaignPage>() {
                @Override public long expireAfterCreate(Boolean key, CampaignPage page, long now) {
                    return Math.max(0, page.expiresAtNanos() - now);
                }
                @Override public long expireAfterUpdate(Boolean key, CampaignPage page, long now, long remaining) {
                    return expireAfterCreate(key, page, now);
                }
                @Override public long expireAfterRead(Boolean key, CampaignPage page, long now, long remaining) {
                    return remaining;
                }
            }).build();

    CatalogController(JdbcTemplate db, CatalogCache cache, MeterRegistry meters, CampaignDbBudget budget,
                      CampaignRuntime runtime,CampaignQueueRedis redis,
                      @Value("${AI_CAMPAIGN_LIST_CACHE_MS:500}") long firstPageCacheMs,
                      @Value("${AI_CAMPAIGN_LIST_READS:1}") int campaignReads) {
        if (firstPageCacheMs < 0 || campaignReads < 1) {
            throw new IllegalArgumentException("Invalid campaign list cache or query budget");
        }
        this.db = db;
        this.cache = cache;
        this.meters = meters;
        this.budget = budget;
        this.runtime=runtime;
        this.redis=redis;
        this.firstPageTtl = Duration.ofMillis(firstPageCacheMs);
        this.campaignReads = new Semaphore(campaignReads);
    }

    record Application(String appId, String title, String description, String cover, List<String> modelIds) {}
    record CreditPackage(String packageId, long version, long priceFen, long credits) {}
    record Campaign(String campaignId,String packageId,long packageVersion,long priceFen,long credits,
                    Instant startAt,Instant endAt,int available,boolean admissionAvailable) {}
    private record CampaignPage(ResponseEntity<List<Campaign>> response, long expiresAtNanos) {}

    @GetMapping("/api/applications")
    List<Application> applications() {
        return cache.list(CatalogCache.Kind.APPLICATIONS, new TypeReference<>() {},
                () -> budget.call(CampaignDbBudget.Work.CATALOG,this::readApplications));
    }

    private List<Application> readApplications() {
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
        return cache.list(CatalogCache.Kind.PACKAGES, new TypeReference<>() {},
                () -> budget.call(CampaignDbBudget.Work.CATALOG,this::readPackages));
    }

    private List<CreditPackage> readPackages() {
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
        if (limit==100 && afterStartAt==null && !availableOnly && !firstPageTtl.isZero()) {
            return withAdmission(firstPage.get(true, ignored -> loadFirstPage()).response());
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
        return withAdmission(readCampaigns(limit, start, number, availableOnly));
    }

    private CampaignPage loadFirstPage() {
        long started = System.nanoTime();
        var response = readCampaigns(100, null, null, false);
        long checked = System.nanoTime();
        Duration ttl = firstPageTtl.minusNanos(checked - started);
        Instant now = Instant.now();
        for (Campaign row : response.getBody()) {
            Duration remaining = Duration.between(now, row.endAt());
            if (remaining.compareTo(ttl) < 0) ttl = remaining;
        }
        return new CampaignPage(response, checked + (ttl.isNegative() ? 0 : ttl.toNanos()));
    }

    private ResponseEntity<List<Campaign>> readCampaigns(int limit, LocalDateTime start, Long number, boolean availableOnly) {
        if (!campaignReads.tryAcquire()) {
            meters.counter("ai.campaign.catalog.busy").increment();
            throw new ResponseStatusException(TOO_MANY_REQUESTS,"CAMPAIGN_BUSY");
        }
        List<Campaign> rows;
        try {
            rows=budget.call(CampaignDbBudget.Work.CATALOG, () -> meters.timer("ai.campaign.catalog.query").record(() -> db.query("""
                SELECT c.campaign_id,c.package_id,c.package_version,c.price_fen,p.credits,c.start_at,c.end_at,c.available
                  FROM campaign c JOIN credit_package p ON p.package_id=c.package_id AND p.version=c.package_version
                 WHERE c.status='ACTIVE' AND p.status='ACTIVE' AND c.end_at>UTC_TIMESTAMP(3)
                   AND (NOT ? OR c.available>0)
                   AND (? IS NULL OR c.start_at>? OR (c.start_at=? AND c.campaign_id>?))
                 ORDER BY c.start_at,c.campaign_id LIMIT ?
                """,(r,i)->new Campaign(r.getString(1),r.getString(2),r.getLong(3),r.getLong(4),r.getLong(5),
                r.getObject(6,LocalDateTime.class).toInstant(ZoneOffset.UTC),r.getObject(7,LocalDateTime.class).toInstant(ZoneOffset.UTC),r.getInt(8),true),
                availableOnly,number,start,start,number,limit+1)));
        } finally {
            campaignReads.release();
        }
        if (rows.size()<=limit) return ResponseEntity.ok(List.copyOf(rows));
        var last=rows.get(limit-1);
        return ResponseEntity.ok().header("X-Next-Campaign-Start",last.startAt().toString())
                .header("X-Next-Campaign-Id",last.campaignId()).body(List.copyOf(rows.subList(0,limit)));
    }

    private ResponseEntity<List<Campaign>> withAdmission(ResponseEntity<List<Campaign>> page) {
        var rows=page.getBody();
        if (rows.isEmpty()) return page;
        var states=budget.call(CampaignDbBudget.Work.CATALOG,
                () -> runtime.admissionRoutes(rows.stream().map(row -> id(row.campaignId())).toList(),false));
        var routes=states.stream().collect(Collectors.toMap(CampaignRuntime.Route::campaign,Function.identity()));
        var activeRedis=states.stream().filter(route -> route.mode()==CampaignRuntime.Mode.REDIS_MQ
                && route.open() && !route.queueFull()).toList();
        Map<Long,Integer> live;
        try {
            live=activeRedis.isEmpty() ? Map.of() : redis.available(activeRedis);
        } catch (org.springframework.dao.DataAccessException unavailable) {
            meters.counter("ai.campaign.catalog.redis.unavailable").increment();
            live=Map.of();
        }
        var result=new ArrayList<Campaign>(rows.size());
        for (var row : rows) {
            long id=id(row.campaignId());
            var route=routes.get(id);
            boolean open=route!=null && route.open() && !route.queueFull()
                    && (route.mode()==CampaignRuntime.Mode.MYSQL || live.containsKey(id));
            result.add(new Campaign(row.campaignId(),row.packageId(),row.packageVersion(),row.priceFen(),row.credits(),
                    row.startAt(),row.endAt(),live.getOrDefault(id,row.available()),open));
        }
        return ResponseEntity.ok().headers(page.getHeaders()).body(List.copyOf(result));
    }
}
