package com.lingcanvas.ai.campaign;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import static com.lingcanvas.ai.trade.Trade.*;

/**
 * Stage B05 durable quarantine and controlled manual replay manager for campaign confirmation exceptions.
 * Enforces Section 4.4 invariants:
 * - Only events verified against outbox_event + campaign_intent use identity_key='event:<eventId>'.
 * - Unverified/malformed messages use identity_key='message:<msgId>:<sha256>' so they can never block valid events.
 * - OPEN != ISOLATED: only reliably persisted ISOLATED records (with non-empty owner + audit_ref) permit quarantine ACK.
 * - Duplicate registrations merge occurrences without losing isolation metadata.
 */
@Component
class CampaignConfirmationExceptions {
    private static final Logger LOG = LoggerFactory.getLogger(CampaignConfirmationExceptions.class);

    static final int MAX_TEMP_REPLAY_FAILURES = 3;

    enum ReplayTempOutcome { NOT_REPLAY_PENDING, RETRYING, ISOLATED }

    record QuarantineResult(boolean persisted, String status, String identityKey, boolean verifiedEvent) {
        boolean canAck() {
            return persisted && "ISOLATED".equals(status);
        }
    }

    private final JdbcTemplate db;
    private final TransactionTemplate isolatedTx;
    private final ObjectMapper json;
    private final MeterRegistry meters;
    private final String defaultOwner;

    @Autowired
    CampaignConfirmationExceptions(JdbcTemplate db, TransactionTemplate tx, ObjectMapper json,
                                   ObjectProvider<MeterRegistry> meters,
                                   @Value("${ai.campaign.confirm.quarantine-owner:campaign-ops-quarantine}") String defaultOwner) {
        this(db, tx, json, meters == null ? null : meters.getIfAvailable(), defaultOwner);
    }

    CampaignConfirmationExceptions(JdbcTemplate db, TransactionTemplate tx, ObjectMapper json,
                                   MeterRegistry meters, String defaultOwner) {
        this.db = db;
        this.isolatedTx = new TransactionTemplate(tx.getTransactionManager());
        this.isolatedTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.isolatedTx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.isolatedTx.setTimeout(5);
        this.json = json;
        this.meters = meters;
        this.defaultOwner = defaultOwner == null ? "" : defaultOwner.trim();
    }

    /**
     * Persists a quarantine record in an independent REQUIRES_NEW transaction after business rollback.
     * Returns QuarantineResult where canAck() is true ONLY when status='ISOLATED' was durably committed.
     */
    QuarantineResult recordAndIsolate(String consumerGroup, String candidateEventId, String messageId, byte[] rawBody,
                                      Long campaignId, Long purchaseNo, Long reservationId, Long epoch,
                                      String errorCode, String detailSummary, boolean allowAutoIsolate) {
        String safeError = truncate(errorCode == null || errorCode.isBlank() ? "CONFIRMATION_ANOMALY" : errorCode, 64);
        String safeDetail = truncate(detailSummary, 500);
        String safeMessageId = truncate(messageId == null || messageId.isBlank() ? "unknown" : messageId, 64);
        String sha = sha256(rawBody);
        try {
            return isolatedTx.execute(status -> {
                boolean verified = isVerifiedEvent(candidateEventId, campaignId, purchaseNo, reservationId, epoch);
                String identityKey = verified
                        ? "event:" + candidateEventId
                        : truncate("message:" + safeMessageId + ":" + sha, 160);
                String verifiedEventId = verified ? candidateEventId : null;
                boolean isolate = allowAutoIsolate && !defaultOwner.isEmpty();
                String targetStatus = isolate ? "ISOLATED" : "OPEN";
                String owner = isolate ? defaultOwner : null;
                String auditRef = isolate ? "auto:" + UUID.randomUUID() : null;

                db.update("""
                        INSERT INTO campaign_confirmation_exception(
                            exception_id, consumer_group, identity_key, verified_event_id, message_id, payload_sha256,
                            campaign_id, purchase_no, reservation_id, epoch, error_code, detail_summary,
                            status, owner, audit_ref, occurrences, first_seen_at, last_seen_at
                        ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,1,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                        ON DUPLICATE KEY UPDATE
                            occurrences = occurrences + 1,
                            last_seen_at = UTC_TIMESTAMP(3),
                            error_code = VALUES(error_code),
                            detail_summary = VALUES(detail_summary),
                            last_replay_error = IF(status = 'REPLAY_PENDING', VALUES(error_code), last_replay_error),
                            last_operated_at = IF(status = 'REPLAY_PENDING', UTC_TIMESTAMP(3), last_operated_at),
                            disposition = IF(status = 'REPLAY_PENDING', 'REPLAY_DETERMINISTIC_FAILURE', disposition),
                            replay_temp_failures = IF(status = 'REPLAY_PENDING', 0, replay_temp_failures),
                            status = IF(status = 'REPLAY_PENDING', 'ISOLATED',
                                        IF(status = 'OPEN' AND VALUES(status) = 'ISOLATED', 'ISOLATED', status)),
                            owner = COALESCE(owner, VALUES(owner)),
                            audit_ref = COALESCE(audit_ref, VALUES(audit_ref))
                        """,
                        id(newId()), consumerGroup, identityKey, verifiedEventId, safeMessageId, sha,
                        verified ? campaignId : null, verified ? purchaseNo : null,
                        verified ? reservationId : null, verified ? epoch : null,
                        safeError, safeDetail, targetStatus, owner, auditRef);

                String committedStatus = db.queryForObject("""
                        SELECT status FROM campaign_confirmation_exception
                         WHERE consumer_group=? AND identity_key=?
                        """, String.class, consumerGroup, identityKey);
                count("recorded", committedStatus == null ? "unknown" : committedStatus.toLowerCase());
                LOG.error("Quarantined confirmation exception group={} identity={} verified={} status={} error={} campaign={} purchase={} reservation={}",
                        consumerGroup, identityKey, verified, committedStatus, safeError,
                        verified ? campaignId : null, verified ? purchaseNo : null, verified ? reservationId : null);
                return new QuarantineResult(true, committedStatus, identityKey, verified);
            });
        } catch (RuntimeException failure) {
            count("persist_failed", "error");
            LOG.error("Failed to persist confirmation quarantine record group={} message={} error={}",
                    consumerGroup, safeMessageId, safeError, failure);
            return new QuarantineResult(false, "PERSIST_FAILED", null, false);
        }
    }

    /**
     * Batch-checks active quarantine states (ISOLATED / REPLAY_PENDING) for verified event IDs in ONE query.
     * Normal batches reuse this single query with zero per-item SQL.
     */
    Map<String, String> findActiveEventStatuses(String consumerGroup, Collection<String> eventIds) {
        if (eventIds == null || eventIds.isEmpty()) return Map.of();
        var keys = eventIds.stream().distinct().map(id -> "event:" + id).toList();
        String placeholders = String.join(",", Collections.nCopies(keys.size(), "?"));
        var args = new ArrayList<Object>(keys.size() + 1);
        args.add(consumerGroup);
        args.addAll(keys);
        var map = new HashMap<String, String>();
        db.query("""
                SELECT verified_event_id, status FROM campaign_confirmation_exception
                 WHERE consumer_group=? AND status IN ('ISOLATED','REPLAY_PENDING')
                   AND identity_key IN (""" + placeholders + ")",
                rs -> {
                    String ev = rs.getString(1);
                    if (ev != null) map.put(ev, rs.getString(2));
                }, args.toArray());
        return map;
    }

    /**
     * Single-event lookup used by CampaignQueueMaintenance.replayConfirmation before re-queuing outbox to PENDING.
     * Returns null if not actively quarantined/replaying, or 'ISOLATED' / 'REPLAY_PENDING'.
     */
    String activeEventStatus(String consumerGroup, String eventId) {
        if (eventId == null || eventId.isBlank()) return null;
        var rows = db.queryForList("""
                SELECT status FROM campaign_confirmation_exception
                 WHERE consumer_group=? AND identity_key=? AND status IN ('ISOLATED','REPLAY_PENDING')
                """, String.class, consumerGroup, "event:" + eventId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /**
     * Joins the caller's active business transaction to transition any REPLAY_PENDING exceptions to RESOLVED.
     */
    void markResolvedIfReplayPending(String consumerGroup, Collection<String> eventIds) {
        if (eventIds == null || eventIds.isEmpty()) return;
        var keys = eventIds.stream().distinct().map(id -> "event:" + id).toList();
        String placeholders = String.join(",", Collections.nCopies(keys.size(), "?"));
        var args = new ArrayList<Object>(keys.size() + 1);
        args.add(consumerGroup);
        args.addAll(keys);
        int resolved = db.update("""
                UPDATE campaign_confirmation_exception
                   SET status='RESOLVED',
                       disposition='REPLAY_SUCCEEDED',
                       last_replay_error=NULL,
                       last_operated_at=UTC_TIMESTAMP(3),
                       handled_at=UTC_TIMESTAMP(3)
                 WHERE consumer_group=? AND status='REPLAY_PENDING' AND identity_key IN (""" + placeholders + ")",
                args.toArray());
        if (resolved > 0) count("resolved", "resolved");
    }

    /**
     * Joins the caller's active transaction to record business-deadline expiration disposition for exceptions
     * (OPEN / ISOLATED / REPLAY_PENDING -> EXPIRED) so expired manual replays never hang in REPLAY_PENDING.
     */
    int markExpiredByEvents(String consumerGroup, Collection<String> eventIds, String disposition, String errorCode) {
        if (eventIds == null || eventIds.isEmpty()) return 0;
        var keys = eventIds.stream().distinct().map(id -> "event:" + id).toList();
        String placeholders = String.join(",", Collections.nCopies(keys.size(), "?"));
        var args = new ArrayList<Object>(keys.size() + 3);
        args.add(truncate(disposition, 64));
        args.add(truncate(errorCode, 128));
        args.add(consumerGroup);
        args.addAll(keys);
        int expired = db.update("""
                UPDATE campaign_confirmation_exception
                   SET status='EXPIRED',
                       disposition=?,
                       last_replay_error=?,
                       last_operated_at=UTC_TIMESTAMP(3),
                       handled_at=COALESCE(handled_at, UTC_TIMESTAMP(3))
                 WHERE consumer_group=? AND status IN ('OPEN','ISOLATED','REPLAY_PENDING')
                   AND identity_key IN (""" + placeholders + ")",
                args.toArray());
        if (expired > 0) count("expired", "expired");
        return expired;
    }

    /**
     * Joins the caller's active transaction when maintenance expires a queued intent past confirm_by.
     */
    int markExpiredByReservation(String consumerGroup, long reservationId, String disposition, String errorCode) {
        int expired = db.update("""
                UPDATE campaign_confirmation_exception
                   SET status='EXPIRED',
                       disposition=?,
                       last_replay_error=?,
                       last_operated_at=UTC_TIMESTAMP(3),
                       handled_at=COALESCE(handled_at, UTC_TIMESTAMP(3))
                 WHERE consumer_group=? AND reservation_id=? AND status IN ('OPEN','ISOLATED','REPLAY_PENDING')
                """, truncate(disposition, 64), truncate(errorCode, 128), consumerGroup, reservationId);
        if (expired > 0) count("expired", "expired");
        return expired;
    }

    /**
     * Records a bounded temporary failure during manual replay (REPLAY_PENDING).
     * Allows up to MAX_TEMP_REPLAY_FAILURES retries before transitioning REPLAY_PENDING -> ISOLATED so the record
     * can never remain stuck in REPLAY_PENDING indefinitely.
     */
    ReplayTempOutcome recordReplayTemporaryFailure(String consumerGroup, String eventId,
                                                   String errorCode, String detailSummary) {
        if (eventId == null || eventId.isBlank()) return ReplayTempOutcome.NOT_REPLAY_PENDING;
        String safeError = truncate(errorCode == null || errorCode.isBlank() ? "TEMP_FAILURE" : errorCode, 128);
        String safeDetail = truncate(detailSummary, 500);
        try {
            return isolatedTx.execute(status -> {
                String identityKey = "event:" + eventId;
                var rows = db.queryForList("""
                        SELECT status, replay_temp_failures
                          FROM campaign_confirmation_exception
                         WHERE consumer_group=? AND identity_key=? FOR UPDATE
                        """, consumerGroup, identityKey);
                if (rows.size() != 1 || !"REPLAY_PENDING".equals(rows.get(0).get("status"))) {
                    return ReplayTempOutcome.NOT_REPLAY_PENDING;
                }
                int currentTemp = ((Number) rows.get(0).get("replay_temp_failures")).intValue();
                int nextTemp = currentTemp + 1;
                boolean exhausted = nextTemp >= MAX_TEMP_REPLAY_FAILURES;
                if (exhausted) {
                    db.update("""
                            UPDATE campaign_confirmation_exception
                               SET status='ISOLATED',
                                   replay_temp_failures=?,
                                   last_replay_error=?,
                                   detail_summary=COALESCE(?, detail_summary),
                                   disposition='REPLAY_TEMP_RETRY_EXHAUSTED',
                                   last_operated_at=UTC_TIMESTAMP(3),
                                   last_seen_at=UTC_TIMESTAMP(3)
                             WHERE consumer_group=? AND identity_key=? AND status='REPLAY_PENDING'
                            """, nextTemp, safeError, safeDetail, consumerGroup, identityKey);
                    count("replay_temp_exhausted", "isolated");
                    LOG.warn("Manual replay temporary retries exhausted; re-isolated group={} event={} attempts={} error={}",
                            consumerGroup, eventId, nextTemp, safeError);
                    return ReplayTempOutcome.ISOLATED;
                }
                db.update("""
                        UPDATE campaign_confirmation_exception
                           SET replay_temp_failures=?,
                               last_replay_error=?,
                               detail_summary=COALESCE(?, detail_summary),
                               disposition='REPLAY_TEMP_RETRYING',
                               last_operated_at=UTC_TIMESTAMP(3),
                               last_seen_at=UTC_TIMESTAMP(3)
                         WHERE consumer_group=? AND identity_key=? AND status='REPLAY_PENDING'
                        """, nextTemp, safeError, safeDetail, consumerGroup, identityKey);
                count("replay_temp_retry", "replay_pending");
                return ReplayTempOutcome.RETRYING;
            });
        } catch (RuntimeException unavailable) {
            LOG.warn("Could not record temporary replay failure group={} event={} type={}",
                    consumerGroup, eventId, unavailable.getClass().getSimpleName());
            return ReplayTempOutcome.RETRYING;
        }
    }

    /**
     * Controlled manual replay for an ISOLATED verified confirmation event.
     * Mirrors Replay-Outbox.ps1 -FromQuarantine semantics: verifies original outbox, unconsumed status,
     * QUEUED unexpired intent & matching epoch, transitions ISOLATED -> REPLAY_PENDING, and requeues outbox PENDING.
     */
    boolean prepareManualReplay(String consumerGroup, String eventId, String operator, String auditRef) {
        if (operator == null || operator.isBlank() || auditRef == null || auditRef.isBlank()) {
            throw new IllegalArgumentException("Manual replay requires non-blank operator and auditRef");
        }
        String safeOperator = truncate(operator, 96);
        String safeAuditRef = truncate(auditRef, 128);
        return Boolean.TRUE.equals(isolatedTx.execute(status -> {
            String identityKey = "event:" + eventId;
            var excRows = db.queryForList("""
                    SELECT status, purchase_no, reservation_id, campaign_id, epoch
                      FROM campaign_confirmation_exception
                     WHERE consumer_group=? AND identity_key=? FOR UPDATE
                    """, consumerGroup, identityKey);
            if (excRows.size() != 1) return false;
            var exc = excRows.get(0);
            if (!"ISOLATED".equals(exc.get("status"))) return false;
            Long purchaseNo = exc.get("purchase_no") == null ? null : ((Number) exc.get("purchase_no")).longValue();
            Long reservationId = exc.get("reservation_id") == null ? null : ((Number) exc.get("reservation_id")).longValue();
            Long campaignId = exc.get("campaign_id") == null ? null : ((Number) exc.get("campaign_id")).longValue();
            Long epoch = exc.get("epoch") == null ? null : ((Number) exc.get("epoch")).longValue();
            if (purchaseNo == null || reservationId == null || campaignId == null || epoch == null) return false;

            if (Boolean.TRUE.equals(db.queryForObject("""
                    SELECT EXISTS(SELECT 1 FROM consumed_event WHERE consumer_group=? AND event_id=?)
                    """, Boolean.class, consumerGroup, eventId))) {
                return false;
            }
            var intents = db.queryForList("""
                    SELECT state, confirm_by > UTC_TIMESTAMP(3) AS valid_window
                      FROM campaign_intent
                     WHERE reservation_id=? AND purchase_no=? AND campaign_id=? AND epoch=? FOR UPDATE
                    """, reservationId, purchaseNo, campaignId, epoch);
            if (intents.size() != 1) return false;
            var intent = intents.get(0);
            if (!"QUEUED".equals(intent.get("state")) || !Boolean.TRUE.equals(asBoolean(intent.get("valid_window")))) {
                return false;
            }

            int outboxChanged = db.update("""
                    UPDATE outbox_event
                       SET state='PENDING', owner=NULL, lease_until=NULL, next_send_at=UTC_TIMESTAMP(3)
                     WHERE event_id=? AND topic=? AND biz_id=?
                       AND state IN ('SENT','FAILED') AND attempts<10
                       AND COALESCE(last_error,'') NOT IN ('DEADLINE_EXPIRED','DEADLINE_MISSING','MISSING_BUSINESS','INVALID_PAYLOAD','INVALID_BUSINESS_ID')
                    """, eventId, CAMPAIGN_CONFIRM, Long.toString(purchaseNo));
            if (outboxChanged != 1) return false;

            int excChanged = db.update("""
                    UPDATE campaign_confirmation_exception
                       SET status='REPLAY_PENDING',
                           owner=?,
                           audit_ref=?,
                           replay_attempts=replay_attempts+1,
                           replay_temp_failures=0,
                           last_replay_error=NULL,
                           last_operator=?,
                           last_operated_at=UTC_TIMESTAMP(3),
                           disposition=NULL,
                           last_seen_at=UTC_TIMESTAMP(3)
                     WHERE consumer_group=? AND identity_key=? AND status='ISOLATED'
                    """, safeOperator, safeAuditRef, safeOperator, consumerGroup, identityKey);
            if (excChanged != 1) throw new IllegalStateException("Quarantine state changed concurrently");
            count("manual_replay", "replay_pending");
            return true;
        }));
    }

    private boolean isVerifiedEvent(String eventId, Long campaignId, Long purchaseNo, Long reservationId, Long epoch) {
        if (eventId == null || campaignId == null || purchaseNo == null || reservationId == null || epoch == null) {
            return false;
        }
        try {
            if (!eventId.equals(UUID.fromString(eventId).toString())) return false;
        } catch (IllegalArgumentException invalid) {
            return false;
        }
        var outboxRows = db.queryForList("""
                SELECT payload FROM outbox_event
                 WHERE event_id=? AND topic=? AND biz_id=?
                """, String.class, eventId, CAMPAIGN_CONFIRM, Long.toString(purchaseNo));
        if (outboxRows.size() != 1) return false;
        try {
            var envelope = json.readTree(outboxRows.get(0));
            var version = envelope.path("schemaVersion");
            if (!version.isIntegralNumber() || version.intValue() != 1) return false;
            if (!eventId.equals(envelope.path("eventId").textValue())) return false;
            if (!Long.toString(purchaseNo).equals(envelope.path("bizId").textValue())) return false;
            var expected = new CampaignConfirm(
                    Long.toString(purchaseNo), Long.toString(reservationId),
                    Long.toString(campaignId), Long.toString(epoch));
            if (!expected.equals(json.treeToValue(envelope.path("payload"), CampaignConfirm.class))) return false;
        } catch (JsonProcessingException | IllegalArgumentException invalid) {
            return false;
        }
        return Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(
                    SELECT 1 FROM campaign_intent
                     WHERE reservation_id=? AND purchase_no=? AND campaign_id=? AND epoch=?
                )
                """, Boolean.class, reservationId, purchaseNo, campaignId, epoch));
    }

    private static Boolean asBoolean(Object value) {
        if (value instanceof Boolean b) return b;
        if (value instanceof Number n) return n.intValue() != 0;
        return Boolean.FALSE;
    }

    private void count(String action, String outcome) {
        if (meters != null) {
            meters.counter("ai.campaign.confirm.quarantine", "action", action, "outcome", outcome).increment();
        }
    }

    private static String sha256(byte[] bytes) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            byte[] input = bytes == null ? new byte[0] : bytes;
            return HexFormat.of().formatHex(digest.digest(input));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static String truncate(String s, int max) {
        if (s == null) return null;
        String clean = s.replace('\r', ' ').replace('\n', ' ').trim();
        return clean.length() <= max ? clean : clean.substring(0, max);
    }

    static byte[] safeUtf8(String text) {
        return text == null ? new byte[0] : text.getBytes(StandardCharsets.UTF_8);
    }
}
