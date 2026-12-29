package com.lingcanvas.ai.creation;

import com.lingcanvas.ai.trade.TradeMessages;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import org.apache.rocketmq.client.apis.ClientException;
import org.apache.rocketmq.client.apis.consumer.PushConsumer;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;

import static com.lingcanvas.ai.trade.Trade.*;

@RestController
class CreditAccount {
    private final JdbcTemplate db;
    private final TradeMessages messages;
    private final GrantReceipts receipts;
    private final TransactionTemplate tx;
    private final MeterRegistry meters;

    CreditAccount(JdbcTemplate db, TradeMessages messages, GrantReceipts receipts) {
        this(db, messages, receipts, null, (MeterRegistry) null);
    }

    CreditAccount(JdbcTemplate db, TradeMessages messages, GrantReceipts receipts, TransactionTemplate tx) {
        this(db, messages, receipts, tx, (MeterRegistry) null);
    }

    @Autowired
    CreditAccount(JdbcTemplate db, TradeMessages messages, GrantReceipts receipts, TransactionTemplate tx,
                  ObjectProvider<MeterRegistry> meters) {
        this(db, messages, receipts, tx, meters == null ? null : meters.getIfAvailable());
    }

    CreditAccount(JdbcTemplate db, TradeMessages messages, GrantReceipts receipts, TransactionTemplate tx,
                  MeterRegistry meters) {
        this.db = db;
        this.messages = messages;
        this.receipts = receipts;
        this.tx = tx;
        this.meters = meters;
    }

    record WelcomeGrant(String userId, long credits) {}
    record WelcomeResult(boolean granted, long credits) {}

    @PostMapping("/internal/credits/welcome")
    WelcomeResult grantWelcome(@RequestBody WelcomeGrant input) {
        long user = id(input.userId());
        if (input.credits() <= 0 || input.credits() > 500) throw new IllegalArgumentException("Invalid welcome credits");
        Boolean awarded = tx.execute(status -> {
            db.update("INSERT INTO credit_account(user_id) VALUES (?) ON DUPLICATE KEY UPDATE user_id=user_id", user);
            try {
                db.update("""
                        INSERT INTO credit_ledger(ledger_id,user_id,biz_type,biz_id,action,delta_available,delta_frozen,delta_consumed)
                        VALUES (?,?,'WELCOME',?,'GRANT',?,0,0)
                        """, id(newId()), user, user, input.credits());
            } catch (DuplicateKeyException alreadyGranted) {
                return false;
            }
            int changed = db.update("""
                    UPDATE credit_account SET available=available+?,granted=granted+? WHERE user_id=?
                    """, input.credits(), input.credits(), user);
            if (changed != 1) throw new IllegalStateException("Welcome account update failed");
            InboxNotice.insert(db, user, InboxNotice.Kind.CREDIT_GRANTED, "welcome-" + user, user);
            return true;
        });
        return new WelcomeResult(Boolean.TRUE.equals(awarded), input.credits());
    }

    record Balance(long available, long frozen, long granted, long consumed) {}

    @GetMapping("/internal/grants/{orderNo}")
    ResponseEntity<GrantEvidence> evidence(@PathVariable("orderNo") String orderNo) {
        return db.query("""
                SELECT user_id,ledger_id,delta_available FROM credit_ledger
                 WHERE biz_type='ORDER' AND biz_id=? AND action='GRANT'
                """, (r,i) -> new GrantEvidence(orderNo,r.getString(1),r.getString(2),r.getLong(3)),
                id(orderNo)).stream().findFirst().map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.noContent().build());
    }
    record Entry(String ledgerId, String bizType, String bizId, String action, long deltaAvailable,
                 long deltaFrozen, long deltaConsumed, Instant createdAt) {}

    @GetMapping("/api/credits")
    Balance balance(@RequestHeader(USER) long user) {
        return db.query("SELECT available,frozen,granted,consumed FROM credit_account WHERE user_id=?",
                (r, i) -> new Balance(r.getLong(1), r.getLong(2), r.getLong(3), r.getLong(4)),
                user).stream().findFirst().orElse(new Balance(0,0,0,0));
    }

    @GetMapping("/api/credits/ledger")
    List<Entry> ledger(@RequestHeader(USER) long user) {
        return db.query("""
                SELECT ledger_id,biz_type,biz_id,action,delta_available,delta_frozen,delta_consumed,created_at
                FROM credit_ledger WHERE user_id=? ORDER BY created_at DESC,ledger_id DESC LIMIT 50
                """, (r, i) -> new Entry(r.getString(1), r.getString(2), r.getString(3), r.getString(4),
                r.getLong(5), r.getLong(6), r.getLong(7), r.getObject(8, LocalDateTime.class).toInstant(ZoneOffset.UTC)), user);
    }

    @Bean(destroyMethod = "close")
    PushConsumer grants() throws ClientException {
        return messages.listen("creation-grant", PAID, Paid.class, this::grant);
    }

    void grant(Paid paid, String trace) {
        var sample = meters == null ? null : Timer.start(meters);
        String stage = "grant";
        String outcome = "error";
        try {
            long user = id(paid.userId());
            long order = id(paid.orderNo());
            if (paid.credits() <= 0) throw new IllegalArgumentException();
            if (paid.reservationId() != null) {
                id(paid.reservationId());
                id(paid.purchaseNo());
            }
            // The account row serializes concurrent first grants for this user.
            db.update("INSERT INTO credit_account(user_id) VALUES (?) ON DUPLICATE KEY UPDATE user_id=user_id", user);
            // Let uk_action arbitrate. Locking a missing key first can deadlock unrelated inserts.
            String ledgerId = newId();
            try {
                db.update("""
                        INSERT INTO credit_ledger(ledger_id,user_id,biz_type,biz_id,action,delta_available,delta_frozen,delta_consumed)
                        VALUES (?,?,'ORDER',?,'GRANT',?,0,0)
                        """, id(ledgerId), user, order, paid.credits());
            } catch (DuplicateKeyException duplicate) {
                stage = "grant_duplicate";
                String original = db.query("""
                        SELECT user_id,delta_available,ledger_id FROM credit_ledger
                        WHERE biz_type='ORDER' AND biz_id=? AND action='GRANT' FOR UPDATE
                        """, (r, i) -> {
                    if (r.getLong(1) != user || r.getLong(2) != paid.credits()) {
                        throw new IllegalStateException("Conflicting credit grant");
                    }
                    return r.getString(3);
                }, order).stream().findFirst().orElseThrow(() -> duplicate);
                receipts.repair(new Granted(paid.orderNo(), original, paid.credits()), trace);
                outcome = "ok";
                return;
            }
            int changed = db.update("""
                    UPDATE credit_account SET available=available+?,granted=granted+? WHERE user_id=?
                    """, paid.credits(), paid.credits(), user);
            if (changed != 1) throw new IllegalStateException("Account update failed");
            InboxNotice.insert(db,user,InboxNotice.Kind.CREDIT_GRANTED,paid.orderNo(),order);
            messages.events().append(GRANTED, paid.orderNo(), trace,
                    new Granted(paid.orderNo(), ledgerId, paid.credits()), null);
            outcome = "ok";
        } finally {
            if (sample != null) sample.stop(meters.timer("ai.creation.stage", "stage", stage, "outcome", outcome));
        }
    }
}
