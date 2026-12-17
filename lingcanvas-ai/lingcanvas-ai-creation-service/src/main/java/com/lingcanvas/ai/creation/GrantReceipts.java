package com.lingcanvas.ai.creation;

import com.lingcanvas.ai.outbox.LocalEvents;
import com.lingcanvas.ai.trade.Trade.Granted;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import static com.lingcanvas.ai.trade.Trade.GRANTED;

@Component
class GrantReceipts {
    private static final Logger LOG = LoggerFactory.getLogger(GrantReceipts.class);
    private static final int MAX_ATTEMPTS = 13;
    private final JdbcTemplate db;
    private final LocalEvents events;

    GrantReceipts(JdbcTemplate db, LocalEvents events) {
        this.db = db;
        this.events = events;
    }

    // Invoked while holding the original GRANT ledger lock. Never write to the account here.
    void repair(Granted grant, String trace) {
        var ids = db.query("""
                SELECT event_id, payload->>'$.payload.ledgerId', payload->>'$.payload.credits',
                       payload->>'$.payload.orderNo'
                  FROM outbox_event WHERE topic=? AND biz_id=? FOR UPDATE
                """, (r, i) -> {
            if (!grant.ledgerId().equals(r.getString(2)) || grant.credits() != r.getLong(3)
                    || !grant.orderNo().equals(r.getString(4))) {
                throw new IllegalStateException("Conflicting grant receipt");
            }
            return r.getString(1);
        }, GRANTED, grant.orderNo());
        if (ids.isEmpty()) {
            events.append(GRANTED, grant.orderNo(), trace, grant, null);
        } else if (ids.size() == 1) {
            db.update("""
                    UPDATE outbox_event SET state='PENDING',next_send_at=UTC_TIMESTAMP(3)
                     WHERE event_id=? AND state='FAILED' AND attempts<?
                    """, ids.get(0), MAX_ATTEMPTS);
        } else {
            throw new IllegalStateException("Multiple grant receipts for one order");
        }
    }

    // Replaying the original input event can stop at consumed_event, so recovery is independent of it.
    // Keep the original event ID, attempt counter and relay backoff. Never touch active leases or SENT rows.
    @Scheduled(fixedDelayString = "${ai.receipts.scan-ms:10000}")
    void retryDue() {
        int count = db.update("""
                UPDATE outbox_event e SET state='PENDING'
                 WHERE state='FAILED' AND next_send_at<=UTC_TIMESTAMP(3) AND topic=? AND attempts<?
                   AND EXISTS (
                       SELECT 1 FROM credit_ledger l
                        WHERE l.biz_type='ORDER' AND l.biz_id=CAST(e.biz_id AS UNSIGNED) AND l.action='GRANT'
                          AND CAST(l.biz_id AS CHAR)=e.payload->>'$.payload.orderNo'
                          AND CAST(l.ledger_id AS CHAR)=e.payload->>'$.payload.ledgerId'
                          AND CAST(l.delta_available AS CHAR)=e.payload->>'$.payload.credits')
                 ORDER BY next_send_at,event_id LIMIT 32
                """, GRANTED, MAX_ATTEMPTS);
        if (count > 0) LOG.warn("Requeued {} failed credit receipts", count);
    }
}
