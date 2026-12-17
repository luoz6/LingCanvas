package com.lingcanvas.ai.creation;

import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.lingcanvas.ai.creation.CreationTaskController.StrictText;
import com.lingcanvas.ai.creation.api.CreationApi;
import com.lingcanvas.ai.trade.Trade;
import java.util.List;
import java.util.Map;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;

@CreationApi
class TemplateController {
    record Items<T>(List<T> items) {}
    record PreviewInput(@JsonDeserialize(using = StrictText.class) String templateId, Long templateVersion,
                        @JsonDeserialize(using = StrictText.class) String modelId,
                        @JsonDeserialize(contentUsing = StrictText.class) Map<String, String> fields,
                        @JsonDeserialize(contentUsing = StrictText.class) List<String> styles,
                        @JsonDeserialize(using = StrictText.class) String sourceTaskId,
                        @JsonDeserialize(using = StrictText.class) String routingPolicy,
                        @JsonDeserialize(using = StrictText.class) String capabilityVersion) {
        PreviewInput(String templateId,Long templateVersion,String modelId,Map<String,String> fields,
                     List<String> styles,String sourceTaskId) {
            this(templateId,templateVersion,modelId,fields,styles,sourceTaskId,null,null);
        }
    }

    private final TemplateCatalog catalog;
    private final TemplatePreviews previews;

    TemplateController(TemplateCatalog catalog, TemplatePreviews previews) {
        this.catalog = catalog;
        this.previews = previews;
    }

    @GetMapping("/api/templates")
    Items<TemplateCatalog.Template> list(@RequestParam(name = "appId", required = false) String appId) {
        return new Items<>(catalog.list(appId));
    }

    @GetMapping("/api/templates/{templateId}/models")
    ResponseEntity<Items<TemplatePreviews.Model>> models(@RequestHeader(Trade.USER) long user,
            @PathVariable("templateId") String templateId, @RequestParam("templateVersion") long version) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new Items<>(previews.models(user, templateId, version)));
    }

    @PostMapping("/api/batches/preview")
    ResponseEntity<TemplatePreviews.Preview> preview(@RequestHeader(Trade.USER) long user, @RequestBody PreviewInput input) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(previews.preview(user, input));
    }
}
