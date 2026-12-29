package com.lingcanvas.ai.trade;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.security.SecureRandom;
import java.time.Instant;

/** Public IDs are decimal strings. Only database columns and server-side arithmetic use long. */
public final class Trade {
    private Trade() {}
    public static final String USER = "X-AI-User";
    public static final String INTERNAL = "X-AI-Internal";
    public static final String CREATE = "ai-order-create";
    public static final String CAMPAIGN_CONFIRM = "ai-campaign-confirm";
    public static final String TERMINATE = "ai-order-terminate";
    public static final String EXPIRE = "ai-order-expire";
    public static final String CLOSE_REQUEST = "ai-payment-close-requested";
    public static final String PAYMENT_CLOSED = "ai-payment-closed";
    public static final String ORDER_CLOSED = "ai-order-closed";
    public static final String CONFIRMED = "ai-payment-confirmed";
    public static final String PAID = "ai-order-paid";
    public static final String GRANTED = "ai-credit-granted";
    public static final String READY = "ai-task-ready";
    private static final SecureRandom RANDOM = new SecureRandom();

    public static String newId() {
        return Long.toString(RANDOM.nextLong(1, Long.MAX_VALUE));
    }

    public static long id(String value) {
        if (value == null || !value.matches("[1-9][0-9]{0,18}")) throw new IllegalArgumentException("Invalid ID");
        return Long.parseLong(value);
    }

    public record CampaignConfirm(String purchaseNo,String reservationId,String campaignId,String epoch) {
        public CampaignConfirm {
            id(purchaseNo);
            id(reservationId);
            id(campaignId);
            id(epoch);
        }
    }

    public record Snapshot(String packageId, long packageVersion, long amountFen, long credits,
                           String campaignId) {
        public Snapshot {
            id(packageId);
            if (campaignId != null) id(campaignId);
            if (packageVersion <= 0 || amountFen <= 0 || credits <= 0) throw new IllegalArgumentException();
        }
    }
    public record Create(String purchaseNo, String userId, String orderType, Snapshot snapshot,
                         String reservationId, @JsonInclude(JsonInclude.Include.NON_NULL) Instant createBy) {
        public Create(String purchaseNo, String userId, String orderType, Snapshot snapshot, String reservationId) {
            this(purchaseNo,userId,orderType,snapshot,reservationId,null);
        }

        public Create {
            id(purchaseNo);
            id(userId);
            if (snapshot == null) throw new IllegalArgumentException("Missing purchase snapshot");
            switch (orderType == null ? "" : orderType) {
                case "NORMAL" -> {
                    if (reservationId != null || snapshot.campaignId() != null || createBy != null)
                        throw new IllegalArgumentException("Unexpected campaign data");
                }
                case "SECKILL" -> {
                    id(reservationId);
                    if (snapshot.campaignId() == null || createBy == null || createBy.getNano()%1_000_000 != 0)
                        throw new IllegalArgumentException("Missing or invalid reservation deadline");
                }
                default -> throw new IllegalArgumentException("Unknown order type");
            }
        }
    }
    public record Expire(String orderNo, Instant expireAt) {
        public Expire {
            id(orderNo);
            if (expireAt == null) throw new IllegalArgumentException();
        }
    }
    public record CloseRequest(String orderNo, long amountFen, Instant expireAt,
                               @JsonInclude(JsonInclude.Include.NON_DEFAULT) boolean early) {
        public CloseRequest(String orderNo,long amountFen,Instant expireAt) {
            this(orderNo,amountFen,expireAt,false);
        }
        public CloseRequest {
            id(orderNo);
            if (amountFen <= 0 || expireAt == null || expireAt.getNano() % 1_000_000 != 0)
                throw new IllegalArgumentException();
        }
    }
    public record PaymentClosed(String orderNo, long amountFen, Instant expireAt, String paymentNo, Instant closedAt,
                                @JsonInclude(JsonInclude.Include.NON_DEFAULT) boolean early) {
        public PaymentClosed(String orderNo,long amountFen,Instant expireAt,String paymentNo,Instant closedAt) {
            this(orderNo,amountFen,expireAt,paymentNo,closedAt,false);
        }
        public PaymentClosed {
            id(orderNo);
            if (paymentNo != null) id(paymentNo);
            if (amountFen <= 0 || expireAt == null || closedAt == null || (!early && closedAt.isBefore(expireAt)))
                throw new IllegalArgumentException();
        }
    }
    public record OrderClosed(String orderNo, String purchaseNo, String reservationId) {}
    public record PaymentRequest(String orderNo, long amountFen, Instant expireAt,
                                 @JsonInclude(JsonInclude.Include.NON_NULL) String channel) {
        public PaymentRequest(String orderNo, long amountFen, Instant expireAt) {
            this(orderNo, amountFen, expireAt, null);
        }
    }
    public record Payment(String orderNo, String paymentNo, String status,
                          @JsonInclude(JsonInclude.Include.NON_NULL) String channel,
                          @JsonInclude(JsonInclude.Include.NON_NULL) String payAction,
                          @JsonInclude(JsonInclude.Include.NON_NULL) String payPayload) {
        public Payment(String orderNo, String paymentNo, String status) {
            this(orderNo, paymentNo, status, null, null, null);
        }
    }
    public record PaymentChannels(boolean mockEnabled, boolean alipaySandboxEnabled, String defaultChannel) {}
    public record Confirmed(String orderNo, String paymentNo, String channelTradeNo, long amountFen) {}
    public record Paid(String orderNo, String userId, String reservationId, long credits,
                       @JsonInclude(JsonInclude.Include.NON_NULL) String purchaseNo) {
        public Paid(String orderNo, String userId, String reservationId, long credits) {
            this(orderNo,userId,reservationId,credits,null);
        }
    }
    public record Granted(String orderNo, String ledgerId, long credits) {}
    public record GrantEvidence(String orderNo, String userId, String ledgerId, long credits) {}
    public record TaskReady(String taskId) {}
    public record OrderSummary(String orderNo, String orderStatus, String fulfillmentStatus, Instant expireAt) {}
    public record OrderView(String orderNo, String orderStatus, String fulfillmentStatus, Instant expireAt,
                            long amountFen, long credits, @JsonInclude(JsonInclude.Include.NON_NULL) String reservationId) {
        public OrderView(String orderNo, String orderStatus, String fulfillmentStatus, Instant expireAt,
                         long amountFen, long credits) {
            this(orderNo,orderStatus,fulfillmentStatus,expireAt,amountFen,credits,null);
        }
    }
    public record BatchOrderItem(String purchaseNo,
                                 @JsonInclude(JsonInclude.Include.NON_NULL) String userId,
                                 String result,
                                 @JsonInclude(JsonInclude.Include.NON_NULL) OrderView order) {
        public static final String FOUND = "FOUND";
        public static final String NOT_FOUND = "NOT_FOUND";
    }
}
