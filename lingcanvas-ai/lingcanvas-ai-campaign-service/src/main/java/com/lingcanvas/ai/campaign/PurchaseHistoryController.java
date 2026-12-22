package com.lingcanvas.ai.campaign;

import com.lingcanvas.ai.trade.Trade.OrderSummary;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClientException;
import org.springframework.web.server.ResponseStatusException;

import static com.lingcanvas.ai.trade.Trade.USER;
import static com.lingcanvas.ai.trade.Trade.id;
import static org.springframework.http.HttpStatus.BAD_REQUEST;
import static org.springframework.http.HttpStatus.UNAUTHORIZED;

@RestController
class PurchaseHistoryController {
    private static final Logger LOG = LoggerFactory.getLogger(PurchaseHistoryController.class);
    private static final String LIST = """
            SELECT p.request_id,p.purchase_no,p.order_type,p.package_id,p.snapshot->>'$.amountFen' amount_fen,
                   p.snapshot->>'$.credits' credits,p.created_at,p.admission_mode,i.state,i.reason
              FROM purchase_request p LEFT JOIN campaign_intent i
                ON i.purchase_no=p.purchase_no AND i.reservation_id=p.reservation_id AND i.user_id=p.user_id
             WHERE p.user_id=?
            """;
    private static final String TAIL = " ORDER BY p.created_at DESC,p.purchase_no DESC LIMIT ?";
    private final JdbcTemplate db;
    private final CampaignOrders orders;
    private final CampaignDbBudget budget;
    private final SecretKeySpec cursorKey;

    private record Purchase(String requestId, String purchaseNo, String orderType, String packageId,
                            long amountFen, long credits, Instant createdAt,String admissionMode,String state,String reason) {
        boolean needsOrder() { return !"REDIS_MQ".equals(admissionMode) || "CONFIRMED".equals(state); }

        Item present(OrderSummary order, boolean available) {
            if (!needsOrder()) {
                if (state==null) LOG.error("Purchase history is missing a queue intent purchase={}",purchaseNo);
                return new Item(requestId,purchaseNo,null,orderType,packageId,amountFen,credits,state,
                        state==null ? null : "NONE",createdAt,null,state==null ? "UNAVAILABLE" : "AVAILABLE",reason);
            }
            if (!available) return new Item(requestId,purchaseNo,null,orderType,packageId,amountFen,
                    credits,null,null,createdAt,null,"UNAVAILABLE",null);
            if (order == null) return new Item(requestId,purchaseNo,null,orderType,packageId,amountFen,
                    credits,"ACCEPTED","NONE",createdAt,null,"AVAILABLE",null);
            return new Item(requestId,purchaseNo,order.orderNo(),orderType,packageId,amountFen,
                    credits,order.orderStatus(),order.fulfillmentStatus(),createdAt,order.expireAt(),"AVAILABLE",null);
        }
    }
    record Item(String requestId, String purchaseNo, String orderNo, String orderType, String packageId,
                long amountFen, long credits, String orderStatus, String fulfillmentStatus,
                Instant createdAt, Instant expireAt, String lookupStatus, String rejectionCode) {}
    record Page(List<Item> items, String nextCursor) {}
    private record Position(LocalDateTime createdAt, long purchaseNo) {}

    PurchaseHistoryController(JdbcTemplate db, CampaignOrders orders, CampaignDbBudget budget,
                              @Value("${AI_INTERNAL_KEY}") String key) {
        this.db = db;
        this.orders = orders;
        this.budget = budget;
        this.cursorKey = new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA256");
    }

    @GetMapping("/api/purchases")
    ResponseEntity<Page> list(@RequestHeader(value = USER, required = false) Long user,
                              @RequestParam(value = "cursor", required = false) String cursor,
                              @RequestParam(value = "limit", defaultValue = "20") int limit,
                              @RequestHeader(value = "X-Trace-Id", required = false) String traceId) {
        if (user == null || user <= 0) throw new ResponseStatusException(UNAUTHORIZED, "UNAUTHORIZED");
        if (limit < 1 || limit > 50) throw new ResponseStatusException(BAD_REQUEST, "INVALID_ARGUMENT");
        Position after = cursor == null ? null : decode(user, cursor);
        List<Purchase> purchases = budget.call(CampaignDbBudget.Work.DETAIL, () -> read(user, after, limit + 1));
        String nextCursor = purchases.size() > limit ? encode(user, purchases.get(limit - 1)) : null;
        var visible = purchases.subList(0, Math.min(limit, purchases.size()));
        List<Item> items = resolve(user, visible, traceId);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new Page(items, nextCursor));
    }

    private List<Purchase> read(long user, Position after, int limit) {
        String sql = LIST + (after == null ? "" : " AND (p.created_at<? OR (p.created_at=? AND p.purchase_no<?))") + TAIL;
        Object[] args = after == null ? new Object[]{user, limit}
                : new Object[]{user, after.createdAt(), after.createdAt(), after.purchaseNo(), limit};
        return db.query(sql, (row, i) -> new Purchase(row.getString("request_id"), row.getString("purchase_no"),
                row.getString("order_type"), row.getString("package_id"), row.getLong("amount_fen"),
                row.getLong("credits"),row.getObject("created_at",LocalDateTime.class).toInstant(ZoneOffset.UTC),
                row.getString("admission_mode"),row.getString("state"),row.getString("reason")),args);
    }

    private List<Item> resolve(long user, List<Purchase> purchases, String traceId) {
        var remote = purchases.stream().filter(Purchase::needsOrder).map(Purchase::purchaseNo).toList();
        if (remote.isEmpty()) return purchases.stream().map(purchase -> purchase.present(null,true)).toList();
        Map<String, OrderSummary> summaries;
        try {
            summaries = orders.lookupPage(remote,user);
        } catch (RestClientException | ResponseStatusException unavailable) {
            LOG.warn("Purchase history order lookup unavailable traceId={} type={}",
                    PurchaseHistoryErrors.trace(traceId), unavailable.getClass().getSimpleName());
            return purchases.stream().map(purchase -> purchase.present(null, false)).toList();
        }
        return purchases.stream().map(purchase -> purchase.present(summaries.get(purchase.purchaseNo()), true)).toList();
    }

    private String encode(long user, Purchase last) {
        long time = last.createdAt().toEpochMilli(), number = id(last.purchaseNo());
        byte[] cursor = ByteBuffer.allocate(48).putLong(time).putLong(number).put(sign(user, time, number)).array();
        return Base64.getUrlEncoder().withoutPadding().encodeToString(cursor);
    }

    private Position decode(long user, String cursor) {
        try {
            if (cursor.length() != 64) throw new IllegalArgumentException();
            var raw = ByteBuffer.wrap(Base64.getUrlDecoder().decode(cursor));
            long time = raw.getLong(), number = raw.getLong();
            byte[] signature = new byte[32];
            raw.get(signature);
            if (!MessageDigest.isEqual(signature, sign(user, time, number))) throw new IllegalArgumentException();
            return new Position(LocalDateTime.ofInstant(Instant.ofEpochMilli(time), ZoneOffset.UTC), number);
        } catch (IllegalArgumentException invalid) {
            throw new ResponseStatusException(BAD_REQUEST, "INVALID_CURSOR");
        }
    }

    private byte[] sign(long user, long time, long number) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(cursorKey);
            mac.update("purchases:v1".getBytes(StandardCharsets.UTF_8));
            return mac.doFinal(ByteBuffer.allocate(24).putLong(user).putLong(time).putLong(number).array());
        } catch (GeneralSecurityException error) {
            throw new IllegalStateException("Could not sign purchase cursor", error);
        }
    }
}
