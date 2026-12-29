package com.lingcanvas.ai.campaign;

import com.lingcanvas.ai.outbox.LocalEvents;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import java.time.Duration;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import static com.lingcanvas.ai.trade.Trade.*;
import static org.springframework.http.HttpStatus.*;

@RestController
@RequestMapping("/api/purchases")
class PurchaseController {
    private static final Logger LOG = LoggerFactory.getLogger(PurchaseController.class);
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final LocalEvents events;
    private final ObjectMapper json;
    private final CampaignOrders orders;
    private final CampaignReservations reservations;
    private final CampaignAdmission admission;
    private final PurchaseReplay replay;
    private final MeterRegistry meters;
    private final CampaignDbBudget budget;
    private final CampaignRuntime runtime;
    private final CampaignQueue queue;
    private final Cache<PurchaseReplay.Key,Saved> pending=Caffeine.newBuilder().maximumSize(10_000)
            .expireAfterWrite(Duration.ofMillis(300)).build();

    PurchaseController(JdbcTemplate db, TransactionTemplate tx, LocalEvents events, ObjectMapper json,
                       CampaignOrders orders, CampaignReservations reservations, CampaignAdmission admission,
                       PurchaseReplay replay, MeterRegistry meters, CampaignDbBudget budget,
                       CampaignRuntime runtime,CampaignQueue queue) {
        this.db = db;
        this.tx = tx;
        this.events = events;
        this.json = json;
        this.orders = orders;
        this.reservations = reservations;
        this.admission = admission;
        this.replay = replay;
        this.meters = meters;
        this.budget = budget;
        this.runtime = runtime;
        this.queue = queue;
    }

    record Purchase(String orderType, String packageId, String campaignId, Long packageVersion,
                    @JsonInclude(JsonInclude.Include.NON_NULL) Long campaignPriceFen) {
        Purchase(String orderType,String packageId,String campaignId,Long packageVersion) {
            this(orderType,packageId,campaignId,packageVersion,null);
        }
    }
    record Accepted(String requestId, String purchaseNo) {}
    record Status(String requestId, String purchaseNo, String orderNo, String orderStatus,
                  String fulfillmentStatus, Instant expireAt, long amountFen, long credits, String rejectionCode) {}
    private record Saved(String number, long price, long credits, String mode, String state, String reason,long reservation) {}

    private Optional<Saved> find(long user, String key) {
        return db.query("""
                SELECT p.purchase_no,p.snapshot->>'$.amountFen',p.snapshot->>'$.credits',p.admission_mode,i.state,i.reason,i.reservation_id
                  FROM purchase_request p LEFT JOIN campaign_intent i
                    ON i.purchase_no=p.purchase_no AND i.reservation_id=p.reservation_id AND i.user_id=p.user_id
                 WHERE p.user_id=? AND p.request_id=?
                """, (r, i) -> new Saved(r.getString(1),r.getLong(2),r.getLong(3),r.getString(4),r.getString(5),r.getString(6),r.getLong(7)),
                user, key).stream().findFirst();
    }

    @PostMapping
    @ResponseStatus(HttpStatus.ACCEPTED)
    Accepted submit(@RequestHeader(USER) long user, @RequestHeader("Idempotency-Key") String key,
                    @RequestBody Purchase request) {
        if (user <= 0) throw new ResponseStatusException(UNAUTHORIZED,"UNAUTHORIZED");
        if (!key.matches("[a-zA-Z0-9_-][a-zA-Z0-9._-]{0,95}")) {
            throw new ResponseStatusException(BAD_REQUEST, "INVALID_REQUEST_ID");
        }
        if (request.packageVersion() != null && request.packageVersion() <= 0) {
            throw new ResponseStatusException(BAD_REQUEST, "INVALID_PACKAGE_VERSION");
        }
        boolean flash = "SECKILL".equals(request.orderType());
        if ((!flash && !"NORMAL".equals(request.orderType()))
                || flash != (request.campaignId() != null)) {
            throw new ResponseStatusException(BAD_REQUEST,"INVALID_ORDER_TYPE_OR_CAMPAIGN");
        }
        if (flash && request.packageVersion()==null) {
            throw new ResponseStatusException(BAD_REQUEST,"PACKAGE_VERSION_REQUIRED");
        }
        if (flash ? request.campaignPriceFen()==null || request.campaignPriceFen()<=0 : request.campaignPriceFen()!=null) {
            throw new ResponseStatusException(BAD_REQUEST,"INVALID_CAMPAIGN_QUOTE");
        }
        long packageId = id(request.packageId());
        long campaignId = flash ? id(request.campaignId()) : 0;
        byte[] hash = digest(request);
        var identity = new PurchaseReplay.Key(user, key);
        var elapsed = Timer.start(meters);
        String mode = flash ? "MYSQL" : "NORMAL";
        String outcome = "error";
        try {
            var cached = replay.findCached(identity);
            if (cached.isPresent()) {
                Accepted result = accepted(identity,hash,cached.get());
                outcome = "accepted";
                return result;
            }
            var route = flash ? runtime.cachedAdmission(campaignId,budget) : null;
            if (route != null) mode = route.mode().name();
            // For an open REDIS_MQ campaign, reserve.lua checks same-campaign idempotency atomically
            // and T1 UNIQUE(user_id, request_id) catches cross-campaign replays without a cold DB read.
            boolean fastRedisPath = route != null && route.mode() == CampaignRuntime.Mode.REDIS_MQ && route.open();
            if (!fastRedisPath) {
                var prior = replay.find(identity);
                if (prior.isPresent()) {
                    Accepted result = accepted(identity,hash,prior.get());
                    outcome = "accepted";
                    return result;
                }
            }
            Accepted result = accept(identity, request, packageId, route, hash, mode);
            outcome = "accepted";
            return result;
        } catch (ResponseStatusException rejection) {
            if (rejection.getStatusCode().value() == 429) outcome = "busy";
            else if (rejection.getStatusCode().is4xxClientError()) outcome = "rejected";
            throw rejection;
        } finally {
            elapsed.stop(meters.timer("ai.campaign.purchase.submit", "mode", mode, "outcome", outcome));
        }
    }

    private Accepted accept(PurchaseReplay.Key key, Purchase request, long packageId, CampaignRuntime.Route route,
                            byte[] hash, String mode) {
        CampaignQueueRedis.Hold hold = null;
        if (route != null) {
            if (!route.open()) throw CampaignRuntime.unavailable();
            if (route.queueFull()) throw new ResponseStatusException(org.springframework.http.HttpStatus.TOO_MANY_REQUESTS,"CAMPAIGN_BUSY");
            if (route.mode()==CampaignRuntime.Mode.MYSQL) admission.take(route.campaign());
            else {
                var result = queue.admit(route,key,hash,request);
                if (result.replay()) return resolveTemporaryReplay(key,hash,result.conflict() ? "lua_conflict" : "lua_replay");
                hold = result.hold();
            }
        }
        final var temporary = hold;
        String number;
        try {
            number = budget.call(CampaignDbBudget.Work.ADMISSION, () ->
                    meters.timer("ai.campaign.purchase.transaction", "mode", mode).record(() ->
                            tx.execute(status -> persist(key,request,packageId,route,hash,temporary))));
        } catch (DuplicateKeyException duplicate) {
            if (temporary != null) queue.reclaim(route,temporary);
            return verifyAndResolve(key, hash, "tx_duplicate", () -> temporary == null ? duplicate : CampaignQueue.unknown());
        } catch (ResponseStatusException rejection) {
            if (temporary != null) queue.reclaim(route,temporary);
            switch (rejection.getReason()) {
                case "PRICE_CHANGED", "PACKAGE_UNAVAILABLE", "CAMPAIGN_UNAVAILABLE", "ALREADY_RESERVED", "ALREADY_PURCHASED" -> {
                    return verifyAndResolve(key, hash, "tx_refusal", () -> rejection);
                }
                default -> throw rejection;
            }
        } catch (DataAccessException | TransactionException failure) {
            Optional<PurchaseReplay.Committed> found;
            try {
                found = replay.verifyAfterRollback(key);
            } catch (ResponseStatusException unavailable) {
                replay.recordVerification("tx_unknown", "unavailable");
                failure.addSuppressed(unavailable);
                throw new ResponseStatusException(SERVICE_UNAVAILABLE, "PURCHASE_RESULT_UNKNOWN", failure);
            }
            if (found.isPresent()) return acceptedWithTrigger(key, hash, found.get(), "tx_unknown");
            replay.recordVerification("tx_unknown", "not_found");
            throw new ResponseStatusException(SERVICE_UNAVAILABLE, "PURCHASE_RESULT_UNKNOWN", failure);
        }
        replay.remember(key, new PurchaseReplay.Committed(number, hash));
        return new Accepted(key.requestId(), number);
    }

    private String persist(PurchaseReplay.Key key,Purchase request,long packageId,CampaignRuntime.Route route,
                           byte[] hash,CampaignQueueRedis.Hold hold) {
        if (route != null) route=runtime.requireOpen(route);
        if (hold != null) queue.guard(route,hold);
        Snapshot snapshot = db.query("""
                SELECT version,price_fen,credits FROM credit_package
                 WHERE package_id=? AND status='ACTIVE' FOR SHARE
                """,(r,i) -> new Snapshot(request.packageId(),r.getLong(1),r.getLong(2),r.getLong(3),null),
                packageId).stream().findFirst()
                .orElseThrow(() -> new ResponseStatusException(NOT_FOUND,"PACKAGE_UNAVAILABLE"));
        if (request.packageVersion()!=null && request.packageVersion()!=snapshot.packageVersion()) {
            throw new ResponseStatusException(CONFLICT,"PRICE_CHANGED");
        }
        LocalDateTime acceptedAt = null;
        if (route != null) {
            snapshot = reservations.quote(route.campaign(),snapshot);
            if (request.campaignPriceFen()!=snapshot.amountFen()) throw new ResponseStatusException(CONFLICT,"PRICE_CHANGED");
            if (hold != null) acceptedAt = reservations.acceptedAt(snapshot);
        }
        String no = hold == null ? newId() : hold.purchase();
        String reservation = hold != null ? hold.reservation() : route != null ? newId() : null;
        db.update("""
                INSERT INTO purchase_request(purchase_no,user_id,request_id,payload_hash,order_type,package_id,
                                             snapshot,reservation_id,admission_mode)
                VALUES (?,?,?,?,?,?,?,?,?)
                """,id(no),key.user(),key.requestId(),hash,request.orderType(),packageId,encode(snapshot),
                reservation==null ? null : id(reservation),hold==null ? "MYSQL" : "REDIS_MQ");
        if (hold != null) {
            queue.enqueue(route,hold,key.user(),acceptedAt);
            events.append(CAMPAIGN_CONFIRM,no,no,new CampaignConfirm(no,reservation,Long.toString(route.campaign()),
                    Long.toString(route.epoch())),null);
            // Acquire the queue counter last. A failed reservation rolls back the whole purchase.
            runtime.reserveQueueSlot(route,id(reservation));
        } else {
            Instant createBy = route != null ? reservations.reserve(snapshot,key.user(),no,reservation).toInstant(ZoneOffset.UTC) : null;
            events.append(CREATE,no,no,new Create(no,Long.toString(key.user()),request.orderType(),snapshot,reservation,createBy),null);
        }
        return no;
    }

    private Accepted resolveTemporaryReplay(PurchaseReplay.Key key, byte[] hash, String trigger) {
        Optional<PurchaseReplay.Committed> found;
        try {
            found = replay.verifyAfterRollback(key);
        } catch (ResponseStatusException unavailable) {
            replay.recordVerification(trigger, "unavailable");
            throw new ResponseStatusException(SERVICE_UNAVAILABLE, "PURCHASE_RESULT_UNKNOWN", unavailable);
        }
        if (found.isEmpty()) {
            // Only an uncommitted temporary hold exists in Redis; never issue a final CONFLICT from temp data.
            replay.recordVerification(trigger, "not_found");
            throw CampaignQueue.unknown();
        }
        return acceptedWithTrigger(key, hash, found.get(), trigger);
    }

    private Accepted verifyAndResolve(PurchaseReplay.Key key, byte[] hash, String trigger,
                                      java.util.function.Supplier<RuntimeException> ifAbsent) {
        Optional<PurchaseReplay.Committed> found;
        try {
            found = replay.verifyAfterRollback(key);
        } catch (ResponseStatusException unavailable) {
            replay.recordVerification(trigger, "unavailable");
            throw unavailable;
        }
        if (found.isEmpty()) {
            replay.recordVerification(trigger, "not_found");
            throw ifAbsent.get();
        }
        return acceptedWithTrigger(key, hash, found.get(), trigger);
    }

    private Accepted acceptedWithTrigger(PurchaseReplay.Key key, byte[] hash, PurchaseReplay.Committed saved, String trigger) {
        if (!MessageDigest.isEqual(saved.hash(), hash)) {
            replay.recordVerification(trigger, "conflict");
            throw new ResponseStatusException(CONFLICT, "IDEMPOTENCY_CONFLICT");
        }
        replay.recordVerification(trigger, "replayed");
        return new Accepted(key.requestId(), saved.number());
    }

    private Accepted accepted(PurchaseReplay.Key key, byte[] hash, PurchaseReplay.Committed saved) {
        if (!MessageDigest.isEqual(saved.hash(), hash)) throw new ResponseStatusException(CONFLICT, "IDEMPOTENCY_CONFLICT");
        return new Accepted(key.requestId(), saved.number());
    }

    @GetMapping("/{requestId}")
    Status lookup(@RequestHeader(USER) long user, @PathVariable("requestId") String key) {
        var identity=new PurchaseReplay.Key(user,key);
        var saved=pending.getIfPresent(identity);
        if (saved==null || runtime.recentlyCompleted(saved.reservation())) {
            meters.counter("ai.campaign.lookup.requests", "source", "primary").increment();
            saved=budget.call(CampaignDbBudget.Work.DETAIL, () -> find(user,key))
                    .orElseThrow(() -> new ResponseStatusException(NOT_FOUND,"PURCHASE_NOT_FOUND"));
            if ("REDIS_MQ".equals(saved.mode()) && "QUEUED".equals(saved.state())) {
                pending.put(identity,saved);
            } else {
                pending.invalidate(identity);
            }
        } else {
            meters.counter("ai.campaign.lookup.requests", "source", "cache").increment();
            meters.counter("ai.campaign.lookup.queued.hits").increment();
        }
        if ("REDIS_MQ".equals(saved.mode())) {
            if (saved.state()==null) {
                LOG.error("Purchase is missing its queue intent purchase={}",saved.number());
                throw new ResponseStatusException(SERVICE_UNAVAILABLE,"STATUS_UNAVAILABLE");
            }
            if (!"CONFIRMED".equals(saved.state())) {
                return new Status(key,saved.number(),null,saved.state(),"NONE",null,saved.price(),saved.credits(),saved.reason());
            }
        }
        OrderView view = orders.lookup(saved.number(),user);
        if (view == null) return new Status(key, saved.number(), null, "ACCEPTED", "NONE", null, saved.price(), saved.credits(),null);
        return new Status(key, saved.number(), view.orderNo(), view.orderStatus(), view.fulfillmentStatus(),
                view.expireAt(), view.amountFen(), view.credits(),null);
    }

    private String encode(Object value) {
        try { return json.writeValueAsString(value); }
        catch (JsonProcessingException e) { throw new IllegalStateException(e); }
    }

    private byte[] digest(Purchase request) {
        try { return MessageDigest.getInstance("SHA-256").digest(encode(request).getBytes(StandardCharsets.UTF_8)); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
}
