package com.lingcanvas.ai.catalog;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lingcanvas.ai.catalog.CatalogCache.Kind;
import java.io.IOException;
import java.util.Map;
import org.apache.rocketmq.client.apis.consumer.ConsumeResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Canal flat JSON has a separate topic and wire format from the transactional outbox. */
final class CatalogCdc {
    private static final Logger LOG = LoggerFactory.getLogger(CatalogCdc.class);
    private static final Map<String, Kind> TABLES = Map.of(
            "ai_campaign_db.ai_application", Kind.APPLICATIONS,
            "ai_campaign_db.application_model", Kind.APPLICATIONS,
            "ai_campaign_db.credit_package", Kind.PACKAGES,
            "ai_creation_db.creation_template", Kind.TEMPLATES,
            "ai_creation_db.template_head", Kind.TEMPLATES);

    private final ObjectMapper json;
    private final CatalogCache cache;
    private final String database;

    CatalogCdc(ObjectMapper json, CatalogCache cache, String database) {
        this.json = json;
        this.cache = cache;
        this.database = database;
    }

    ConsumeResult consume(byte[] bytes) {
        try {
            JsonNode event = json.readTree(bytes);
            String db = event.path("database").asText("");
            String table = event.path("table").asText("");
            String operation = event.path("type").asText("");
            if (db.isBlank() || table.isBlank() || operation.isBlank()) {
                throw new IllegalArgumentException("Missing Canal event metadata");
            }
            Kind kind = TABLES.get(db + "." + table);
            if (kind != null && database.equals(db)) {
                cache.invalidate(kind);
                LOG.info("Catalog invalidated table={} kind={} operation={}", table, kind, operation);
            }
            return ConsumeResult.SUCCESS;
        } catch (IOException | RuntimeException failure) {
            // Let RocketMQ retry. Replaying an earlier event can only evict, never roll back a value.
            LOG.warn("Catalog invalidation failed, requesting redelivery type={}", failure.getClass().getSimpleName());
            return ConsumeResult.FAILURE;
        }
    }
}
