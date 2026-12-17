package com.lingcanvas.ai.outbox;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import static org.mockito.Mockito.mock;

public final class CampaignOutboxFixture {
    private CampaignOutboxFixture() {}

    public static LocalEvents create(JdbcTemplate db,ObjectMapper json,TransactionTemplate tx) {
        return new LocalEvents(db,json,mock(OutboxRelay.class),tx);
    }
}
