package com.lingcanvas.ai.creation;

import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import java.awt.Color;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import javax.imageio.stream.MemoryCacheImageOutputStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
class CommunityThumbnails {
    private static final Logger LOG = LoggerFactory.getLogger(CommunityThumbnails.class);
    private static final int[] RETRY_MINUTES = {1, 5, 30};
    private static final String DUE = "((status='PENDING' AND next_run_at<=UTC_TIMESTAMP(3))"
            + " OR (status='PROCESSING' AND lease_until<=UTC_TIMESTAMP(3)))";
    private final CreationWorkerPool workers = new CreationWorkerPool("creation-thumbnail", 2, 8);
    private final Semaphore slots = new Semaphore(2);
    private final JdbcTemplate db;
    private final PrivateAssetStore store;
    private final boolean enabled;

    private record Candidate(long assetId, String key, byte[] digest, int attempts, LocalDateTime lease) {}

    CommunityThumbnails(JdbcTemplate db, PrivateAssetStore store, MeterRegistry metrics,
                        @Value("${AI_COMMUNITY_ENABLED:false}") boolean enabled) {
        this.db = db;
        this.store = store;
        this.enabled = enabled;
        workers.bindMetrics(metrics);
    }

    @Scheduled(fixedDelay = 2000)
    void wake() {
        if (!enabled || workers.isShutdown()) return;
        int available = slots.availablePermits();
        for (int i = 0; i < available && slots.tryAcquire(); i++) {
            workers.execute(() -> {
                try {
                    processOne();
                } catch (RuntimeException failure) {
                    LOG.warn("Thumbnail job scan or update failed", failure);
                } finally {
                    slots.release();
                }
            });
        }
    }

    void processOne() {
        var candidate = db.query("""
                SELECT asset_id,a.object_key,a.digest,t.attempts,UTC_TIMESTAMP(3)+INTERVAL 60 SECOND
                  FROM asset_thumbnail t JOIN asset a USING(asset_id) JOIN community_post p USING(asset_id)
                 WHERE %s AND a.visibility='PUBLIC' AND a.audit_status='APPROVED' AND a.share_token IS NOT NULL
                   AND a.share_version=p.share_version AND p.author_listed AND p.status IN ('PENDING','LIVE')
                 ORDER BY t.next_run_at,t.asset_id LIMIT 1
                """.formatted(DUE.replace("status=", "t.status=")), (r, n) -> new Candidate(r.getLong(1),r.getString(2),
                r.getBytes(3),r.getInt(4),r.getObject(5,LocalDateTime.class))).stream().findFirst().orElse(null);
        if (candidate == null) return;
        if (candidate.attempts() > RETRY_MINUTES.length) {
            db.update("UPDATE asset_thumbnail SET status='FAILED',lease_until=NULL WHERE asset_id=? AND attempts=? AND " + DUE,
                    candidate.assetId(),candidate.attempts());
            return;
        }
        int attempt = candidate.attempts() + 1;
        if (db.update("""
                UPDATE asset_thumbnail SET status='PROCESSING',attempts=?,lease_until=?
                 WHERE asset_id=? AND attempts=? AND %s
                """.formatted(DUE),attempt,candidate.lease(),candidate.assetId(),candidate.attempts()) != 1) return;

        String key;
        byte[] digest;
        try {
            byte[] jpeg = jpeg(store.readVerified(candidate.key(),candidate.digest()));
            digest = MessageDigest.getInstance("SHA-256").digest(jpeg);
            key = "community/thumb/v1/" + candidate.assetId() + "/" + HexFormat.of().formatHex(digest) + ".jpg";
            store.ensureThumbnail(key,jpeg,digest);
        } catch (Exception failure) {
            LOG.warn("Thumbnail generation failed asset={} attempt={} type={}",candidate.assetId(),attempt,
                    failure.getClass().getSimpleName());
            int delay = attempt <= RETRY_MINUTES.length ? RETRY_MINUTES[attempt - 1] : 0;
            db.update("""
                    UPDATE asset_thumbnail SET status=?,lease_until=NULL,next_run_at=TIMESTAMPADD(MINUTE,?,UTC_TIMESTAMP(3))
                     WHERE asset_id=? AND status='PROCESSING' AND attempts=? AND lease_until=? AND lease_until>UTC_TIMESTAMP(3)
                    """,delay == 0 ? "FAILED" : "PENDING",delay,candidate.assetId(),attempt,candidate.lease());
            return;
        }
        db.update("""
                UPDATE asset_thumbnail SET status='READY',object_key=?,digest=?,lease_until=NULL
                 WHERE asset_id=? AND status='PROCESSING' AND attempts=? AND lease_until=? AND lease_until>UTC_TIMESTAMP(3)
                """,key,digest,candidate.assetId(),attempt,candidate.lease());
    }

    static byte[] jpeg(byte[] png) throws IOException {
        var reader = ImageIO.getImageReadersByFormatName("png").next();
        BufferedImage original;
        try (var input = new MemoryCacheImageInputStream(new ByteArrayInputStream(png))) {
            reader.setInput(input,true,true);
            int width = reader.getWidth(0);
            int height = reader.getHeight(0);
            if (width < 1 || height < 1 || width > 4096 || height > 4096 || (long) width * height > 4_194_304) {
                throw new IOException("Image dimensions exceed thumbnail decode limit");
            }
            original = reader.read(0);
        } finally {
            reader.dispose();
        }
        double scale = Math.min(1,480.0 / Math.max(original.getWidth(),original.getHeight()));
        int width = Math.max(1,(int) Math.round(original.getWidth() * scale));
        int height = Math.max(1,(int) Math.round(original.getHeight() * scale));
        var resized = new BufferedImage(width,height,BufferedImage.TYPE_INT_RGB);
        var graphics = resized.createGraphics();
        try {
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION,RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            graphics.drawImage(original,0,0,width,height,Color.WHITE,null);
        } finally {
            graphics.dispose();
        }
        var bytes = new ByteArrayOutputStream();
        try (var output = new MemoryCacheImageOutputStream(bytes)) {
            if (!ImageIO.write(resized,"jpeg",output)) throw new IOException("JPEG encoder unavailable");
        }
        return bytes.toByteArray();
    }

    @PreDestroy
    void stop() throws InterruptedException {
        workers.shutdown();
        try {
            workers.awaitTermination(5,TimeUnit.SECONDS);
        } finally {
            workers.shutdownNow();
        }
    }
}
