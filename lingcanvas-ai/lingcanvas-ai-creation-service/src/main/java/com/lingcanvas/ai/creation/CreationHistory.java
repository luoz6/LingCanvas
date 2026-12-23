package com.lingcanvas.ai.creation;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.lingcanvas.ai.creation.api.ApiException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import static com.lingcanvas.ai.trade.Trade.id;
import static org.springframework.http.HttpStatus.BAD_REQUEST;
import static org.springframework.http.HttpStatus.NOT_FOUND;

@Service
class CreationHistory {
    record Page<T>(List<T> items, String nextCursor) {}
    interface Entry {
        String id();
        Instant createdAt();
    }
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Asset(String assetId, String taskId, String batchId, Instant createdAt, String mediaType) implements Entry {
        @Override public String id() { return assetId; }
    }
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Batch(String batchId, Instant createdAt, String status, int total, int succeeded, int failed,
                 int cancelled, int pending, long totalCredits, long frozenCredits, long consumedCredits,
                 long releasedCredits, String templateId, String templateTitle, String appTitle,
                 String subjectSummary) implements Entry {
        @Override public String id() { return batchId; }
    }
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Recipe(String modelId, String prompt, int width, int height, String templateId,
                  Long templateVersion, String style, String sourceTaskId) {}
    record AssetRecipe(String taskId, Recipe recipe) {}
    record Position(LocalDateTime at, long id) {}

    private static final Position START = new Position(LocalDateTime.of(9999, 12, 31, 23, 59, 59, 999_000_000), Long.MAX_VALUE);
    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();
    private final JdbcTemplate db;
    private final SecretKeySpec secret;

    CreationHistory(JdbcTemplate db, @Value("${AI_INTERNAL_KEY}") String key) {
        this.db = db;
        this.secret = new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA256");
    }

    Page<Asset> assets(long user, String cursor, int limit) {
        var after = position(user, "assets:v1", cursor, limit);
        var items = db.query("""
                SELECT a.asset_id,a.task_id,i.batch_id,a.created_at
                  FROM asset a LEFT JOIN creation_batch_item i ON i.task_id=a.task_id
                 WHERE a.owner_id=? AND (a.created_at<? OR (a.created_at=? AND a.asset_id<?))
                 ORDER BY a.created_at DESC,a.asset_id DESC LIMIT ?
                """, (r, n) -> new Asset(r.getString(1), r.getString(2), r.getString(3),
                r.getObject(4, LocalDateTime.class).toInstant(ZoneOffset.UTC), "image/png"),
                user, after.at(), after.at(), after.id(), limit + 1);
        return page(user, "assets:v1", items, limit);
    }

    Page<Batch> batches(long user, String cursor, int limit) {
        var after = position(user, "batches:v1", cursor, limit);
        var items = db.query("""
                WITH page AS (
                    SELECT batch_id,created_at,item_count,total_credits,template_id,template_version,fields_json
                      FROM creation_batch
                     WHERE user_id=? AND (created_at<? OR (created_at=? AND batch_id<?))
                     ORDER BY created_at DESC,batch_id DESC LIMIT ?
                )
                SELECT b.batch_id,b.created_at,b.item_count,b.total_credits,b.template_id,b.fields_json,
                       v.title AS template_title,v.app_id,
                       SUM(t.status='QUEUED') queued,SUM(t.status='UNKNOWN') verifying,
                       SUM(t.status='SUCCEEDED') succeeded,SUM(t.status='FAILED') failed,
                       SUM(t.status='CANCELLED') cancelled,
                       SUM(IF(t.status='SUCCEEDED',t.cost_credits,0)) consumed,
                       SUM(IF(t.status IN ('FAILED','CANCELLED'),t.cost_credits,0)) released
                  FROM page b JOIN creation_batch_item i ON i.batch_id=b.batch_id
                  JOIN creation_task t ON t.task_id=i.task_id AND t.user_id=?
                  LEFT JOIN creation_template v ON v.template_id=b.template_id AND v.version=b.template_version
                 GROUP BY b.batch_id,b.created_at,b.item_count,b.total_credits,b.template_id,b.fields_json,v.title,v.app_id
                 ORDER BY b.created_at DESC,b.batch_id DESC
                """, (r,n) -> {
            int total = r.getInt("item_count");
            int succeeded = r.getInt("succeeded"), failed = r.getInt("failed"), cancelled = r.getInt("cancelled");
            int pending = total - succeeded - failed - cancelled;
            long totalCredits = r.getLong("total_credits"), consumed = r.getLong("consumed"), released = r.getLong("released");
            var status = CreationBatches.status(total, r.getInt("queued"), r.getInt("verifying") > 0, pending, succeeded, cancelled);
            return new Batch(r.getString("batch_id"), r.getObject("created_at", LocalDateTime.class).toInstant(ZoneOffset.UTC),
                    status, total, succeeded, failed, cancelled, pending, totalCredits, totalCredits - consumed - released, consumed, released,
                    r.getString("template_id"), r.getString("template_title"),
                    CreationTitles.appTitle(r.getObject("app_id", Long.class)),
                    CreationTitles.subjectSummary(r.getString("fields_json")));
        }, user, after.at(), after.at(), after.id(), limit + 1, user);
        return page(user, "batches:v1", items, limit);
    }

    Recipe recipe(long user, String taskId) {
        return db.query("""
                SELECT t.model_id,t.params->>'$.prompt' prompt,t.params->>'$.width' width,
                       t.params->>'$.height' height,b.template_id,b.template_version,i.style_key,t.source_task_id
                  FROM creation_task t LEFT JOIN creation_batch_item i ON i.task_id=t.task_id
                  LEFT JOIN creation_batch b ON b.batch_id=i.batch_id AND b.user_id=t.user_id
                 WHERE t.user_id=? AND t.task_id=?
                """, (r,n) -> {
            Integer width = r.getObject("width", Integer.class), height = r.getObject("height", Integer.class);
            return new Recipe(r.getString("model_id"), r.getString("prompt"), width == null ? 768 : width,
                    height == null ? 768 : height, r.getString("template_id"), r.getObject("template_version", Long.class),
                    r.getString("style_key"), r.getString("source_task_id"));
        }, user, id(taskId)).stream().findFirst().orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "TASK_NOT_FOUND"));
    }

    AssetRecipe assetRecipe(long user, String assetId) {
        var task = db.queryForList("SELECT task_id FROM asset WHERE owner_id=? AND asset_id=?", String.class, user, id(assetId))
                .stream().findFirst().orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "ASSET_NOT_FOUND"));
        return new AssetRecipe(task, recipe(user, task));
    }

    Position position(long user, String scope, String cursor, int limit) {
        if (limit < 1 || limit > 50) throw new ApiException(BAD_REQUEST, "INVALID_ARGUMENT", "每页条数须在 1 至 50 之间。", null);
        if (cursor == null) return START;
        try {
            if (cursor.length() != 64) throw invalidCursor();
            byte[] raw = Base64.getUrlDecoder().decode(cursor);
            var data = ByteBuffer.wrap(raw);
            long time = data.getLong(), lastId = data.getLong();
            byte[] signature = new byte[32];
            data.get(signature);
            if (!MessageDigest.isEqual(signature, sign(user, scope, time, lastId))) throw invalidCursor();
            return new Position(LocalDateTime.ofInstant(Instant.ofEpochMilli(time), ZoneOffset.UTC), lastId);
        } catch (IllegalArgumentException invalid) {
            throw invalidCursor();
        }
    }

    <T extends Entry> Page<T> page(long user, String scope, List<T> rows, int limit) {
        if (rows.size() <= limit) return new Page<>(rows, null);
        T last = rows.get(limit - 1);
        long time = last.createdAt().toEpochMilli(), lastId = id(last.id());
        return new Page<>(List.copyOf(rows.subList(0, limit)), cursor(user,scope,time,lastId));
    }

    String cursor(long user, String scope, long time, long lastId) {
        var token = ByteBuffer.allocate(48).putLong(time).putLong(lastId).put(sign(user,scope,time,lastId));
        return ENCODER.encodeToString(token.array());
    }

    private byte[] sign(long user, String scope, long time, long lastId) {
        try {
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(secret);
            mac.update(scope.getBytes(StandardCharsets.UTF_8));
            return mac.doFinal(ByteBuffer.allocate(24).putLong(user).putLong(time).putLong(lastId).array());
        } catch (GeneralSecurityException error) {
            throw new IllegalStateException("Could not sign creation cursor", error);
        }
    }

    private static ApiException invalidCursor() {
        return new ApiException(BAD_REQUEST, "INVALID_CURSOR", "分页位置无效，请从第一页重新查询。", null);
    }
}
