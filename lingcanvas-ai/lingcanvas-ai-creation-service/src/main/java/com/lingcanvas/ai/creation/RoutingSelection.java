package com.lingcanvas.ai.creation;

import com.lingcanvas.ai.creation.api.ApiException;
import java.util.Map;

import static org.springframework.http.HttpStatus.BAD_REQUEST;
import static org.springframework.http.HttpStatus.CONFLICT;

record RoutingSelection(RoutingPolicy policy,String capabilityVersion) {
    static RoutingSelection parse(String policy,String version) {
        RoutingPolicy selected=RoutingPolicy.FIXED;
        if (policy!=null) {
            try {
                selected=RoutingPolicy.valueOf(policy);
            } catch (IllegalArgumentException invalid) {
                throw new ApiException(BAD_REQUEST,"INVALID_ARGUMENT","选路策略无效。",null);
            }
        }
        if ((version==null && selected!=RoutingPolicy.FIXED) || (version!=null && !version.matches("[a-f0-9]{64}"))) {
            throw new ApiException(BAD_REQUEST,"INVALID_ARGUMENT","请使用有效的模型能力版本。",null);
        }
        return new RoutingSelection(selected,version);
    }

    void validate(CreationQuotes.Capabilities capabilities) {
        if (capabilityVersion==null && policy==RoutingPolicy.FIXED && !capabilities.strategies().contains(policy)) {
            throw new org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.NOT_FOUND,"MODEL_UNAVAILABLE");
        }
        if ((capabilityVersion!=null && !capabilityVersion.equals(capabilities.capabilityVersion()))
                || !capabilities.strategies().contains(policy)) {
            throw new ApiException(CONFLICT,"CAPABILITY_CHANGED","模型能力已更新，请核对选路策略后重新确认。",
                    Map.of("capabilities",capabilities));
        }
    }
}
