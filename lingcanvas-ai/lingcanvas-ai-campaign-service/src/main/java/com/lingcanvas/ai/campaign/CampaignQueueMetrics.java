package com.lingcanvas.ai.campaign;

import io.micrometer.core.instrument.MeterRegistry;
import java.util.concurrent.RejectedExecutionException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
class CampaignQueueMetrics {
    private static final Logger LOG = LoggerFactory.getLogger(CampaignQueueMetrics.class);
    private final JdbcTemplate db;
    private final CampaignDbBudget budget;
    private final int backlogSeconds;
    private volatile Snapshot snapshot = new Snapshot(0,0,0,0,0);

    private record Snapshot(long queued,long queueAge,long pending,long projectionAge,long paused) {}

    CampaignQueueMetrics(JdbcTemplate db,CampaignDbBudget budget,MeterRegistry meters,
                         @Value("${ai.campaign.projection.block-after-seconds:30}") int backlogSeconds) {
        this.db=db;
        this.budget=budget;
        this.backlogSeconds=backlogSeconds;
        meters.gauge("ai.campaign.intent.queued",this,monitor -> monitor.snapshot.queued());
        meters.gauge("ai.campaign.intent.oldest.seconds",this,monitor -> monitor.snapshot.queueAge());
        meters.gauge("ai.campaign.projection.pending",this,monitor -> monitor.snapshot.pending());
        meters.gauge("ai.campaign.projection.oldest.seconds",this,monitor -> monitor.snapshot.projectionAge());
        meters.gauge("ai.campaign.runtime.paused",this,monitor -> monitor.snapshot.paused());
    }

    @Scheduled(fixedDelayString="${ai.campaign.queue.metrics-ms:5000}",scheduler="campaignQueueScheduler")
    void sample() {
        Snapshot next;
        try {
            next=budget.runWithPermit(CampaignDbBudget.Work.QUEUE,() -> db.queryForObject("""
                    SELECT
                        (SELECT COUNT(*) FROM campaign_intent WHERE state='QUEUED'),
                        (SELECT COALESCE(TIMESTAMPDIFF(SECOND,MIN(accepted_at),UTC_TIMESTAMP(3)),0)
                           FROM campaign_intent WHERE state='QUEUED'),
                        (SELECT COUNT(*) FROM campaign_projection_task WHERE state IN ('PENDING','RUNNING')),
                        (SELECT COALESCE(TIMESTAMPDIFF(SECOND,MIN(created_at),UTC_TIMESTAMP(3)),0)
                           FROM campaign_projection_task WHERE state IN ('PENDING','RUNNING')),
                        (SELECT COUNT(*) FROM campaign_runtime WHERE mode='REDIS_MQ' AND state='PAUSED')
                    """,(r,i) -> new Snapshot(r.getLong(1),r.getLong(2),r.getLong(3),r.getLong(4),r.getLong(5))));
        } catch (RejectedExecutionException busy) {
            return;
        }
        if (next.projectionAge()>=backlogSeconds && snapshot.projectionAge()<backlogSeconds) {
            LOG.warn("Campaign projection backlog reached admission threshold oldestSeconds={} pending={}",
                    next.projectionAge(),next.pending());
        }
        snapshot=next;
    }
}
