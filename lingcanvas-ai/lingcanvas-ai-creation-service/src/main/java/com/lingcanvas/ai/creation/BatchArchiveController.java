package com.lingcanvas.ai.creation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lingcanvas.ai.creation.api.ApiException;
import com.lingcanvas.ai.creation.api.CreationApi;
import jakarta.annotation.PreDestroy;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.task.support.TaskExecutorAdapter;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.context.request.async.WebAsyncTask;

import static com.lingcanvas.ai.trade.Trade.USER;
import static com.lingcanvas.ai.trade.Trade.id;
import static org.springframework.http.HttpStatus.*;

@CreationApi
class BatchArchiveController {
    private static final Logger LOG = LoggerFactory.getLogger(BatchArchiveController.class);
    private static final int MAX_IMAGES = 6;
    private static final int MAX_DOWNLOADS = 2;
    private record ObjectRef(int index, String key, byte[] digest) {}
    private record CheckedObject(ObjectRef object, long length) {}

    private final CreationBatches batches;
    private final PrivateAssetStore store;
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final Set<Long> downloading = new HashSet<>();
    private final AtomicLong rejected = new AtomicLong();
    private final CreationWorkerPool workers = new CreationWorkerPool("creation-zip", MAX_DOWNLOADS, MAX_DOWNLOADS);

    BatchArchiveController(CreationBatches batches, PrivateAssetStore store, JdbcTemplate db, ObjectMapper json, MeterRegistry metrics) {
        this.batches = batches;
        this.store = store;
        this.db = db;
        this.json = json;
        workers.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        workers.bindMetrics(metrics);
        FunctionCounter.builder("creation.archive.rejected", rejected, AtomicLong::get).register(metrics);
    }

    @PreDestroy
    void stop() {
        workers.shutdown();
    }

    @GetMapping("/api/batches/{batchId}/archive")
    WebAsyncTask<Void> archive(@RequestHeader(USER) long user, @PathVariable("batchId") String batchId,
                               HttpServletResponse response) {
        var detail = batches.detail(user, batchId);
        if (detail.pending() > 0 || detail.succeeded() == 0) {
            throw new ApiException(CONFLICT, "ARCHIVE_UNAVAILABLE", "批次结束且有成功图片后才能下载。", null);
        }
        String traceId = response.getHeader("X-Trace-Id");
        var permitted = new AtomicBoolean();
        Runnable releasePermit = () -> {
            if (permitted.compareAndSet(true, false)) release(user);
        };
        // Acquire on dispatch, so servlet async setup failures cannot leak permits.
        var executor = new TaskExecutorAdapter(task -> {
            if (!acquire(user)) {
                task.run();
                return;
            }
            permitted.set(true);
            try {
                workers.execute(() -> {
                    try {
                        task.run();
                    } finally {
                        releasePermit.run();
                    }
                });
            } catch (RejectedExecutionException rejectedTask) {
                releasePermit.run();
                task.run();
            }
        });
        return new WebAsyncTask<>(120_000L, executor, () -> {
            // Complete busy requests through the same MVC async dispatch as storage errors.
            if (!permitted.get()) throw busy();
            try {
                writeArchive(user, detail, response);
                return null;
            } catch (Exception failure) {
                if (response.isCommitted()) {
                    LOG.warn("Archive interrupted traceId={} batchId={} type={}", traceId, batchId,
                            failure.getClass().getSimpleName());
                    throw new IOException("Archive interrupted");
                }
                response.resetBuffer();
                response.setHeader(HttpHeaders.CONTENT_DISPOSITION, null);
                if (failure instanceof ApiException business) throw business;
                LOG.warn("Archive unavailable traceId={} batchId={} type={}", traceId, batchId,
                        failure.getClass().getSimpleName());
                throw new ApiException(SERVICE_UNAVAILABLE, "ARCHIVE_STORAGE_UNAVAILABLE", "图片暂时无法下载，请重试。", null);
            } finally {
                releasePermit.run();
            }
        });
    }

    private synchronized boolean acquire(long user) {
        return downloading.size() < MAX_DOWNLOADS && downloading.add(user);
    }

    private synchronized void release(long user) {
        downloading.remove(user);
    }

    private ApiException busy() {
        rejected.incrementAndGet();
        return new ApiException(TOO_MANY_REQUESTS, "ARCHIVE_BUSY", "下载通道正忙，请稍后重试。", null, 2);
    }

    private void writeArchive(long user, CreationBatches.Detail detail, HttpServletResponse response) throws Exception {
        var objects = db.query("""
                SELECT i.item_index,a.object_key,a.digest
                  FROM creation_batch b JOIN creation_batch_item i ON i.batch_id=b.batch_id
                  JOIN creation_task t ON t.task_id=i.task_id AND t.user_id=b.user_id
                  JOIN asset a ON a.task_id=i.task_id AND a.owner_id=b.user_id AND a.image_index=0
                 WHERE b.batch_id=? AND b.user_id=? AND t.status='SUCCEEDED' ORDER BY i.item_index
                """, (r,n) -> new ObjectRef(r.getInt(1), r.getString(2), r.getBytes(3)), id(detail.batchId()), user);
        if (detail.total() > MAX_IMAGES || objects.size() > MAX_IMAGES) throw tooLarge();
        if (objects.size() != detail.succeeded()) throw new IOException("Missing asset");
        var checked = new ArrayList<CheckedObject>(objects.size());
        long bytes = 0;
        for (var object : objects) {
            long length = store.length(object.key());
            if (length > ImagePayload.MAX_BYTES) throw tooLarge();
            if (length <= 0) throw new IOException("Empty asset");
            bytes += length;
            if (bytes > MAX_IMAGES * (long) ImagePayload.MAX_BYTES) throw tooLarge();
            checked.add(new CheckedObject(object, length));
        }

        ArchiveOutput zip = new ArchiveOutput(response.getOutputStream());
        try {
            for (var entry : checked) {
                var object = entry.object();
                byte[] png = store.readVerified(object.key(), object.digest());
                if (png.length != entry.length()) throw new IOException("Asset size changed");
                if (!response.isCommitted()) {
                    response.setContentType("application/zip");
                    response.setHeader(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=batch-" + detail.batchId() + ".zip");
                    response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
                }
                zip.putNextEntry(new ZipEntry(String.format(Locale.ROOT, "%02d.png", object.index() + 1)));
                zip.write(png);
                zip.closeEntry();
                response.flushBuffer();
            }
            zip.putNextEntry(new ZipEntry("manifest.json"));
            zip.write(json.writeValueAsBytes(detail));
            zip.closeEntry();
            zip.finish();
            response.flushBuffer();
        } finally {
            zip.end();
        }
    }

    private static ApiException tooLarge() {
        return new ApiException(PAYLOAD_TOO_LARGE, "ARCHIVE_TOO_LARGE", "图片超过批次下载大小限制。", null);
    }

    private static final class ArchiveOutput extends ZipOutputStream {
        ArchiveOutput(OutputStream out) {
            super(out);
        }

        void end() {
            // Close only the compressor. A failed transfer must never write the ZIP directory.
            def.end();
        }
    }
}
