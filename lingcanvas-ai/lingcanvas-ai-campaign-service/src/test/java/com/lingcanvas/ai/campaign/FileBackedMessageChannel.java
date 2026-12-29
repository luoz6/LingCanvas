package com.lingcanvas.ai.campaign;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import org.apache.rocketmq.client.apis.message.MessageId;
import org.apache.rocketmq.client.apis.message.MessageView;

/**
 * Cross-process, crash-durable persistent message queue for Stage A04 isolated kill/restart tests.
 * Uses OS file locks + atomic state rewrites and appends durable delivery/ACK audit logs so external
 * process termination (SIGKILL / TerminateProcess) preserves exact ACK and redelivery boundaries.
 */
final class FileBackedMessageChannel implements CampaignConfirmation.MessageChannel {
    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();
    private static final ConcurrentHashMap<Path, Object> JVM_LOCKS = new ConcurrentHashMap<>();

    record SeedMessage(String eventId, String topic, String bizId, String payload, long bornTimestamp,
                       int initialDeliveryAttempt, Map<String, String> properties) {
        SeedMessage(String eventId, String topic, String bizId, String payload, long bornTimestamp) {
            this(eventId, topic, bizId, payload, bornTimestamp, 0, Map.of());
        }
    }

    record StoredMessage(
            String eventId,
            String topic,
            String bizId,
            String payload,
            long bornTimestamp,
            int deliveryAttempt,
            long invisibleUntilMs,
            boolean acked,
            long ackedByPid,
            String ackedAtUtc,
            Map<String, String> properties
    ) {}

    record DeliveryAudit(String kind, long pid, String eventId, int attempt, String timestampUtc) {}

    record QueueSnapshot(List<StoredMessage> messages, List<DeliveryAudit> auditLog) {
        long ackedCount() {
            return messages.stream().filter(StoredMessage::acked).count();
        }

        long unackedCount() {
            return messages.stream().filter(m -> !m.acked()).count();
        }

        Map<String, Integer> deliveryCounts() {
            var counts = new LinkedHashMap<String, Integer>();
            for (var m : messages) counts.put(m.eventId(), 0);
            for (var log : auditLog) {
                if ("DELIVER".equals(log.kind())) counts.merge(log.eventId(), 1, Integer::sum);
            }
            return counts;
        }
    }

    private final Path dir;
    private final Path stateFile;
    private final Path lockFile;
    private final Path auditFile;
    private final long invisibleMs;
    private final long ownerPid;
    private volatile boolean failRenewal;
    private volatile boolean closed;

    FileBackedMessageChannel(Path dir, long invisibleMs) throws IOException {
        this.dir = dir;
        Files.createDirectories(dir);
        this.stateFile = dir.resolve("queue-state.json");
        this.lockFile = dir.resolve("queue.lock");
        this.auditFile = dir.resolve("deliveries.jsonl");
        this.invisibleMs = invisibleMs;
        this.ownerPid = ProcessHandle.current().pid();
    }

    void setFailRenewal(boolean failRenewal) { this.failRenewal = failRenewal; }

    static void seed(Path dir, List<SeedMessage> items) throws IOException {
        Files.createDirectories(dir);
        var stored = new ArrayList<StoredMessage>(items.size());
        for (var item : items) {
            stored.add(new StoredMessage(
                    item.eventId(), item.topic(), item.bizId(), item.payload(),
                    item.bornTimestamp(), item.initialDeliveryAttempt(), 0L, false, 0L, null,
                    item.properties() == null ? Map.of() : Map.copyOf(item.properties())));
        }
        Path state = dir.resolve("queue-state.json");
        writeAtomically(state, JSON.writerWithDefaultPrettyPrinter().writeValueAsBytes(stored));
    }

    void appendSeeds(List<SeedMessage> extra) throws IOException {
        withLock(() -> {
            var items = readState();
            for (var item : extra) {
                items.add(new StoredMessage(
                        item.eventId(), item.topic(), item.bizId(), item.payload(),
                        item.bornTimestamp(), item.initialDeliveryAttempt(), 0L, false, 0L, null,
                        item.properties() == null ? Map.of() : Map.copyOf(item.properties())));
            }
            writeState(items);
            return null;
        });
    }

    @Override
    public List<MessageView> receive(int maxMessageNum, Duration invisibleDuration) {
        if (closed) return List.of();
        try {
            List<MessageView> batch = withLock(() -> {
                var items = readState();
                long now = System.currentTimeMillis();
                var leased = new ArrayList<MessageView>();
                var audits = new ArrayList<DeliveryAudit>();
                boolean mutated = false;
                for (int i = 0; i < items.size() && leased.size() < maxMessageNum; i++) {
                    var item = items.get(i);
                    if (!item.acked() && item.invisibleUntilMs() <= now) {
                        int attempt = item.deliveryAttempt() + 1;
                        long until = now + invisibleMs;
                        var updated = new StoredMessage(
                                item.eventId(), item.topic(), item.bizId(), item.payload(),
                                item.bornTimestamp(), attempt, until, false, 0L, null,
                                item.properties() == null ? Map.of() : item.properties());
                        items.set(i, updated);
                        leased.add(new FileMessageView(updated));
                        audits.add(new DeliveryAudit("DELIVER", ownerPid, item.eventId(), attempt, Instant.now().toString()));
                        mutated = true;
                    }
                }
                if (mutated) {
                    writeState(items);
                    appendAudit(audits);
                }
                return leased;
            });
            if (batch.isEmpty() && !closed) {
                try { Thread.sleep(50); } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            }
            return batch;
        } catch (IOException io) {
            throw new IllegalStateException("Queue receive failed", io);
        }
    }

    @Override
    public CompletableFuture<Void> ackAsync(MessageView view) {
        String eventId = view.getMessageId().toString();
        try {
            withLock(() -> {
                var items = readState();
                boolean mutated = false;
                for (int i = 0; i < items.size(); i++) {
                    var item = items.get(i);
                    if (item.eventId().equals(eventId) && !item.acked()) {
                        items.set(i, new StoredMessage(
                                item.eventId(), item.topic(), item.bizId(), item.payload(),
                                item.bornTimestamp(), item.deliveryAttempt(), item.invisibleUntilMs(),
                                true, ownerPid, Instant.now().toString(),
                                item.properties() == null ? Map.of() : item.properties()));
                        mutated = true;
                        break;
                    }
                }
                if (mutated) {
                    writeState(items);
                    appendAudit(List.of(new DeliveryAudit("ACK", ownerPid, eventId, view.getDeliveryAttempt(), Instant.now().toString())));
                }
                return null;
            });
            return CompletableFuture.completedFuture(null);
        } catch (IOException io) {
            return CompletableFuture.failedFuture(io);
        }
    }

    @Override
    public CompletableFuture<Void> changeInvisibleDurationAsync(MessageView view, Duration invisibleDuration) {
        if (failRenewal) {
            return CompletableFuture.failedFuture(new IOException("Simulated invisible window renewal failure"));
        }
        String eventId = view.getMessageId().toString();
        try {
            withLock(() -> {
                var items = readState();
                long until = System.currentTimeMillis() + invisibleDuration.toMillis();
                for (int i = 0; i < items.size(); i++) {
                    var item = items.get(i);
                    if (item.eventId().equals(eventId) && !item.acked()) {
                        items.set(i, new StoredMessage(
                                item.eventId(), item.topic(), item.bizId(), item.payload(),
                                item.bornTimestamp(), item.deliveryAttempt(), until, false, 0L, null,
                                item.properties() == null ? Map.of() : item.properties()));
                        break;
                    }
                }
                writeState(items);
                return null;
            });
            return CompletableFuture.completedFuture(null);
        } catch (IOException io) {
            return CompletableFuture.failedFuture(io);
        }
    }

    QueueSnapshot snapshot() throws IOException {
        return withLock(() -> {
            var items = readState();
            var logs = new ArrayList<DeliveryAudit>();
            if (Files.exists(auditFile)) {
                for (String line : Files.readAllLines(auditFile, StandardCharsets.UTF_8)) {
                    if (!line.isBlank()) logs.add(JSON.readValue(line, DeliveryAudit.class));
                }
            }
            return new QueueSnapshot(List.copyOf(items), List.copyOf(logs));
        });
    }

    @Override
    public void close() {
        closed = true;
    }

    static void deleteTree(Path root) {
        if (root == null || !Files.exists(root)) return;
        try (var walk = Files.walk(root)) {
            walk.sorted(Comparator.reverseOrder()).forEach(path -> {
                try { Files.deleteIfExists(path); } catch (IOException ignored) {}
            });
        } catch (IOException ignored) {}
    }

    private interface IoCallable<T> {
        T call() throws IOException;
    }

    private <T> T withLock(IoCallable<T> action) throws IOException {
        Object monitor = JVM_LOCKS.computeIfAbsent(lockFile.toAbsolutePath().normalize(), k -> new Object());
        synchronized (monitor) {
            try (FileChannel lockChannel = FileChannel.open(lockFile,
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                 FileLock ignored = lockChannel.lock()) {
                return action.call();
            }
        }
    }

    private List<StoredMessage> readState() throws IOException {
        if (!Files.exists(stateFile)) return new ArrayList<>();
        return new ArrayList<>(JSON.readValue(Files.readAllBytes(stateFile), new TypeReference<List<StoredMessage>>() {}));
    }

    private void writeState(List<StoredMessage> items) throws IOException {
        writeAtomically(stateFile, JSON.writerWithDefaultPrettyPrinter().writeValueAsBytes(items));
    }

    private void appendAudit(List<DeliveryAudit> entries) throws IOException {
        var sb = new StringBuilder();
        for (var entry : entries) {
            sb.append(JSON.writeValueAsString(entry)).append('\n');
        }
        Files.writeString(auditFile, sb.toString(), StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    private static void writeAtomically(Path target, byte[] bytes) throws IOException {
        Path tmp = target.resolveSibling(target.getFileName() + "." + ProcessHandle.current().pid() + ".tmp");
        Files.write(tmp, bytes, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
        try {
            Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException fallback) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static final class FileMessageView implements MessageView {
        private final StoredMessage stored;
        private final MessageId id;

        FileMessageView(StoredMessage stored) {
            this.stored = stored;
            this.id = new MessageId() {
                @Override public String getVersion() { return "v1"; }
                @Override public String toString() { return stored.eventId(); }
            };
        }

        @Override public MessageId getMessageId() { return id; }
        @Override public String getTopic() { return stored.topic(); }
        @Override public ByteBuffer getBody() { return ByteBuffer.wrap(stored.payload().getBytes(StandardCharsets.UTF_8)); }
        @Override public Map<String, String> getProperties() { return stored.properties() == null ? Map.of() : stored.properties(); }
        @Override public Optional<String> getTag() { return Optional.empty(); }
        @Override public Collection<String> getKeys() { return List.of(stored.bizId()); }
        @Override public Optional<String> getMessageGroup() { return Optional.empty(); }
        @Override public Optional<Long> getDeliveryTimestamp() { return Optional.empty(); }
        @Override public String getBornHost() { return "127.0.0.1"; }
        @Override public long getBornTimestamp() { return stored.bornTimestamp(); }
        @Override public int getDeliveryAttempt() { return stored.deliveryAttempt(); }
    }
}
