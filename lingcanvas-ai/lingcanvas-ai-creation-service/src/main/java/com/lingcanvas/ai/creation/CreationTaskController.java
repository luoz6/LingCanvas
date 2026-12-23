package com.lingcanvas.ai.creation;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import java.io.IOException;
import com.lingcanvas.ai.creation.CreationQuotes.Quote;
import com.lingcanvas.ai.creation.api.ApiException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import static com.lingcanvas.ai.trade.Trade.*;
import static org.springframework.http.HttpStatus.*;

@RestController
class CreationTaskController {
    record TaskInput(@JsonDeserialize(using = StrictText.class) String modelId, long pricingVersion,
                     @JsonDeserialize(using = StrictText.class) String prompt, Integer width, Integer height,
                     @JsonDeserialize(using = StrictText.class) @JsonInclude(JsonInclude.Include.NON_NULL) String sourceTaskId,
                     @JsonDeserialize(using = StrictText.class) @JsonInclude(JsonInclude.Include.NON_NULL) String sourcePostId,
                     @JsonInclude(JsonInclude.Include.NON_NULL) Long sourceRevision,
                     @JsonDeserialize(using = StrictText.class) @JsonInclude(JsonInclude.Include.NON_NULL) String routingPolicy,
                     @JsonDeserialize(using = StrictText.class) @JsonInclude(JsonInclude.Include.NON_NULL) String capabilityVersion) {
        TaskInput(String modelId, long pricingVersion, String prompt, Integer width, Integer height) {
            this(modelId, pricingVersion, prompt, width, height, null);
        }
        TaskInput(String modelId, long pricingVersion, String prompt, Integer width, Integer height, String sourceTaskId) {
            this(modelId, pricingVersion, prompt, width, height, sourceTaskId, null, null);
        }
        TaskInput(String modelId,long pricingVersion,String prompt,Integer width,Integer height,
                  String sourceTaskId,String sourcePostId,Long sourceRevision) {
            this(modelId,pricingVersion,prompt,width,height,sourceTaskId,sourcePostId,sourceRevision,null,null);
        }
    }
    static final class StrictText extends JsonDeserializer<String> {
        @Override public String deserialize(JsonParser parser, DeserializationContext context) throws IOException {
            if (!parser.hasToken(JsonToken.VALUE_STRING)) {
                return context.reportInputMismatch(String.class, "Expected a JSON string");
            }
            return parser.getText();
        }
    }
    record Accepted(String requestId, String taskId, String status, long costCredits) {}
    record Asset(String assetId, int imageIndex, String mediaType) {}
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record TaskView(String taskId, String status, long costCredits, Instant createdAt, List<Asset> assets,
                    String batchId, String style, String styleLabel, TaskFailure reason,
                    String templateId, String templateTitle, String appTitle, String subjectSummary) {}
    private record Saved(String taskId, byte[] hash, long credits, String status) {
        Accepted replay(String requestId, byte[] requested) {
            if (!MessageDigest.isEqual(hash, requested))
                throw new ResponseStatusException(CONFLICT, "IDEMPOTENCY_CONFLICT");
            return new Accepted(requestId, taskId, status, credits);
        }
    }
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final TaskCredits credits;
    private final CreationQuotes quotes;
    private final CreationAdmission admission;
    private static final class PriceChanged extends ResponseStatusException {
        private final Quote quote;
        PriceChanged(Quote quote) {
            super(CONFLICT, "PRICE_CHANGED");
            this.quote = quote;
        }
    }

    @ExceptionHandler(PriceChanged.class)
    ResponseEntity<?> priceChanged(PriceChanged error) {
        return ResponseEntity.status(CONFLICT).body(java.util.Map.of("code", "PRICE_CHANGED", "quote", error.quote));
    }

    @ExceptionHandler(ApiException.class)
    ResponseEntity<?> admissionError(ApiException error) {
        var response = ResponseEntity.status(error.status());
        if (error.status() == TOO_MANY_REQUESTS) response.header(HttpHeaders.RETRY_AFTER,Long.toString(error.retryAfterSeconds()));
        return response.body(error.details() == null ? Map.of("code",error.code()) : Map.of("code",error.code(),"details",error.details()));
    }

    CreationTaskController(JdbcTemplate db, TransactionTemplate tx, TaskCredits credits, CreationQuotes quotes,
                           CreationAdmission admission) {
        this.quotes = quotes;
        this.credits = credits;
        this.db = db;
        this.tx = tx;
        this.admission = admission;
    }

    @GetMapping("/api/models/{modelId}/quote")
    Quote quote(@RequestHeader(USER) long user, @PathVariable("modelId") String modelId) {
        return quotes.required(user, modelId, false);
    }

    @PostMapping("/api/tasks")
    @ResponseStatus(HttpStatus.ACCEPTED)
    Accepted submit(@RequestHeader(USER) long user, @RequestHeader("Idempotency-Key") String requestId,
                    @RequestBody TaskInput input) {
        CreationAdmission.validateRequestId(requestId);
        if (input.pricingVersion() <= 0 || input.prompt() == null || input.prompt().isBlank() || input.prompt().length() > 2000
                || (input.width() != null && input.width() != 768)
                || (input.height() != null && input.height() != 768)
                || (input.sourcePostId() == null) != (input.sourceRevision() == null)
                || input.sourceRevision() != null && (input.sourceRevision() < 0 || input.sourceTaskId() != null))
            throw new ResponseStatusException(BAD_REQUEST, "INVALID_TASK_INPUT");
        id(input.modelId());
        Long sourcePost = input.sourcePostId() == null ? null : id(input.sourcePostId());
        var selection=RoutingSelection.parse(input.routingPolicy(),input.capabilityVersion());
        var normalized = new TaskInput(input.modelId(), input.pricingVersion(), input.prompt().strip(), 768, 768,
                input.sourceTaskId(), sourcePost == null ? null : sourcePost.toString(), input.sourceRevision(),
                input.routingPolicy(),input.capabilityVersion());
        byte[] hash = TaskDispatcher.sha256(admission.encode(normalized).getBytes(StandardCharsets.UTF_8));
        return admission.admit(user, 1, false,
                () -> find(user, requestId).map(saved -> saved.replay(requestId, hash)), () -> {
                var access=quotes.requiredAccess(user,input.modelId(),true);
                var current=access.quote();
                if (input.pricingVersion() != current.pricingVersion())
                    throw new PriceChanged(current);
                selection.validate(access.capabilities());
                if (normalized.prompt().length()>access.capabilities().maxPromptLength())
                    throw new ResponseStatusException(BAD_REQUEST, "PROMPT_TOO_LONG");
                admission.requireSource(user, input.sourceTaskId());
                if (sourcePost != null) admission.requireCommunitySource(sourcePost,input.sourceRevision());
                String taskId = newId();
                var image = new CreationAdmission.Image(requestId, hash, normalized.prompt());
                admission.enqueue(user,current,input.sourceTaskId(),sourcePost,input.sourceRevision(),List.of(taskId),List.of(image),
                        selection.policy(),access.capabilities().capabilityVersion());
                return new Accepted(requestId, taskId, "QUEUED", current.costCredits());
        });
    }

    @GetMapping("/api/tasks/{taskId}")
    TaskView task(@RequestHeader(USER) long user, @PathVariable("taskId") String taskId) {
        return views(user, id(taskId)).stream().findFirst()
                .orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "TASK_NOT_FOUND"));
    }

    @GetMapping("/api/tasks")
    List<TaskView> history(@RequestHeader(USER) long user) {
        return views(user, null);
    }

    private List<TaskView> views(long user, Long task) {
        // The local model delivers one image per task. Single join avoids per-card detail lookups.
        return db.query("""
                SELECT t.task_id,t.status,t.cost_credits,t.created_at,t.failure_code,a.asset_id,
                       i.batch_id,i.style_key,s.label AS style_label,
                       b.template_id,b.fields_json,v.title AS template_title,v.app_id
                  FROM creation_task t
                  LEFT JOIN asset a
                    ON a.task_id=t.task_id AND a.owner_id=t.user_id AND a.image_index=0
                  LEFT JOIN creation_batch_item i ON i.task_id=t.task_id
                  LEFT JOIN creation_batch b ON b.batch_id=i.batch_id AND b.user_id=t.user_id
                  LEFT JOIN creation_template v ON v.template_id=b.template_id AND v.version=b.template_version
                  LEFT JOIN JSON_TABLE(v.styles_json, '$[*]' COLUMNS (
                      style_key VARCHAR(48) PATH '$.key', label VARCHAR(80) PATH '$.label'
                  )) s ON s.style_key=i.style_key
                 WHERE t.user_id=? AND (? IS NULL OR t.task_id=?)
                 ORDER BY t.created_at DESC,t.task_id DESC LIMIT 50
                """, (r, i) -> {
            String status = r.getString("status");
            String assetId = r.getString("asset_id");
            return new TaskView(
                    r.getString("task_id"),
                    status,
                    r.getLong("cost_credits"),
                    r.getObject("created_at", LocalDateTime.class).toInstant(ZoneOffset.UTC),
                    assetId == null ? List.of() : List.of(new Asset(assetId, 0, "image/png")),
                    r.getString("batch_id"),
                    r.getString("style_key"),
                    r.getString("style_label"),
                    TaskFailure.forTask(status, r.getString("failure_code")),
                    r.getString("template_id"),
                    r.getString("template_title"),
                    CreationTitles.appTitle(r.getObject("app_id", Long.class)),
                    CreationTitles.subjectSummary(r.getString("fields_json")));
        }, user, task, task);
    }

    @PostMapping("/api/tasks/{taskId}/cancel")
    TaskView cancel(@RequestHeader(USER) long user, @PathVariable("taskId") String taskId) {
        credits.cancelQueued(tx, user, id(taskId));
        return task(user, taskId);
    }

    private Optional<Saved> find(long user, String requestId) {
        return db.query("""
                SELECT task_id,payload_hash,cost_credits,status FROM creation_task WHERE user_id=? AND request_id=?
                """, (r, i) -> new Saved(r.getString(1), r.getBytes(2), r.getLong(3), r.getString(4)), user, requestId)
                .stream().findFirst();
    }
}
