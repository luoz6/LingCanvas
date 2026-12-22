package com.lingcanvas.ai.creation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lingcanvas.ai.creation.api.ApiException;
import java.util.List;
import java.util.Map;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "AI_CREATION_TEST_PORT", matches = "[0-9]+")
class TemplatePreviewTest {
    private static final long OWNER = 12345;
    private static final List<String> STYLES = List.of("daylight", "minimal", "warm");
    private final DriverManagerDataSource source = new DriverManagerDataSource(
            "jdbc:mysql://127.0.0.1:" + System.getenv("AI_CREATION_TEST_PORT") + "/ai_creation_db"
                    + "?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&allowPublicKeyRetrieval=true&useSSL=false",
            "task_test", System.getenv("AI_CREATION_TEST_PASSWORD"));
    private final JdbcTemplate db = new JdbcTemplate(source);
    private final ObjectMapper json = new ObjectMapper();
    private final WanClient wan = new WanClient(json, new OkHttpClient.Builder().addInterceptor(chain -> {
        throw new AssertionError("Preview must not call the upstream model");
    }), "test", "fixture", OWNER, 2, 28);
    private final TemplateCatalog catalog = new TemplateCatalog(db, json);
    private final TemplatePreviews previews = new TemplatePreviews(catalog, new CreationQuotes(db, wan), db, json);
    private final TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(source));

    @Test
    void catalogContainsOnlyThePublicModelAndFiltersByApplication() {
        var templates = catalog.list(null);
        assertEquals(List.of("1001", "1002", "1003", "1004", "1005", "1006", "1007", "1008"), templates.stream().map(TemplateCatalog.Template::templateId).toList());
        assertTrue(templates.stream().allMatch(template -> template.modelIds().equals(List.of("301"))));
        assertEquals("1001", catalog.list("102").get(0).templateId());
        assertTrue(catalog.list("999").isEmpty());
        assertThrows(ApiException.class, () -> previews.models(OWNER, "1001", 999));
    }

    @Test
    void eachStyleHasAReferenceAndRendersAnIndependentQuote() {
        var keys = new java.util.HashSet<String>();
        for (var template : catalog.list(null)) {
            assertEquals(8, template.styles().size());
            var fields = new java.util.HashMap<>(template.example().fields());
            fields.put("avoid", "水印");
            var model = previews.models(OWNER, template.templateId(), template.version()).get(0);
            assertEquals(6, model.maxBatchSize());
            for (var style : template.styles()) {
                assertTrue(keys.add(style.key()));
                assertEquals("/samples/styles/" + style.key() + ".webp", style.image());
                var quote = previews.preview(OWNER, new TemplateController.PreviewInput(
                        template.templateId(), template.version(), "301", fields, List.of(style.key()), null));
                assertEquals(model.unitCredits(), quote.totalCredits());
                assertTrue(quote.items().get(0).prompt().contains("避免出现：水印"));
                assertTrue(quote.items().get(0).prompt().contains(style.description()));
            }
            assertTrue(template.styles().stream().map(TemplateCatalog.Style::key).toList().containsAll(template.recommended()));
        }
        assertEquals(64, keys.size());
    }

    @Test
    void modelAvailabilityUsesIdentityChannelAndRemainingTrialCapacity() {
        tx.executeWithoutResult(transaction -> {
            transaction.setRollbackOnly();
            db.update("UPDATE wan_trial SET accepted=0,estimated_fen=0 WHERE provider_id=402");
            assertEquals(List.of("301"), previews.models(OWNER + 1, "1001", 2).stream()
                    .map(TemplatePreviews.Model::modelId).toList());
            assertEquals(2, previews.models(OWNER, "1001", 2).get(1).maxBatchSize());
            assertEquals("MODEL_UNAVAILABLE", assertThrows(ResponseStatusException.class, () ->
                    previews.preview(OWNER + 1, input("302", Map.of("subject", "杯"), List.of("warm"), null))).getReason());
            db.update("UPDATE wan_trial SET estimated_fen=14 WHERE provider_id=402");
            assertEquals(1, previews.models(OWNER, "1001", 2).get(1).maxBatchSize());
            assertEquals("TRIAL_LIMIT", assertThrows(ResponseStatusException.class, () ->
                    previews.preview(OWNER, input("302", Map.of("subject", "杯"), STYLES.subList(0, 2), null))).getReason());
            db.update("UPDATE ai_provider SET status='DISABLED' WHERE provider_id=402");
            assertEquals(1, previews.models(OWNER, "1001", 2).size());
        });
    }

    @Test
    void previewIsReadOnlyAndDigestChangesWithPriceSourceAndOrderedStyles() {
        tx.executeWithoutResult(transaction -> {
            transaction.setRollbackOnly();
            db.update("UPDATE wan_trial SET accepted=0,estimated_fen=0 WHERE provider_id=402");
            db.update("""
                    INSERT INTO creation_task(task_id,user_id,request_id,payload_hash,model_id,pricing_version,
                                              params,cost_credits,status)
                    VALUES (123456,?,'template-source',UNHEX(REPEAT('0',64)),301,1,'{}',10,'QUEUED')
                    """, OWNER);
            var fields = Map.of("subject", " \r\n白瓷杯\r\n第二行 ", "material", "", "background", "  ");
            var first = previews.preview(OWNER, input("301", fields, STYLES, null));
            var normalized = previews.preview(OWNER, input("301", Map.of("subject", "白瓷杯\n第二行"), STYLES, null));
            assertEquals(first.previewHash(), normalized.previewHash());
            assertTrue(first.previewHash().matches("[0-9a-f]{64}"));
            assertEquals(30, first.totalCredits());
            assertEquals(STYLES, first.items().stream().map(TemplatePreviews.Item::style).toList());
            assertEquals("商品展示场景。主体：白瓷杯\n第二行。风格：窗边自然侧光和柔和阴影。", first.items().get(0).prompt());
            var reordered = previews.preview(OWNER, input("301", fields, List.of("warm", "minimal", "daylight"), null));
            assertNotEquals(first.previewHash(), reordered.previewHash());
            var reused = previews.preview(OWNER, input("301", fields, STYLES, "123456"));
            assertNotEquals(first.previewHash(), reused.previewHash());
            assertEquals("TASK_NOT_FOUND", assertThrows(ResponseStatusException.class, () ->
                    previews.preview(OWNER + 1, input("301", fields, STYLES, "123456"))).getReason());
            db.update("UPDATE ai_model_pricing SET cost_credits=11 WHERE model_id=301 AND pricing_version=1");
            assertNotEquals(first.previewHash(), previews.preview(OWNER, input("301", fields, STYLES, null)).previewHash());
            previews.preview(OWNER, input("302", fields, STYLES.subList(0, 2), null));
            assertEquals(0, db.queryForObject("SELECT accepted FROM wan_trial WHERE provider_id=402", Integer.class));
            assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM creation_task WHERE user_id=?", Integer.class, OWNER));
            assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM credit_ledger WHERE user_id=?", Integer.class, OWNER));
            assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM outbox_event", Integer.class));
        });
    }

    @Test
    void previewRejectsUnknownFieldsDuplicateStylesAndInvalidUtf16Length() {
        assertThrows(ApiException.class, () -> previews.preview(OWNER,
                input("301", Map.of("subject", "杯", "size", "大"), STYLES, null)));
        assertThrows(ApiException.class, () -> previews.preview(OWNER,
                input("301", Map.of("subject", "杯"), List.of("warm", "warm"), null)));
        assertThrows(ApiException.class, () -> previews.preview(OWNER,
                input("301", Map.of("subject", "🎨".repeat(41)), STYLES, null)));
    }

    private static TemplateController.PreviewInput input(String model, Map<String, String> fields,
                                                           List<String> styles, String source) {
        return new TemplateController.PreviewInput("1001", 2L, model, fields, styles, source);
    }
}
