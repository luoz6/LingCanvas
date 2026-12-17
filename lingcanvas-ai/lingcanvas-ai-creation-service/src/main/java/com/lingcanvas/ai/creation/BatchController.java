package com.lingcanvas.ai.creation;

import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.lingcanvas.ai.creation.CreationTaskController.StrictText;
import com.lingcanvas.ai.creation.api.CreationApi;
import java.util.List;
import java.util.Map;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;

import static com.lingcanvas.ai.trade.Trade.USER;

@CreationApi
class BatchController {
    record Input(@JsonDeserialize(using = StrictText.class) String templateId, Long templateVersion,
                 @JsonDeserialize(using = StrictText.class) String modelId,
                 @JsonDeserialize(contentUsing = StrictText.class) Map<String, String> fields,
                 @JsonDeserialize(contentUsing = StrictText.class) List<String> styles,
                 @JsonDeserialize(using = StrictText.class) String sourceTaskId,
                 Long pricingVersion, @JsonDeserialize(using = StrictText.class) String previewHash,
                 @JsonDeserialize(using = StrictText.class) String routingPolicy,
                 @JsonDeserialize(using = StrictText.class) String capabilityVersion) {
        Input(String templateId,Long templateVersion,String modelId,Map<String,String> fields,List<String> styles,
              String sourceTaskId,Long pricingVersion,String previewHash) {
            this(templateId,templateVersion,modelId,fields,styles,sourceTaskId,pricingVersion,previewHash,null,null);
        }

        TemplateController.PreviewInput preview() {
            return new TemplateController.PreviewInput(templateId,templateVersion,modelId,fields,styles,sourceTaskId,
                    routingPolicy,capabilityVersion);
        }
    }

    private final CreationBatches batches;
    private final TaskCredits credits;
    private final TransactionTemplate tx;

    BatchController(CreationBatches batches, TaskCredits credits, TransactionTemplate tx) {
        this.batches = batches;
        this.credits = credits;
        this.tx = tx;
    }

    @PostMapping("/api/batches")
    ResponseEntity<CreationBatches.Accepted> submit(@RequestHeader(USER) long user,
            @RequestHeader("Idempotency-Key") String key, @RequestBody Input input) {
        return ResponseEntity.accepted().cacheControl(CacheControl.noStore()).body(batches.submit(user, key, input));
    }

    @GetMapping("/api/batches/by-request/{requestId}")
    ResponseEntity<CreationBatches.Accepted> byRequest(@RequestHeader(USER) long user, @PathVariable("requestId") String requestId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(batches.byRequest(user, requestId));
    }

    @GetMapping("/api/batches/{batchId}")
    ResponseEntity<CreationBatches.Detail> detail(@RequestHeader(USER) long user, @PathVariable("batchId") String batchId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(batches.detail(user, batchId));
    }

    @PostMapping("/api/batches/{batchId}/cancel")
    ResponseEntity<CreationBatches.Detail> cancel(@RequestHeader(USER) long user, @PathVariable("batchId") String batchId) {
        var current = batches.detail(user, batchId);
        current.items().stream().filter(item -> "QUEUED".equals(item.status())).mapToLong(item -> Long.parseLong(item.taskId()))
                .sorted().forEach(task -> credits.cancelQueued(tx, user, task));
        return detail(user, batchId);
    }
}
