package com.lingcanvas.ai.creation;

import com.lingcanvas.ai.creation.api.CreationApi;
import com.lingcanvas.ai.creation.ops.OpsRoles;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import static com.lingcanvas.ai.trade.Trade.USER;
import static com.lingcanvas.ai.trade.Trade.id;

@CreationApi
@RestController
@RequestMapping("/api/ops")
class OpsChannelsController {
    private final OpsChannels channels;
    private final OpsRoles roles;

    OpsChannelsController(OpsChannels channels,OpsRoles roles) {
        this.channels=channels;
        this.roles=roles;
    }

    @GetMapping("/channels")
    ResponseEntity<OpsChannels.Listing> list(@RequestHeader(USER) long actor) {
        roles.requireViewer(actor);
        return noStore(channels.list());
    }

    @PutMapping("/channels/{id}")
    ResponseEntity<OpsWrites.Result> channel(@RequestHeader(USER) long actor,@PathVariable("id") String provider,
            @RequestHeader(name="Idempotency-Key",required=false) String key,@RequestBody OpsChannels.ChannelInput input) {
        return noStore(channels.configure(actor,id(provider),key,input));
    }

    @PostMapping("/models/{id}/prices")
    ResponseEntity<OpsWrites.Result> price(@RequestHeader(USER) long actor,@PathVariable("id") String model,
            @RequestHeader(name="Idempotency-Key",required=false) String key,@RequestBody OpsChannels.PriceInput input) {
        return noStore(channels.price(actor,id(model),key,input));
    }

    private static <T> ResponseEntity<T> noStore(T body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }
}
