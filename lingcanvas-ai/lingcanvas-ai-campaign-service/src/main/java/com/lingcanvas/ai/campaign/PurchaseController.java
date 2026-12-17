package com.lingcanvas.ai.campaign;

import com.lingcanvas.ai.outbox.LocalEvents;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import static com.lingcanvas.ai.trade.Trade.*;
import static org.springframework.http.HttpStatus.*;

@RestController
@RequestMapping("/api/purchases")
class PurchaseController {
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final LocalEvents events;
    private final ObjectMapper json;
    private final CampaignOrders orders;
    private final CampaignReservations reservations;
    private final CampaignAdmission admission;

    PurchaseController(JdbcTemplate db, TransactionTemplate tx, LocalEvents events, ObjectMapper json,
                       CampaignOrders orders, CampaignReservations reservations, CampaignAdmission admission) {
        this.db = db;
        this.tx = tx;
        this.events = events;
        this.json = json;
        this.orders = orders;
        this.reservations = reservations;
        this.admission = admission;
    }

    record Purchase(String orderType, String packageId, String campaignId, Long packageVersion,
                    @JsonInclude(JsonInclude.Include.NON_NULL) Long campaignPriceFen) {
        Purchase(String orderType,String packageId,String campaignId,Long packageVersion) {
            this(orderType,packageId,campaignId,packageVersion,null);
        }
    }
    record Accepted(String requestId, String purchaseNo) {}
    record Status(String requestId, String purchaseNo, String orderNo, String orderStatus,
                  String fulfillmentStatus, Instant expireAt, long amountFen, long credits) {}
    private record Saved(String number, byte[] hash, long price, long credits) {
        Accepted replay(String key, byte[] expected) {
            if (!MessageDigest.isEqual(hash, expected)) throw new ResponseStatusException(CONFLICT, "IDEMPOTENCY_CONFLICT");
            return new Accepted(key, number);
        }
    }

    private Optional<Saved> find(long user, String key) {
        return db.query("""
                SELECT purchase_no,payload_hash,snapshot->>'$.amountFen',snapshot->>'$.credits'
                  FROM purchase_request WHERE user_id=? AND request_id=?
                """, (r, i) -> new Saved(r.getString(1), r.getBytes(2), r.getLong(3), r.getLong(4)),
                user, key).stream().findFirst();
    }

    @PostMapping
    @ResponseStatus(HttpStatus.ACCEPTED)
    Accepted submit(@RequestHeader(USER) long user, @RequestHeader("Idempotency-Key") String key,
                    @RequestBody Purchase request) {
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
        var prior = find(user, key);
        if (prior.isPresent()) return prior.get().replay(key, hash);
        try {
            if (flash) admission.take(campaignId);
            return tx.execute(status -> {
                Snapshot snapshot = db.query("""
                        SELECT version,price_fen,credits FROM credit_package
                        WHERE package_id=? AND status='ACTIVE' FOR SHARE
                        """, (r, i) -> new Snapshot(request.packageId(), r.getLong(1), r.getLong(2),
                                r.getLong(3), null), packageId).stream().findFirst()
                        .orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "PACKAGE_UNAVAILABLE"));
                if (request.packageVersion() != null && request.packageVersion() != snapshot.packageVersion()) {
                    throw new ResponseStatusException(CONFLICT, "PRICE_CHANGED");
                }
                if (flash) {
                    snapshot=reservations.quote(campaignId,snapshot);
                    if (request.campaignPriceFen()!=snapshot.amountFen()) {
                        throw new ResponseStatusException(CONFLICT,"PRICE_CHANGED");
                    }
                }
                String no = newId();
                String reservation = flash ? newId() : null;
                db.update("""
                        INSERT INTO purchase_request(purchase_no,user_id,request_id,payload_hash,order_type,package_id,snapshot,reservation_id)
                        VALUES (?,?,?,?,?,?,?,?)
                        """, id(no), user, key, hash, request.orderType(), packageId, encode(snapshot),
                        reservation==null ? null : id(reservation));
                Instant createBy = flash ? reservations.reserve(snapshot,user,no,reservation).toInstant(ZoneOffset.UTC) : null;
                events.append(CREATE, no, no, new Create(no, Long.toString(user), request.orderType(), snapshot,reservation,createBy), null);
                return new Accepted(key, no);
            });
        } catch (DuplicateKeyException | ResponseStatusException rejection) {
            // A concurrent purchase can commit before a price change or withdrawal. Read outside
            // the rolled-back transaction so the original snapshot wins even under REPEATABLE READ.
            return find(user, key).orElseThrow(() -> rejection).replay(key, hash);
        }
    }

    @GetMapping("/{requestId}")
    Status lookup(@RequestHeader(USER) long user, @PathVariable("requestId") String key) {
        Saved saved = find(user, key).orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "PURCHASE_NOT_FOUND"));
        OrderView view = orders.lookup(saved.number(),user);
        if (view == null) return new Status(key, saved.number(), null, "ACCEPTED", "NONE", null, saved.price(), saved.credits());
        return new Status(key, saved.number(), view.orderNo(), view.orderStatus(), view.fulfillmentStatus(),
                view.expireAt(), view.amountFen(), view.credits());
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
