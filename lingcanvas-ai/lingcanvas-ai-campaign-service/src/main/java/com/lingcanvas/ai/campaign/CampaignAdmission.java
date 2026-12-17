package com.lingcanvas.ai.campaign;

import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import static org.springframework.http.HttpStatus.*;

@Component
class CampaignAdmission {
    private static final DefaultRedisScript<Long> BUCKET = bucket();
    private final StringRedisTemplate redis;
    private final String rate;
    private final String capacity;

    private static DefaultRedisScript<Long> bucket() {
        var script = new DefaultRedisScript<Long>();
        script.setLocation(new ClassPathResource("campaign-admission.lua"));
        script.setResultType(Long.class);
        return script;
    }

    CampaignAdmission(StringRedisTemplate redis,
                      @Value("${AI_CAMPAIGN_RATE:50}") int rate,
                      @Value("${AI_CAMPAIGN_BURST:100}") int capacity) {
        if (rate < 1 || rate > 1_000_000 || capacity < 1 || capacity > 1_000_000) {
            throw new IllegalArgumentException("Campaign rate and burst must be between 1 and 1000000");
        }
        this.redis=redis;
        this.rate=Integer.toString(rate);
        this.capacity=Integer.toString(capacity);
    }

    void take(long campaign) {
        Long allowed;
        try {
            allowed=redis.execute(BUCKET,List.of("lingcanvas:campaign:admission:"+campaign),rate,capacity);
        } catch (DataAccessException unavailable) {
            throw new ResponseStatusException(SERVICE_UNAVAILABLE,"CAMPAIGN_ADMISSION_UNAVAILABLE",unavailable);
        }
        if (allowed==null) throw new ResponseStatusException(SERVICE_UNAVAILABLE,"CAMPAIGN_ADMISSION_UNAVAILABLE");
        if (allowed==0L) throw new ResponseStatusException(TOO_MANY_REQUESTS,"CAMPAIGN_BUSY");
    }
}
