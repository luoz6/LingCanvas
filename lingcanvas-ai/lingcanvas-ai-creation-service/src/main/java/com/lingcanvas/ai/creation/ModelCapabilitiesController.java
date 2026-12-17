package com.lingcanvas.ai.creation;

import com.lingcanvas.ai.creation.api.CreationApi;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;

import static com.lingcanvas.ai.trade.Trade.USER;

@CreationApi
class ModelCapabilitiesController {
    private final CreationQuotes quotes;

    ModelCapabilitiesController(CreationQuotes quotes) {
        this.quotes=quotes;
    }

    @GetMapping("/api/models/{modelId}/capabilities")
    ResponseEntity<CreationQuotes.Capabilities> capabilities(@RequestHeader(USER) long user,
                                                               @PathVariable("modelId") String modelId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(quotes.requiredAccess(user,modelId,false).capabilities());
    }
}
