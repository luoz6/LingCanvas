package com.lingcanvas.ai.creation;

import com.lingcanvas.ai.creation.api.ApiException;
import com.lingcanvas.ai.creation.api.CreationApi;
import com.lingcanvas.ai.creation.community.CommunityPosts;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;

import static com.lingcanvas.ai.trade.Trade.id;
import static org.springframework.http.HttpStatus.*;

@CreationApi
class PostReviewImageController {
    private record Stored(String key, byte[] digest) {}
    private final CommunityPosts posts;
    private final JdbcTemplate db;
    private final PrivateAssetStore store;
    private final byte[] reviewKey;

    PostReviewImageController(CommunityPosts posts, JdbcTemplate db, PrivateAssetStore store,
                             @Value("${AI_ASSET_REVIEW_KEY:}") String key) {
        this.posts = posts;
        this.db = db;
        this.store = store;
        this.reviewKey = key.getBytes(StandardCharsets.UTF_8);
    }

    @GetMapping("/internal/post-reviews/{postId}/image")
    ResponseEntity<byte[]> image(@RequestHeader(name="X-Asset-Review-Key",required=false) String key,
                                @PathVariable("postId") String postId, @RequestParam("revision") long revision) {
        if (reviewKey.length < 32 || key == null || !MessageDigest.isEqual(reviewKey,key.getBytes(StandardCharsets.UTF_8))) {
            throw new ApiException(FORBIDDEN,"REVIEW_DENIED","没有审核权限。",null);
        }
        requireRevision(postId,revision);
        var object = db.query("""
                SELECT a.object_key,a.digest FROM community_post p JOIN asset a ON a.asset_id=p.asset_id WHERE p.post_id=?
                """,(r,n) -> new Stored(r.getString(1),r.getBytes(2)),id(postId)).stream().findFirst()
                .orElseThrow(() -> new ApiException(NOT_FOUND,"POST_NOT_FOUND","未找到该作品。",null));
        try {
            byte[] image = store.readVerified(object.key(),object.digest());
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(MediaType.IMAGE_PNG)
                    .header("X-Content-Type-Options","nosniff").body(image);
        } catch (Exception unavailable) {
            throw new ApiException(SERVICE_UNAVAILABLE,"REVIEW_IMAGE_UNAVAILABLE","审核图片暂时无法读取。",null);
        } finally {
            // Recheck after object I/O, with no connection held while reading the image.
            requireRevision(postId,revision);
        }
    }

    private void requireRevision(String postId, long revision) {
        if (posts.review(postId).revision() != revision) {
            throw new ApiException(CONFLICT,"VERSION_CONFLICT","待审修订已变更，请重新读取。",null);
        }
    }
}
