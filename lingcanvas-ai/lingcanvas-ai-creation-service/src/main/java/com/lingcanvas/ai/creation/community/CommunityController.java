package com.lingcanvas.ai.creation.community;

import com.lingcanvas.ai.creation.api.ApiException;
import com.lingcanvas.ai.creation.api.CreationApi;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import static com.lingcanvas.ai.trade.Trade.USER;
import static org.springframework.http.HttpStatus.FORBIDDEN;

@CreationApi
class CommunityController {
    private final CommunityPosts posts;
    private final byte[] reviewerKey;

    CommunityController(CommunityPosts posts, @Value("${AI_ASSET_REVIEW_KEY:}") String reviewerKey) {
        if (!reviewerKey.isEmpty() && (reviewerKey.isBlank() || reviewerKey.length() < 32)) {
            throw new IllegalArgumentException("Post review key must contain at least 32 characters");
        }
        this.posts = posts;
        this.reviewerKey = reviewerKey.getBytes(StandardCharsets.UTF_8);
    }

    @GetMapping("/api/assets/{assetId}/post")
    ResponseEntity<CommunityPosts.Owner> owned(@RequestHeader(USER) long user, @PathVariable("assetId") String asset) {
        return response(posts.owned(user,asset));
    }

    @PutMapping("/api/assets/{assetId}/post")
    ResponseEntity<CommunityPosts.Owner> configure(@RequestHeader(USER) long user, @PathVariable("assetId") String asset,
                                                   @RequestBody CommunityPosts.Input input) {
        return response(posts.configure(user,asset,input));
    }

    @GetMapping("/internal/post-reviews")
    ResponseEntity<CommunityPosts.ReviewPage> pending(@RequestHeader(name="X-Asset-Review-Key",required=false) String key) {
        requireReviewer(key);
        return response(posts.pending());
    }

    @GetMapping("/internal/post-reviews/{postId}")
    ResponseEntity<CommunityPosts.Review> review(@RequestHeader(name="X-Asset-Review-Key",required=false) String key,
                                                @PathVariable("postId") String post) {
        requireReviewer(key);
        return response(posts.review(post));
    }

    @PostMapping("/internal/post-reviews/{postId}/decision")
    ResponseEntity<CommunityPosts.Owner> decide(@RequestHeader(name="X-Asset-Review-Key",required=false) String key,
                                                @PathVariable("postId") String post, @RequestBody CommunityPosts.Decision input) {
        requireReviewer(key);
        return response(posts.decide(post,input));
    }

    private void requireReviewer(String supplied) {
        if (reviewerKey.length == 0 || supplied == null
                || !MessageDigest.isEqual(reviewerKey,supplied.getBytes(StandardCharsets.UTF_8))) {
            throw new ApiException(FORBIDDEN,"REVIEW_DENIED","没有审核权限。",null);
        }
    }

    private static <T> ResponseEntity<T> response(T body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }
}
