package com.lingcanvas.ai.creation;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lingcanvas.ai.creation.api.ApiException;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import static com.lingcanvas.ai.trade.Trade.id;
import static org.springframework.http.HttpStatus.CONFLICT;
import static org.springframework.http.HttpStatus.NOT_FOUND;

@Component
class TemplateCatalog {
    record Field(String key, String label, boolean required, int maxLength) {}
    record Style(String key, String label, String description, String image) {}
    record Example(String description, Map<String, String> fields, String source) {}
    record Schema(List<Field> fields, Example example, String category, List<Map<String,String>> ideas,
                  List<String> recommended) {}
    record Template(String templateId, long version, String appId, String title, String cover,
                    List<Field> fields, List<Style> styles, Example example, List<String> modelIds,
                    String category, List<Map<String,String>> ideas, List<String> recommended) {}
    record Definition(Template template, String renderer) {}

    private final JdbcTemplate db;
    private final ObjectMapper json;

    TemplateCatalog(JdbcTemplate db, ObjectMapper json) {
        this.db = db;
        this.json = json;
    }

    List<Template> list(String appId) {
        return current(appId == null ? null : id(appId), null, false).stream().map(definition -> {
            var t = definition.template();
            var demoModels = t.modelIds().stream().filter("301"::equals).toList();
            return new Template(t.templateId(), t.version(), t.appId(), t.title(), t.cover(), t.fields(),
                    t.styles(), t.example(), demoModels, t.category(), t.ideas(), t.recommended());
        }).toList();
    }

    Definition required(String templateId, long version) {
        return required(templateId, version, false);
    }

    Definition required(String templateId, long version, boolean lock) {
        var definition = current(null, id(templateId), lock).stream().findFirst().orElseThrow(
                () -> new ApiException(NOT_FOUND, "TEMPLATE_NOT_FOUND", "该模板当前不可用。", null));
        long current = definition.template().version();
        if (version != current) {
            throw new ApiException(CONFLICT, "TEMPLATE_CHANGED", "模板已更新，请确认最新参数。", Map.of("templateVersion", current));
        }
        return definition;
    }

    private List<Definition> current(Long app, Long template, boolean lock) {
        return db.query("""
                SELECT t.template_id,t.version,t.app_id,t.title,t.cover,t.schema_json,t.styles_json,t.model_ids,t.renderer_key
                  FROM template_head h JOIN creation_template t
                    ON t.template_id=h.template_id AND t.version=h.current_version
                 WHERE t.status='ACTIVE' AND (? IS NULL OR t.app_id=?) AND (? IS NULL OR t.template_id=?)
                 ORDER BY t.template_id
                """ + (lock ? " FOR SHARE" : ""), (r, row) -> {
            try {
                var schema = json.readValue(r.getString("schema_json"), Schema.class);
                List<Style> styles = json.readValue(r.getString("styles_json"), new TypeReference<>() {});
                List<String> models = json.readValue(r.getString("model_ids"), new TypeReference<>() {});
                return new Definition(new Template(r.getString("template_id"), r.getLong("version"),
                        r.getString("app_id"), r.getString("title"), r.getString("cover"), schema.fields(),
                        styles, schema.example(), models, schema.category(), schema.ideas(), schema.recommended()),
                        r.getString("renderer_key"));
            } catch (JsonProcessingException invalid) {
                throw new IllegalStateException("Invalid stored template definition", invalid);
            }
        }, app, app, template, template);
    }
}
