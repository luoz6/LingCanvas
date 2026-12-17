package com.lingcanvas.ai.creation;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lingcanvas.ai.creation.api.ApiException;
import com.lingcanvas.ai.outbox.LocalEvents;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import static com.lingcanvas.ai.trade.Trade.*;
import static org.springframework.http.HttpStatus.*;

@Component
class CreationAdmission {
    private static final String PENDING = "('QUEUED','SUBMITTING','RUNNING','DELIVERING','UNKNOWN')";
    record Image(String requestId, byte[] hash, String prompt) {}
    record Parameters(String modelId, long pricingVersion, String prompt, int width, int height) {}

    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final LocalEvents events;
    private final TaskCredits credits;
    private final WanClient wan;
    private final ObjectMapper json;
    private final int taskLimit;
    private final int batchLimit;
    private final int retryAfter;
    private final boolean batchesEnabled;
    private final boolean communityEnabled;
    private final DispatchScope dispatch;

    CreationAdmission(JdbcTemplate db, TransactionTemplate transactions, LocalEvents events, TaskCredits credits,
                      WanClient wan, ObjectMapper json,int taskLimit,int batchLimit,int retryAfter,
                      boolean batchesEnabled,boolean communityEnabled) {
        this(db,transactions,events,credits,wan,json,taskLimit,batchLimit,retryAfter,batchesEnabled,communityEnabled,
                new DispatchScope(db,"PROVIDER"));
    }

    @Autowired
    CreationAdmission(JdbcTemplate db, TransactionTemplate transactions, LocalEvents events, TaskCredits credits,
                      WanClient wan, ObjectMapper json, @Value("${AI_TASK_BACKLOG_LIMIT:18}") int taskLimit,
                      @Value("${AI_BATCH_BACKLOG_LIMIT:3}") int batchLimit,
                      @Value("${AI_ADMISSION_RETRY_SECONDS:5}") int retryAfter,
                      @Value("${AI_BATCH_ENABLED:false}") boolean batchesEnabled,
                      @Value("${AI_COMMUNITY_ENABLED:false}") boolean communityEnabled,DispatchScope dispatch) {
        this.db = db;
        this.tx = new TransactionTemplate(transactions.getTransactionManager());
        this.tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.events = events;
        this.credits = credits;
        this.wan = wan;
        this.json = json;
        if (taskLimit < 1 || batchLimit < 1 || retryAfter < 1) throw new IllegalArgumentException("Invalid admission limits");
        this.taskLimit = taskLimit;
        this.batchLimit = batchLimit;
        this.retryAfter = retryAfter;
        this.batchesEnabled = batchesEnabled;
        this.communityEnabled = communityEnabled;
        this.dispatch=dispatch;
    }

    static void validateRequestId(String requestId) {
        if (requestId == null || !requestId.matches("[a-zA-Z0-9_-][a-zA-Z0-9._-]{0,95}")) {
            throw new ResponseStatusException(BAD_REQUEST, "INVALID_REQUEST_ID");
        }
    }

    <T> T admit(long user, int count, boolean batch, Supplier<Optional<T>> replay, Supplier<T> create) {
        var saved = replay.get();
        if (saved.isPresent()) return saved.get();
        try {
            return tx.execute(status -> {
                // The duplicate-key update acquires the same exclusive row lock as the initial insert.
                db.update("""
                        INSERT INTO creation_admission(user_id) VALUES (?)
                        ON DUPLICATE KEY UPDATE user_id=creation_admission.user_id
                        """, user);
                var existing = replay.get();
                if (existing.isPresent()) return existing.get();
                dispatch.requireAdmission();
                if (batch) {
                    if (!batchesEnabled) throw new ApiException(SERVICE_UNAVAILABLE, "BATCH_DISABLED", "批量提交暂未开放。", null);
                    long current = db.queryForObject("""
                            SELECT COUNT(DISTINCT b.batch_id)
                              FROM creation_task t FORCE INDEX(ix_dispatch_user)
                              JOIN creation_batch_item i ON i.task_id=t.task_id
                              JOIN creation_batch b ON b.batch_id=i.batch_id AND b.user_id=t.user_id
                             WHERE t.user_id=? AND t.status IN
                            """ + PENDING, Long.class, user);
                    if (current >= batchLimit) throw backlog("BATCH_BACKLOG_LIMIT", "未完成批次已达上限。", current, batchLimit);
                }
                long current = db.queryForObject("""
                        SELECT COUNT(*) FROM creation_task FORCE INDEX(ix_dispatch_user) WHERE user_id=? AND status IN
                        """ + PENDING, Long.class, user);
                if (count > taskLimit - current) throw backlog("TASK_BACKLOG_LIMIT", "未完成图片已达上限。", current, taskLimit);
                return create.get();
            });
        } catch (DuplicateKeyException collision) {
            return replay.get().orElseThrow(() -> collision);
        }
    }

    private ApiException backlog(String code, String message, long current, int limit) {
        return new ApiException(TOO_MANY_REQUESTS, code, message, Map.of("current", current, "limit", limit), retryAfter);
    }

    void requireSource(long user, String sourceTaskId) {
        if (sourceTaskId != null && !Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM creation_task WHERE task_id=? AND user_id=?)
                """, Boolean.class, id(sourceTaskId), user))) {
            throw new ResponseStatusException(NOT_FOUND, "TASK_NOT_FOUND");
        }
    }

    void requireCommunitySource(long post, long revision) {
        CommunityInteractions.requireSource(db,communityEnabled,post,revision);
    }

    void enqueue(long user, CreationQuotes.Quote quote, String sourceTaskId, Long sourcePostId, Long sourceRevision,
                 List<String> taskIds, List<Image> images,RoutingPolicy policy,String capabilityVersion) {
        boolean remote = "302".equals(quote.modelId());
        if (remote && !CostBudget.reserveWanTrial(db, wan, images.size())) {
            throw new ResponseStatusException(CONFLICT, "TRIAL_LIMIT");
        }
        credits.freeze(user, Math.multiplyExact(quote.costCredits(), images.size()));
        long arrival = dispatch.arrival(id(quote.modelId()));
        for (int index = 0; index < images.size(); index++) {
            String taskId = taskIds.get(index);
            var image = images.get(index);
            var params = json.valueToTree(new Parameters(quote.modelId(), quote.pricingVersion(), image.prompt(), 768, 768));
            if (remote) ((com.fasterxml.jackson.databind.node.ObjectNode) params).put("workspace", wan.workspace);
            db.update("""
                    INSERT INTO creation_task(task_id,user_id,request_id,payload_hash,model_id,pricing_version,
                                              params,cost_credits,status,dispatch_arrival,source_task_id,source_post_id,source_revision,
                                              routing_policy,capability_version)
                    VALUES (?,?,?,?,?,?,?,?,'QUEUED',?,?,?,?,?,?)
                    """, id(taskId), user, image.requestId(), image.hash(), id(quote.modelId()), quote.pricingVersion(),
                    encode(params), quote.costCredits(),arrival,sourceTaskId==null ? null : id(sourceTaskId),
                    sourcePostId,sourceRevision,policy.name(),capabilityVersion);
            credits.recordFreeze(user, id(taskId), quote.costCredits());
            events.append(READY, taskId, taskId, new TaskReady(taskId), null);
        }
    }

    String encode(Object value) {
        try { return json.writeValueAsString(value); }
        catch (JsonProcessingException e) { throw new IllegalArgumentException("Invalid task parameters", e); }
    }
}
