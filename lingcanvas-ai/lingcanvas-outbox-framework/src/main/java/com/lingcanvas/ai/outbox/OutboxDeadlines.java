package com.lingcanvas.ai.outbox;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/** Resolves immutable send deadlines from committed business records in the producer's database. */
@FunctionalInterface
public interface OutboxDeadlines {
    record Key(String topic, String businessId) {}
    record Resolution(LocalDateTime deadline, boolean missingBusiness) {}

    Map<Key, Resolution> find(List<Key> keys);
}
