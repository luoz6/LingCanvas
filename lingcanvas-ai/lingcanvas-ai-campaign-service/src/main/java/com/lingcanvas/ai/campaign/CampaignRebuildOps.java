package com.lingcanvas.ai.campaign;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import static com.lingcanvas.ai.trade.Trade.id;
import static org.springframework.http.HttpStatus.BAD_REQUEST;
import static org.springframework.http.HttpStatus.FORBIDDEN;

@RestController
@RequestMapping("/internal/campaign-queue/{campaignId}")
class CampaignRebuildOps {
    private static final String KEY="X-Campaign-Ops-Key";
    private final CampaignRebuild rebuild;
    private final byte[] secret;

    CampaignRebuildOps(CampaignRebuild rebuild,@Value("${AI_CAMPAIGN_OPS_KEY:}") String key) {
        this.rebuild=rebuild;
        secret=key.getBytes(StandardCharsets.UTF_8);
    }

    record Operation(String expectedEpoch,String expectedVersion,String operator,String reason) {}
    private enum Action { PAUSE, REBUILD, RECONCILE_COUNT }

    @GetMapping("/rebuild")
    CampaignRebuild.Status status(@PathVariable("campaignId") String campaign,
                                   @RequestHeader(name=KEY,defaultValue="") String key) {
        authorize(key);
        return rebuild.status(id(campaign));
    }

    @PostMapping("/pause")
    CampaignRebuild.Status pause(@PathVariable("campaignId") String campaign,@RequestBody Operation operation,
                                  @RequestHeader(name=KEY,defaultValue="") String key) {
        return request(campaign,operation,key,Action.PAUSE);
    }

    @PostMapping("/rebuild")
    CampaignRebuild.Status rebuild(@PathVariable("campaignId") String campaign,@RequestBody Operation operation,
                                    @RequestHeader(name=KEY,defaultValue="") String key) {
        return request(campaign,operation,key,Action.REBUILD);
    }

    @PostMapping("/reconcile-queue-count")
    CampaignRebuild.Status reconcileQueueCount(@PathVariable("campaignId") String campaign,@RequestBody Operation operation,
                                                @RequestHeader(name=KEY,defaultValue="") String key) {
        return request(campaign,operation,key,Action.RECONCILE_COUNT);
    }

    private CampaignRebuild.Status request(String campaign,Operation operation,String key,Action action) {
        authorize(key);
        if (operation==null || operation.expectedVersion()==null || !operation.expectedVersion().matches("0|[1-9][0-9]{0,18}")
                || !validText(operation.operator(),96) || !validText(operation.reason(),256)) {
            throw new ResponseStatusException(BAD_REQUEST,"INVALID_CAMPAIGN_OPERATION");
        }
        long number=id(campaign);
        long epoch=id(operation.expectedEpoch());
        long version;
        try {
            version=Long.parseLong(operation.expectedVersion());
        } catch (NumberFormatException invalid) {
            throw new ResponseStatusException(BAD_REQUEST,"INVALID_CAMPAIGN_OPERATION");
        }
        String operator=operation.operator().strip(),reason=operation.reason().strip();
        if (action==Action.RECONCILE_COUNT) rebuild.reconcileQueueCount(number,epoch,version,operator,reason);
        else rebuild.request(number,epoch,version,operator,reason,action==Action.REBUILD);
        return rebuild.status(number);
    }

    private void authorize(String key) {
        if (secret.length==0 || !MessageDigest.isEqual(secret,key.getBytes(StandardCharsets.UTF_8))) {
            throw new ResponseStatusException(FORBIDDEN,"CAMPAIGN_OPERATIONS_DISABLED_OR_FORBIDDEN");
        }
    }

    private static boolean validText(String value,int max) {
        return value!=null && !value.isBlank() && value.length()<=max && value.chars().noneMatch(Character::isISOControl);
    }
}
