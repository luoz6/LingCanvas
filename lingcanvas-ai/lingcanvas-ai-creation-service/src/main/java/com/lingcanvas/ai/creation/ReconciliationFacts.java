package com.lingcanvas.ai.creation;

import com.lingcanvas.ai.trade.OutboxInspection.Event;
import com.lingcanvas.ai.trade.ReconciliationOrders.Fact;
import com.lingcanvas.ai.trade.ReconciliationReservations;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import static com.lingcanvas.ai.creation.ReconciliationCases.*;
import static com.lingcanvas.ai.creation.ReconciliationCases.Kind.*;
import static com.lingcanvas.ai.creation.ReconciliationCases.Status.*;
import static com.lingcanvas.ai.trade.Trade.id;

@Component
class ReconciliationFacts {
    record Task(String id,String status,long cost,LocalDateTime createdAt,LocalDateTime authorizedAt,
                LocalDateTime leaseUntil,long frozen,long consumed,long released) {}
    record Cost(String id,String taskId,String providerId,long estimate,Long actual,String status,
                LocalDateTime authorizedAt) {}
    record Grant(String orderNo,String userId,long credits) {}

    private final JdbcTemplate db;
    private final int queueSeconds;
    private final int reviewSeconds;

    ReconciliationFacts(JdbcTemplate db,@Value("${ai.creation.queue-seconds:300}") int queueSeconds,
                        @Value("${ai.creation.review-seconds:86400}") int reviewSeconds) {
        this.db=db;
        this.queueSeconds=queueSeconds;
        this.reviewSeconds=reviewSeconds;
    }

    Map<String,Grant> grants(List<String> orderNos) {
        if (orderNos.isEmpty()) return Map.of();
        Object[] args=orderNos.stream().map(id -> id(id)).toArray();
        var grants=new LinkedHashMap<String,Grant>();
        db.query("""
                SELECT biz_id,user_id,delta_available FROM credit_ledger
                 WHERE biz_type='ORDER' AND action='GRANT' AND biz_id IN (
                """+String.join(",",java.util.Collections.nCopies(args.length,"?"))+")",rs -> {
            grants.put(rs.getString(1),new Grant(rs.getString(1),rs.getString(2),rs.getLong(3)));
        },args);
        return grants;
    }

    Finding payment(Kind kind,String orderNo,Fact order,Fact pay,Grant grant,LocalDateTime now) {
        return payment(kind,orderNo,order,pay,grant,null,false,false,now);
    }

    Finding payment(Kind kind,String orderNo,Fact order,Fact pay,Grant grant,
                    ReconciliationReservations.Fact reservation,boolean reservationsChecked,LocalDateTime now) {
        return payment(kind,orderNo,order,pay,grant,reservation,reservationsChecked,false,now);
    }

    Finding payment(Kind kind,String orderNo,Fact order,Fact pay,Grant grant,
                    ReconciliationReservations.Fact reservation,boolean reservationsChecked,
                    boolean duplicateReservationBinding,LocalDateTime now) {
        var key=new Key(kind,"ORDER",orderNo);
        boolean orderPaid=order!=null && "PAID".equals(order.status());
        boolean orderClosed=order!=null && "CLOSED".equals(order.status());
        boolean payPaid=pay!=null && "PAID".equals(pay.status());
        String paymentNo=pay!=null && pay.paymentNo()!=null ? pay.paymentNo()
                : (order!=null && order.latePayment()!=null && order.latePayment().paymentNo()!=null
                        ? order.latePayment().paymentNo() : (order==null ? null : order.paymentNo()));
        String channelTradeNo=pay!=null && pay.channelTradeNo()!=null ? pay.channelTradeNo()
                : (order!=null && order.latePayment()!=null && order.latePayment().channelTradeNo()!=null
                        ? order.latePayment().channelTradeNo() : (order==null ? null : order.channelTradeNo()));
        Long effectivePayAmount=null;
        if (pay!=null) {
            effectivePayAmount=pay.amountFen();
        } else if (order!=null
                && order.latePayment()!=null
                && order.latePayment().amountFen()>0) {
            effectivePayAmount=order.latePayment().amountFen();
        }

        var evidence=evidence(
                "orderStatus",order==null ? "MISSING" : order.status(),
                "paymentStatus",pay==null ? "MISSING" : pay.status(),
                "orderAmountFen",order==null ? null : order.amountFen(),
                "paymentAmountFen",effectivePayAmount,
                "paymentNo",paymentNo,
                "channel",pay==null ? null : pay.channel(),
                "channelTradeNo",channelTradeNo,
                "fulfillmentStatus",order==null ? null : order.fulfillmentStatus(),
                "expectedCredits",order==null ? null : order.credits(),
                "grantedCredits",grant==null ? null : grant.credits(),
                "orderUserId",order==null ? null : order.userId(),
                "grantUserId",grant==null ? null : grant.userId(),
                "reservationId",order==null ? null : order.reservationId(),
                "purchaseNo",order==null ? null : order.purchaseNo(),
                "reservationStatus",reservation==null ? null : reservation.status(),
                "reservationPurchaseNo",reservation==null ? null : reservation.purchaseNo(),
                "reservationOrderNo",reservation==null ? null : reservation.orderNo(),
                "reservationUserId",reservation==null ? null : reservation.userId(),
                "reserveFlows",reservation==null ? null : reservation.reserveFlows(),
                "sellFlows",reservation==null ? null : reservation.sellFlows(),
                "releaseFlows",reservation==null ? null : reservation.releaseFlows());

        var linkageMismatches=new ArrayList<String>();
        if (order!=null && !Objects.equals(orderNo,order.orderNo())) {
            linkageMismatches.add("ORDER_NO_MISMATCH");
        }
        if (pay!=null && !Objects.equals(orderNo,pay.orderNo())) {
            linkageMismatches.add("PAY_ORDER_NO_MISMATCH");
        }
        if (grant!=null && !Objects.equals(orderNo,grant.orderNo())) {
            linkageMismatches.add("GRANT_ORDER_NO_MISMATCH");
        }

        boolean amountConflict=order!=null && pay!=null && order.amountFen()!=pay.amountFen();
        boolean closedConflict=(payPaid && orderClosed) || (orderClosed && order.latePayment()!=null);
        LocalDateTime payUpdatedRef=pay==null ? null : pay.updatedAt();
        boolean missingOrderOverdue=payPaid && order==null
                && (payUpdatedRef==null || !payUpdatedRef.plusMinutes(5).isAfter(now));
        boolean missingOrderPropagating=payPaid && order==null && !missingOrderOverdue;
        LocalDateTime orderPaidRef=order==null ? null : (order.paidAt()!=null ? order.paidAt() : order.updatedAt());
        boolean missingPaymentOverdue=orderPaid && !payPaid
                && (orderPaidRef==null || !orderPaidRef.plusMinutes(5).isAfter(now));
        boolean missingPaymentPropagating=orderPaid && !payPaid && !missingPaymentOverdue;
        boolean badGrant=false;
        if (grant!=null) {
            if (order==null || !orderPaid) {
                badGrant=true;
                linkageMismatches.add("UNEXPECTED_GRANT");
            } else {
                if (!Objects.equals(grant.userId(),order.userId())) {
                    badGrant=true;
                    linkageMismatches.add("GRANT_USER_MISMATCH");
                }
                if (order.credits()==null || grant.credits()!=order.credits()) {
                    badGrant=true;
                    linkageMismatches.add("GRANT_CREDITS_MISMATCH");
                }
            }
        }

        boolean seckill=order!=null && order.reservationId()!=null;
        boolean reservationHardConflict=false;
        boolean reservationMissingOverdue=false;
        boolean reservationSoldPending=false;
        boolean reservationReleasePending=false;
        if (seckill && reservationsChecked) {
            if (duplicateReservationBinding) {
                linkageMismatches.add("DUPLICATE_RESERVATION_BINDING");
                reservationHardConflict=true;
            }
            if (reservation==null) {
                LocalDateTime ref=orderPaid && order.paidAt()!=null ? order.paidAt() : order.updatedAt();
                reservationMissingOverdue=ref==null || !ref.plusMinutes(5).isAfter(now);
            } else {
                if (!Objects.equals(order.reservationId(),reservation.reservationId())) {
                    linkageMismatches.add("RESERVATION_ID_MISMATCH");
                }
                if (order.purchaseNo()==null || !Objects.equals(order.purchaseNo(),reservation.purchaseNo())) {
                    linkageMismatches.add("PURCHASE_NO_MISMATCH");
                }
                if (reservation.orderNo()!=null && !Objects.equals(orderNo,reservation.orderNo())) {
                    linkageMismatches.add("RESERVATION_ORDER_NO_MISMATCH");
                }
                if ("SOLD".equals(reservation.status()) && reservation.orderNo()==null) {
                    linkageMismatches.add("SOLD_WITHOUT_ORDER_NO");
                }
                if (order.userId()==null || !Objects.equals(order.userId(),reservation.userId())) {
                    linkageMismatches.add("RESERVATION_USER_MISMATCH");
                }
                if (reservation.reqPurchaseNo()!=null) {
                    if (!Objects.equals(reservation.purchaseNo(),reservation.reqPurchaseNo())
                            || !Objects.equals(order.purchaseNo(),reservation.reqPurchaseNo())) {
                        linkageMismatches.add("PURCHASE_RECORD_PURCHASE_NO_MISMATCH");
                    }
                    if (reservation.reqReservationId()==null
                            || !Objects.equals(reservation.reservationId(),reservation.reqReservationId())) {
                        linkageMismatches.add("PURCHASE_RECORD_RESERVATION_ID_MISMATCH");
                    }
                    if (reservation.reqUserId()==null
                            || !Objects.equals(order.userId(),reservation.reqUserId())
                            || !Objects.equals(reservation.userId(),reservation.reqUserId())) {
                        linkageMismatches.add("PURCHASE_RECORD_USER_MISMATCH");
                    }
                }
                if ((orderPaid && "RELEASED".equals(reservation.status()))
                        || (orderClosed && "SOLD".equals(reservation.status()))) {
                    linkageMismatches.add("RESERVATION_STATE_CONFLICT");
                }
                if (reservation.reserveFlows()!=1) {
                    linkageMismatches.add("STOCK_FLOW_RESERVE_MISMATCH");
                }
                if (reservation.sellFlows()+reservation.releaseFlows()>1) {
                    linkageMismatches.add("STOCK_FLOW_DOUBLE_TERMINAL");
                }
                if ("RESERVED".equals(reservation.status())
                        && (reservation.sellFlows()!=0 || reservation.releaseFlows()!=0)) {
                    linkageMismatches.add("STOCK_FLOW_RESERVED_HAS_TERMINAL");
                }
                if ("SOLD".equals(reservation.status())
                        && (reservation.sellFlows()!=1 || reservation.releaseFlows()!=0)) {
                    linkageMismatches.add("STOCK_FLOW_SOLD_MISMATCH");
                }
                if ("RELEASED".equals(reservation.status())
                        && (reservation.releaseFlows()!=1 || reservation.sellFlows()!=0)) {
                    linkageMismatches.add("STOCK_FLOW_RELEASED_MISMATCH");
                }
                if (!linkageMismatches.isEmpty()) {
                    reservationHardConflict=true;
                }
                if (!reservationHardConflict && "RESERVED".equals(reservation.status())) {
                    if (orderPaid) reservationSoldPending=true;
                    else if (orderClosed) reservationReleasePending=true;
                }
            }
        }

        if (!linkageMismatches.isEmpty()) {
            evidence.put("linkageMismatches",String.join(",",linkageMismatches));
        }

        if (closedConflict) {
            evidence.put("conflictType","PAYMENT_AFTER_CLOSE");
            evidence.put("disposition",order.latePayment()!=null ? order.latePayment().disposition() : "PENDING_RECEIPT_VERIFICATION");
            evidence.put("actionPolicy","NO_REOPEN_NO_AUTO_REFUND");
            if (order.latePayment()!=null && order.latePayment().exceptionStatus()!=null) {
                evidence.put("orderExceptionStatus",order.latePayment().exceptionStatus());
            }
        } else if (amountConflict) {
            evidence.put("conflictType","AMOUNT_MISMATCH");
        } else if (!linkageMismatches.isEmpty() || reservationHardConflict) {
            evidence.put("conflictType","CROSS_SYSTEM_LINKAGE_MISMATCH");
        } else if (missingPaymentOverdue) {
            evidence.put("conflictType","MISSING_PAYMENT");
        } else if (missingOrderOverdue) {
            evidence.put("conflictType","MISSING_ORDER");
        } else if (reservationMissingOverdue) {
            evidence.put("conflictType","RESERVATION_MISSING");
        }

        boolean conflict=amountConflict || closedConflict || missingOrderOverdue || missingPaymentOverdue
                || badGrant || reservationHardConflict || reservationMissingOverdue || !linkageMismatches.isEmpty();
        if (kind==PAYMENT_MISMATCH) {
            if (conflict) return new Finding(key,MANUAL,evidence,now.plusDays(1));
            if (missingPaymentPropagating) {
                LocalDateTime due=orderPaidRef.plusMinutes(5);
                evidence.put("propagationStage","PAYMENT_PROPAGATING");
                return new Finding(key,OPEN,evidence,due,true);
            }
            if (missingOrderPropagating) {
                LocalDateTime due=payUpdatedRef.plusMinutes(5);
                evidence.put("propagationStage","ORDER_PROPAGATING");
                return new Finding(key,OPEN,evidence,due,true);
            }
            if (reservationReleasePending) {
                LocalDateTime ref=order.updatedAt()!=null ? order.updatedAt() : now;
                LocalDateTime due=ref.plusMinutes(5);
                boolean inFlight=due.isAfter(now);
                evidence.put("propagationStage",inFlight ? "RESERVATION_RELEASE_PENDING" : "RESERVATION_RELEASE_OVERDUE");
                return inFlight ? new Finding(key,OPEN,evidence,due,true)
                        : new Finding(key,OPEN,evidence,now.plusMinutes(5));
            }
            return null;
        }
        if (conflict) return new Finding(key,MANUAL,evidence,now.plusDays(1));
        if (!(payPaid || orderPaid)) return null;
        boolean grantHealthy=orderPaid && "GRANTED".equals(order.fulfillmentStatus()) && grant!=null
                && Objects.equals(grant.userId(),order.userId())
                && order.credits()!=null && grant.credits()==order.credits();
        boolean reservationHealthy=!seckill || !reservationsChecked
                || (reservation!=null && "SOLD".equals(reservation.status())
                        && reservation.sellFlows()==1 && reservation.releaseFlows()==0);
        if (grantHealthy && reservationHealthy) return null;
        LocalDateTime paidAt=orderPaid && order.paidAt()!=null ? order.paidAt()
                : (pay!=null && pay.updatedAt()!=null ? pay.updatedAt()
                        : (order!=null && order.updatedAt()!=null ? order.updatedAt() : now));
        LocalDateTime due=paidAt.plusMinutes(5);
        boolean inFlight=due.isAfter(now);
        if (reservationSoldPending && grantHealthy) {
            evidence.put("propagationStage",inFlight ? "RESERVATION_SOLD_PENDING" : "RESERVATION_SOLD_OVERDUE");
        } else {
            evidence.put("propagationStage",inFlight ? "FULFILLMENT_PROPAGATING" : "FULFILLMENT_OVERDUE");
        }
        return inFlight ? new Finding(key,OPEN,evidence,due,true)
                : new Finding(key,OPEN,evidence,now.plusMinutes(5));
    }

    List<Task> tasks(long after,boolean exact,LocalDateTime until) {
        String where=exact ? "t.task_id=?" : "t.task_id>? AND t.created_at<=?";
        Object[] args=exact ? new Object[]{after} : new Object[]{after,until};
        return db.query("""
                SELECT t.task_id,t.status,t.cost_credits,t.created_at,w.authorized_at,t.lease_until,
                       COALESCE(f.delta_frozen,0),COALESCE(c.delta_consumed,0),COALESCE(r.delta_available,0)
                  FROM (SELECT t.task_id,t.user_id,t.status,t.cost_credits,t.created_at,t.current_attempt_id,t.lease_until
                          FROM creation_task t WHERE
                """+where+"""
                         ORDER BY t.task_id LIMIT 100) t
                  LEFT JOIN wan_submission w ON w.attempt_id=t.current_attempt_id
                  LEFT JOIN credit_ledger f ON f.biz_type='TASK' AND f.biz_id=t.task_id AND f.user_id=t.user_id AND f.action='FREEZE'
                  LEFT JOIN credit_ledger c ON c.biz_type='TASK' AND c.biz_id=t.task_id AND c.user_id=t.user_id AND c.action='CONSUME'
                  LEFT JOIN credit_ledger r ON r.biz_type='TASK' AND r.biz_id=t.task_id AND r.user_id=t.user_id AND r.action='RELEASE'
                 ORDER BY t.task_id
                """,(r,n) -> new Task(r.getString(1),r.getString(2),r.getLong(3),time(r,4),time(r,5),time(r,6),
                r.getLong(7),r.getLong(8),r.getLong(9)),args);
    }

    Finding task(Kind kind,Task row,LocalDateTime now) {
        var key=new Key(kind,"TASK",row.id());
        var facts=evidence("taskStatus",row.status(),"expectedCredits",row.cost(),"frozenCredits",row.frozen(),
                "consumedCredits",row.consumed(),"releasedCredits",row.released(),"leaseUntil",row.leaseUntil());
        boolean success="SUCCEEDED".equals(row.status());
        boolean terminal=success || "FAILED".equals(row.status()) || "CANCELLED".equals(row.status());
        if (kind==TASK_LEDGER) {
            boolean invalid=row.frozen()!=row.cost() || row.consumed()!=(success ? row.cost() : 0)
                    || row.released()!=(success ? 0 : row.cost());
            return terminal && invalid ? new Finding(key,MANUAL,facts,now.plusDays(1)) : null;
        }
        LocalDateTime deadline=row.authorizedAt()!=null ? row.authorizedAt().plusSeconds(reviewSeconds)
                : "QUEUED".equals(row.status()) ? row.createdAt().plusSeconds(queueSeconds)
                : row.createdAt().plusSeconds(reviewSeconds);
        boolean frozen=row.frozen()>0 && row.consumed()==0 && row.released()==0;
        return !terminal && frozen && !deadline.isAfter(now)
                ? new Finding(key,OPEN,facts,now.plusMinutes(5)) : null;
    }

    List<Cost> costs(long after,boolean exact,LocalDateTime until) {
        String where=exact ? "w.attempt_id=?" : "w.attempt_id>? AND w.authorized_at<=?";
        Object[] args=exact ? new Object[]{after} : new Object[]{after,until.minusDays(1)};
        return db.query("""
                SELECT w.attempt_id,a.task_id,l.provider_id,l.estimated_cost,l.actual_cost,l.status,w.authorized_at
                  FROM wan_submission w JOIN model_cost_ledger l ON l.attempt_id=w.attempt_id
                  JOIN task_attempt a ON a.attempt_id=w.attempt_id
                 WHERE
                """+where+" ORDER BY w.attempt_id LIMIT 100",(r,n) ->
                new Cost(r.getString(1),r.getString(2),r.getString(3),r.getLong(4),r.getObject(5,Long.class),
                        r.getString(6),time(r,7)),args);
    }

    Finding cost(Cost row,LocalDateTime now) {
        return row.authorizedAt()==null || row.authorizedAt().plusDays(1).isAfter(now) || row.actual()!=null ? null
                : new Finding(new Key(COST_UNKNOWN,"ATTEMPT",row.id()),OPEN,
                    evidence("taskId",row.taskId(),"providerId",row.providerId(),"estimatedMicros",row.estimate(),
                            "costStatus",row.status(),"authorizedAt",row.authorizedAt()),now.plusDays(1));
    }

    Finding outbox(String service,Event event,LocalDateTime now) {
        var key=new Key(OUTBOX_FAILED,service,event.eventId());
        if ("SENT".equals(event.state())) return null;
        return new Finding(key,OPEN,evidence("eventState",event.state(),"topic",event.topic(),
                "businessId",event.bizId(),"attempts",event.attempts(),"nextSendAt",event.nextSendAt(),
                "leaseUntil",event.leaseUntil()),now.plusMinutes(5));
    }

    static Finding missing(Key key,LocalDateTime now) {
        return new Finding(key,MANUAL,Map.of("sourceRecord","MISSING"),now.plusDays(1));
    }

    private static Map<String,String> evidence(Object... entries) {
        var facts=new LinkedHashMap<String,String>();
        for (int index=0;index<entries.length;index+=2) {
            if (entries[index+1]!=null) facts.put((String)entries[index],entries[index+1].toString());
        }
        return facts;
    }

    private static LocalDateTime time(java.sql.ResultSet row,int index) throws java.sql.SQLException {
        return row.getObject(index,LocalDateTime.class);
    }
}
