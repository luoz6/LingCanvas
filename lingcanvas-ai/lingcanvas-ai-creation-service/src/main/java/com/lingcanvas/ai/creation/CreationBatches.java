package com.lingcanvas.ai.creation;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import com.lingcanvas.ai.creation.api.ApiException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import static com.lingcanvas.ai.trade.Trade.*;
import static org.springframework.http.HttpStatus.*;

@Service
class CreationBatches {
    record Assignment(int index, String taskId) {}
    record Accepted(String requestId, String batchId, long totalCredits, List<Assignment> items) {}
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Item(int index, String taskId, String style, String status, long costCredits, String assetId,
                TaskFailure reason, String styleLabel) {}
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Detail(String batchId, Instant createdAt, String status, int total, int succeeded, int failed,
                  int cancelled, int pending, long totalCredits, long frozenCredits, long consumedCredits,
                  long releasedCredits, List<Item> items, String templateId, String templateTitle,
                  String appTitle, String subjectSummary) {}

    @JsonPropertyOrder({"templateId", "templateVersion", "modelId", "fields", "styles", "sourceTaskId", "pricingVersion", "previewHash",
            "routingPolicy", "capabilityVersion"})
    private record RequestSnapshot(String templateId, long templateVersion, String modelId, Map<String, String> fields,
                                   List<String> styles, String sourceTaskId, long pricingVersion, String previewHash,
                                   @JsonInclude(JsonInclude.Include.NON_NULL) String routingPolicy,
                                   @JsonInclude(JsonInclude.Include.NON_NULL) String capabilityVersion) {}

    private final JdbcTemplate db;
    private final CreationAdmission admission;
    private final TemplatePreviews previews;

    CreationBatches(JdbcTemplate db, CreationAdmission admission, TemplatePreviews previews) {
        this.db = db;
        this.admission = admission;
        this.previews = previews;
    }

    Accepted submit(long user, String requestId, BatchController.Input input) {
        CreationAdmission.validateRequestId(requestId);
        var params = input.preview();
        id(params.templateId());
        id(params.modelId());
        if (params.sourceTaskId() != null) id(params.sourceTaskId());
        if (params.templateVersion() == null || params.templateVersion() < 1 || input.pricingVersion() == null
                || input.pricingVersion() < 1 || input.previewHash() == null || !input.previewHash().matches("[a-f0-9]{64}")
                || params.fields() == null || params.styles() == null || params.styles().isEmpty() || params.styles().size() > 6) {
            throw new ApiException(BAD_REQUEST, "INVALID_ARGUMENT", "请使用有效的模板预览和报价。", null);
        }
        Map<String, String> fields = new TreeMap<>();
        params.fields().forEach((key, value) -> fields.put(key, TemplatePreviews.normalizeText(value)));
        var snapshot = new RequestSnapshot(params.templateId(), params.templateVersion(), params.modelId(), fields,
                params.styles(), params.sourceTaskId(), input.pricingVersion(), input.previewHash(),
                params.routingPolicy(),params.capabilityVersion());
        byte[] hash = TaskDispatcher.sha256(admission.encode(snapshot).getBytes(StandardCharsets.UTF_8));
        return admission.admit(user, params.styles().size(), true, () -> find(user, requestId, hash),
                () -> create(user, requestId, input, hash));
    }

    private Accepted create(long user, String requestId, BatchController.Input input, byte[] hash) {
        var params = input.preview();
        var prepared = previews.prepare(user, params, input.pricingVersion());
        var preview = prepared.preview();
        if (!preview.previewHash().equals(input.previewHash())) {
            throw new ApiException(CONFLICT, "PREVIEW_CHANGED", "预览已更新，请核对后重新提交。", null);
        }
        var batchId = newId();
        List<String> taskIds = new ArrayList<>();
        List<CreationAdmission.Image> images = new ArrayList<>();
        List<Assignment> assigned = new ArrayList<>();
        for (var item : preview.items()) {
            String taskId = newId();
            taskIds.add(taskId);
            images.add(new CreationAdmission.Image("batch:" + batchId + ":" + item.index(), hash, item.prompt()));
            assigned.add(new Assignment(item.index(), taskId));
        }
        admission.enqueue(user,prepared.quote(),params.sourceTaskId(),null,null,taskIds,images,
                prepared.policy(),prepared.capabilityVersion());
        db.update("""
                INSERT INTO creation_batch(batch_id,user_id,request_id,payload_hash,template_id,template_version,
                                           model_id,pricing_version,fields_json,item_count,total_credits)
                VALUES (?,?,?,?,?,?,?,?,?,?,?)
                """, id(batchId), user, requestId, hash, id(params.templateId()), params.templateVersion(),
                id(params.modelId()), preview.pricingVersion(), admission.encode(prepared.fields()), taskIds.size(),
                preview.totalCredits());
        for (var item : preview.items()) {
            db.update("INSERT INTO creation_batch_item(batch_id,item_index,task_id,style_key) VALUES (?,?,?,?)",
                    id(batchId), item.index(), id(taskIds.get(item.index())), item.style());
        }
        return new Accepted(requestId, batchId, preview.totalCredits(), List.copyOf(assigned));
    }

    Accepted byRequest(long user, String requestId) {
        CreationAdmission.validateRequestId(requestId);
        return find(user, requestId, null).orElseThrow(CreationBatches::notFound);
    }

    private Optional<Accepted> find(long user, String requestId, byte[] requested) {
        return db.query("""
                SELECT b.batch_id,b.payload_hash,b.total_credits,i.item_index,i.task_id
                  FROM creation_batch b JOIN creation_batch_item i ON i.batch_id=b.batch_id
                 WHERE b.user_id=? AND b.request_id=? ORDER BY i.item_index
                """, result -> {
            if (!result.next()) return Optional.empty();
            if (requested != null && !MessageDigest.isEqual(requested, result.getBytes("payload_hash"))) {
                throw new ResponseStatusException(CONFLICT, "IDEMPOTENCY_CONFLICT");
            }
            String batch = result.getString("batch_id");
            long total = result.getLong("total_credits");
            List<Assignment> items = new ArrayList<>();
            do { items.add(new Assignment(result.getInt("item_index"), result.getString("task_id"))); }
            while (result.next());
            return Optional.of(new Accepted(requestId, batch, total, List.copyOf(items)));
        }, user, requestId);
    }

    Detail detail(long user, String batchId) {
        return db.query("""
                SELECT b.created_at,b.total_credits,b.template_id,b.fields_json,v.title AS template_title,v.app_id,
                       i.item_index,i.task_id,i.style_key,t.status,t.cost_credits,
                       t.failure_code,a.asset_id,s.label AS style_label
                  FROM creation_batch b JOIN creation_batch_item i ON i.batch_id=b.batch_id
                  JOIN creation_task t ON t.task_id=i.task_id AND t.user_id=b.user_id
                  LEFT JOIN creation_template v ON v.template_id=b.template_id AND v.version=b.template_version
                  LEFT JOIN JSON_TABLE(v.styles_json, '$[*]' COLUMNS (
                      style_key VARCHAR(48) PATH '$.key', label VARCHAR(80) PATH '$.label'
                  )) s ON s.style_key=i.style_key
                  LEFT JOIN asset a ON a.task_id=i.task_id AND a.owner_id=b.user_id AND a.image_index=0
                 WHERE b.user_id=? AND b.batch_id=? ORDER BY i.item_index
                """, result -> {
            if (!result.next()) throw notFound();
            Instant createdAt = result.getObject("created_at", LocalDateTime.class).toInstant(ZoneOffset.UTC);
            long totalCredits = result.getLong("total_credits");
            String templateId = result.getString("template_id");
            String templateTitle = result.getString("template_title");
            String appTitle = CreationTitles.appTitle(result.getObject("app_id", Long.class));
            String subjectSummary = CreationTitles.subjectSummary(result.getString("fields_json"));
            var items = new ArrayList<Item>();
            int succeeded = 0, failed = 0, cancelled = 0, queued = 0;
            boolean verifying = false;
            long consumed = 0, released = 0;
            do {
                String status = result.getString("status");
                long cost = result.getLong("cost_credits");
                switch (status) {
                    case "SUCCEEDED" -> { succeeded++; consumed += cost; }
                    case "FAILED" -> { failed++; released += cost; }
                    case "CANCELLED" -> { cancelled++; released += cost; }
                    case "QUEUED" -> queued++;
                    case "UNKNOWN" -> verifying = true;
                    default -> { }
                }
                items.add(new Item(result.getInt("item_index"), result.getString("task_id"),
                        result.getString("style_key"), status, cost, result.getString("asset_id"),
                        TaskFailure.forTask(status, result.getString("failure_code")), result.getString("style_label")));
            } while (result.next());
            int total = items.size();
            int pending = total - succeeded - failed - cancelled;
            String status = status(total, queued, verifying, pending, succeeded, cancelled);
            return new Detail(batchId, createdAt, status, total, succeeded, failed, cancelled, pending,
                    totalCredits, totalCredits - consumed - released, consumed, released, List.copyOf(items),
                    templateId, templateTitle, appTitle, subjectSummary);
        }, user, id(batchId));
    }

    static String status(int total, int queued, boolean verifying, int pending, int succeeded, int cancelled) {
        if (queued == total) return "QUEUED";
        if (verifying) return "VERIFYING";
        if (pending > 0) return "RUNNING";
        if (succeeded == total) return "SUCCEEDED";
        if (cancelled == total) return "CANCELLED";
        return succeeded > 0 ? "PARTIAL" : "FAILED";
    }

    private static ApiException notFound() {
        return new ApiException(NOT_FOUND, "BATCH_NOT_FOUND", "未找到该批次。", null);
    }
}
