package com.lingcanvas.ai.creation;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** Journal only identifiers, never credentials, signed URLs or prompts. */
@Component
class WanReceipts {
    private static final Logger LOG = LoggerFactory.getLogger(WanReceipts.class);
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final Path directory;
    private final ObjectMapper json = new ObjectMapper();

    WanReceipts(JdbcTemplate db, TransactionTemplate transactions,
                @Value("${AI_WAN_RECEIPT_DIR:./data/wan-receipts}") String directory) {
        this.db = db;
        this.directory = Path.of(directory);
        tx = new TransactionTemplate(transactions.getTransactionManager());
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    void save(long attempt, WanClient.Receipt receipt) {
        Path path = directory.resolve(attempt + ".json");
        try {
            Files.createDirectories(directory);
            Files.write(path, json.writeValueAsBytes(receipt), StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE, StandardOpenOption.SYNC);
        } catch (IOException failure) {
            LOG.error("Cannot journal Wan receipt for attempt {}, writing directly to MySQL", attempt);
        }
        persist(attempt, receipt, path);
    }

    private void persist(long attempt, WanClient.Receipt receipt, Path path) {
        for (int i = 1; ; i++) {
            try {
                tx.executeWithoutResult(status -> {
                    db.update("""
                            INSERT INTO wan_receipt(attempt_id,upstream_id,request_id,rejected,not_sent,retry_seconds)
                            VALUES (?,?,?,?,?,?) ON DUPLICATE KEY UPDATE attempt_id=attempt_id
                            """, attempt, receipt.upstream(), receipt.requestId(), receipt.rejected(),receipt.notSent(),receipt.retrySeconds());
                    var stored = db.queryForObject("""
                            SELECT upstream_id,request_id,rejected,not_sent,retry_seconds FROM wan_receipt WHERE attempt_id=?
                            """, (r,n) -> new WanClient.Receipt(r.getString(1),r.getString(2),r.getBoolean(3),
                            r.getBoolean(4),r.getObject(5,Integer.class)), attempt);
                    if (!receipt.equals(stored)) throw new IllegalStateException("Conflicting Wan receipt");
                });
                break;
            } catch (RuntimeException failed) {
                if (i >= 3) throw failed;
            }
        }
        try {
            Files.deleteIfExists(path);
        } catch (IOException error) {
            LOG.warn("Wan receipt already persisted, cleanup pending for {}", attempt);
        }
    }

    void replay() {
        if (!Files.isDirectory(directory)) return;
        try (var files = Files.newDirectoryStream(directory, "*.json")) {
            for (Path path : files) {
                try {
                    String name = path.getFileName().toString();
                    long attempt = Long.parseLong(name.substring(0, name.length()-5));
                    persist(attempt, json.readValue(Files.readAllBytes(path), WanClient.Receipt.class), path);
                } catch (IOException | RuntimeException failed) {
                    LOG.error("Cannot restore Wan receipt {}", path.getFileName());
                }
            }
        } catch (IOException error) {
            LOG.error("Cannot access Wan receipt directory");
        }
    }
}
