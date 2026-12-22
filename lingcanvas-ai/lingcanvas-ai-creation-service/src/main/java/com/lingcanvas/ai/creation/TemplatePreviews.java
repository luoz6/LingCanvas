package com.lingcanvas.ai.creation;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lingcanvas.ai.creation.api.ApiException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import static com.lingcanvas.ai.trade.Trade.id;
import static org.springframework.http.HttpStatus.BAD_REQUEST;
import static org.springframework.http.HttpStatus.CONFLICT;
import static org.springframework.http.HttpStatus.NOT_FOUND;

@Service
class TemplatePreviews {
    record Model(String modelId,String mode,int maxBatchSize,int maxPromptLength,
                 List<RoutingPolicy> strategies,String capabilityVersion,long unitCredits) {}
    record Item(int index, String style, String prompt) {}
    record Preview(long templateVersion, long pricingVersion, long unitCredits, long totalCredits,
                   int width, int height, List<Item> items, String previewHash) {}
    record Prepared(Preview preview, CreationQuotes.Quote quote, Map<String, String> fields,
                    RoutingPolicy policy,String capabilityVersion) {}

    @JsonPropertyOrder({"templateId", "templateVersion", "modelId", "pricingVersion", "unitCredits",
            "width", "height", "sourceTaskId", "items", "routingPolicy", "capabilityVersion"})
    private record Snapshot(String templateId, long templateVersion, String modelId, long pricingVersion,
                            long unitCredits, int width, int height, String sourceTaskId, List<Item> items,
                            @JsonInclude(JsonInclude.Include.NON_NULL) String routingPolicy,
                            @JsonInclude(JsonInclude.Include.NON_NULL) String capabilityVersion) {}

    private final TemplateCatalog catalog;
    private final CreationQuotes quotes;
    private final JdbcTemplate db;
    private final ObjectMapper json;

    TemplatePreviews(TemplateCatalog catalog, CreationQuotes quotes, JdbcTemplate db, ObjectMapper json) {
        this.catalog = catalog;
        this.quotes = quotes;
        this.db = db;
        this.json = json;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    List<Model> models(long user, String templateId, long version) {
        var template = catalog.required(templateId, version).template();
        List<Model> result = new ArrayList<>();
        for (String model : template.modelIds()) {
            if (!knownModel(model)) continue;
            var access=quotes.access(user,model,false);
            if (access.isEmpty()) continue;
            var cap=access.get().capabilities();
            int limit=Math.min(cap.maxBatchSize(),template.styles().size());
            if (limit>0) result.add(new Model(model,"LIVE".equals(cap.mode()) ? "WAN_TRIAL" : "DEMO",
                    limit,cap.maxPromptLength(),cap.strategies(),cap.capabilityVersion(),access.get().quote().costCredits()));
        }
        return result;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    Preview preview(long user, TemplateController.PreviewInput input) {
        return prepare(user, input, null).preview();
    }

    Prepared prepare(long user, TemplateController.PreviewInput input, Long expectedPrice) {
        boolean submitting = expectedPrice != null;
        if (input.templateVersion() == null || input.templateVersion() < 1) {
            throw fieldError("templateVersion", "请选择有效的模板版本。");
        }
        var definition = catalog.required(input.templateId(), input.templateVersion(), submitting);
        var template = definition.template();
        String modelId = input.modelId();
        if (!knownModel(modelId) || !template.modelIds().contains(modelId)) {
            throw new ResponseStatusException(NOT_FOUND, "MODEL_UNAVAILABLE");
        }
        var access=quotes.requiredAccess(user,modelId,submitting);
        var quote=access.quote();
        var cap=access.capabilities();
        if (submitting && quote.pricingVersion() != expectedPrice) {
            throw new ApiException(CONFLICT, "PRICE_CHANGED", "报价已更新，请重新预览。", Map.of("quote", quote));
        }
        var selection=RoutingSelection.parse(input.routingPolicy(),input.capabilityVersion());
        selection.validate(cap);
        if (input.sourceTaskId() != null && !Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM creation_task WHERE task_id=? AND user_id=?)
                """, Boolean.class, id(input.sourceTaskId()), user))) {
            throw new ResponseStatusException(NOT_FOUND, "TASK_NOT_FOUND");
        }
        var fields = normalize(template, input.fields());
        var styles = input.styles();
        int channelMax="302".equals(modelId) ? CreationQuotes.WAN_BATCH_LIMIT : CreationQuotes.DEMO_BATCH_LIMIT;
        if (styles == null || styles.isEmpty() || styles.size() > Math.min(template.styles().size(), channelMax)) {
            throw fieldError("styles", "选择的风格数量超出模板或模型限制。");
        }
        var items=render(definition,fields,styles,cap.maxPromptLength());
        if (!submitting && styles.size()>cap.maxBatchSize()) {
            throw new ResponseStatusException(CONFLICT, "TRIAL_LIMIT");
        }
        long total = Math.multiplyExact(quote.costCredits(), items.size());
        int size=CreationQuotes.SIZE;
        var snapshot=new Snapshot(template.templateId(),template.version(),modelId,quote.pricingVersion(),
                quote.costCredits(),size,size,input.sourceTaskId(),items,input.routingPolicy(),input.capabilityVersion());
        var preview=new Preview(template.version(),quote.pricingVersion(),quote.costCredits(),total,size,size,items,digest(snapshot));
        return new Prepared(preview,quote,fields,selection.policy(),cap.capabilityVersion());
    }

    private static boolean knownModel(String id) {
        return "301".equals(id) || "302".equals(id);
    }


    private static Map<String, String> normalize(TemplateCatalog.Template template, Map<String, String> input) {
        if (input == null) throw fieldError("fields", "请填写模板参数。");
        var fields = new LinkedHashMap<String, String>();
        for (var field : template.fields()) {
            String raw = input.get(field.key());
            String value = normalizeText(raw);
            if (value.isEmpty() && field.required()) throw fieldError(field.key(), "请填写" + field.label() + "。");
            if (value.length() > field.maxLength()) throw fieldError(field.key(), field.label() + "超出长度限制。");
            fields.put(field.key(), value);
        }
        if (!fields.keySet().containsAll(input.keySet())) throw fieldError("fields", "表单包含未定义的字段。");
        return fields;
    }

    static String normalizeText(String raw) {
        return raw == null ? "" : raw.replace("\r\n", "\n").replace('\r', '\n').strip();
    }

    private static List<Item> render(TemplateCatalog.Definition definition, Map<String, String> fields,
                                     List<String> styles, int maxLength) {
        String prefix = switch (definition.renderer()) {
            case "product_scene" -> "商品展示场景";
            case "illustration" -> "主题插画";
            case "themed" -> definition.template().title();
            default -> throw new IllegalStateException("Unsupported template renderer");
        };
        var description = new ArrayList<String>();
        description.add(prefix);
        for (var field : definition.template().fields()) {
            String value = fields.get(field.key());
            if (!value.isEmpty()) description.add(field.label() + "：" + value);
        }
        var base = String.join("。", description);
        var seen = new HashSet<String>();
        var items = new ArrayList<Item>(styles.size());
        for (int index = 0; index < styles.size(); index++) {
            String selected = styles.get(index);
            if (!seen.add(selected)) throw itemError("INVALID_ARGUMENT", index, "styles", "请为每张图片选择不同的风格。");
            var style = definition.template().styles().stream().filter(s -> s.key().equals(selected)).findFirst().orElse(null);
            if (style == null) throw itemError("INVALID_ARGUMENT", index, "styles", "请选择模板提供的风格。");
            String prompt = base + "。风格：" + style.description() + "。";
            if (prompt.length() > maxLength) throw itemError("PROMPT_TOO_LONG", index, "prompt", "生成描述超出模型长度限制。");
            items.add(new Item(index, style.key(), prompt));
        }
        return List.copyOf(items);
    }

    private String digest(Snapshot snapshot) {
        try {
            return HexFormat.of().formatHex(TaskDispatcher.sha256(json.writeValueAsBytes(snapshot)));
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("Could not encode preview", error);
        }
    }

    private static ApiException fieldError(String field, String message) {
        return new ApiException(BAD_REQUEST, "INVALID_ARGUMENT", message, Map.of("field", field));
    }

    private static ApiException itemError(String code, int index, String field, String message) {
        return new ApiException(BAD_REQUEST, code, message, Map.of("itemIndex", index, "field", field));
    }
}
