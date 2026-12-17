package com.lingcanvas.ai.creation;

import com.lingcanvas.ai.creation.api.ApiException;
import com.lingcanvas.ai.creation.api.CreationApi;
import com.lingcanvas.ai.creation.ops.OpsRoles;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import static com.lingcanvas.ai.trade.Trade.USER;
import static com.lingcanvas.ai.trade.Trade.id;
import static org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE;

@CreationApi
@RestController
class OpsReviewController {
    private static final String ROOT = "/api/ops/reviews";
    private final OpsRoles roles;
    private final OpsReviewQueries queries;
    private final OpsReviewCommands commands;
    private final PrivateAssetStore store;
    private final AssetController assets;

    OpsReviewController(OpsRoles roles,OpsReviewQueries queries,OpsReviewCommands commands,
                        PrivateAssetStore store,AssetController assets) {
        this.roles=roles;
        this.queries=queries;
        this.commands=commands;
        this.store=store;
        this.assets=assets;
    }

    @GetMapping(ROOT)
    ResponseEntity<OpsReviewQueries.Page> list(@RequestHeader(USER) long user,
            @RequestParam(name="kind",defaultValue="ASSET") OpsReviewQueries.Kind kind,
            @RequestParam(name="status",defaultValue="PENDING") String status,
            @RequestParam(name="cursor",required=false) String cursor,
            @RequestParam(name="limit",defaultValue="20") int limit) {
        roles.requireReviewer(user);
        return noStore(queries.pending(user,kind,status,cursor,limit));
    }

    @GetMapping(ROOT+"/{kind}/{id}")
    ResponseEntity<OpsReviewQueries.Detail> detail(@RequestHeader(USER) long user,
            @PathVariable("kind") OpsReviewQueries.Kind kind,@PathVariable("id") String target) {
        roles.requireReviewer(user);
        var detail = queries.detail(kind,id(target),commands.enabled());
        roles.requireReviewer(user);
        return noStore(detail);
    }

    @GetMapping(ROOT+"/{kind}/{id}/image")
    ResponseEntity<byte[]> image(@RequestHeader(USER) long user,@PathVariable("kind") OpsReviewQueries.Kind kind,
            @PathVariable("id") String target,@RequestParam("version") long version) {
        roles.requireReviewer(user);
        long targetId = id(target);
        var object = queries.image(kind,targetId,version);
        byte[] bytes;
        try {
            bytes = store.readVerified(object.key(),object.digest());
        } catch (Exception unavailable) {
            throw new ApiException(SERVICE_UNAVAILABLE,"REVIEW_IMAGE_UNAVAILABLE","审核图片暂时无法读取。",null);
        } finally {
            // Authorization may change while storage is reading the object.
            roles.requireReviewer(user);
            queries.image(kind,targetId,version);
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(MediaType.IMAGE_PNG)
                .header("X-Content-Type-Options","nosniff").body(bytes);
    }

    @PostMapping(ROOT+"/{kind}/{id}/decision")
    ResponseEntity<OpsWrites.Result> decide(@RequestHeader(USER) long user,
            @PathVariable("kind") OpsReviewQueries.Kind kind,@PathVariable("id") String target,
            @RequestHeader(name="Idempotency-Key",required=false) String key,
            @RequestBody OpsReviewCommands.Input input) {
        return noStore(commands.decide(user,kind,id(target),key,input));
    }

    @PostMapping("/api/assets/{id}/sharing/resubmit")
    ResponseEntity<AssetController.Sharing> resubmit(@RequestHeader(USER) long user,
            @PathVariable("id") String target,@RequestBody AssetController.Appeal input) {
        return assets.resubmit(user,target,input);
    }

    private static <T> ResponseEntity<T> noStore(T body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }
}
