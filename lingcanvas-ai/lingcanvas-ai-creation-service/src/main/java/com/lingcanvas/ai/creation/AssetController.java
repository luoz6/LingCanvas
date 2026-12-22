package com.lingcanvas.ai.creation;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.lingcanvas.ai.creation.api.ApiException;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.server.ResponseStatusException;

import static com.lingcanvas.ai.trade.Trade.USER;
import static com.lingcanvas.ai.trade.Trade.id;
import static org.springframework.http.HttpStatus.*;

@RestController
class AssetController {
    private static final Pattern SHARE_TOKEN = Pattern.compile(
            "[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}");
    private static final String PUBLIC_LINK = "/api/shared-assets/";
    private static final String SHARED_IMAGE = PUBLIC_LINK+"{token}";
    private static final String PRIVATE_IMAGE = "/api/assets/{assetId}";
    private static final String REVIEW_IMAGE = "/internal/asset-reviews/{assetId}/image";
    private static final String REVIEW_HEADER = "X-Asset-Review-Key";
    private static final String PUBLISHED = "visibility='PUBLIC' AND audit_status='APPROVED' AND share_token IS NOT NULL";
    private static final int FAVORITES_PAGE_SIZE = 50;

    record Sharing(String assetId, long version, String auditStatus, String visibility, String sharePath,
                   @JsonInclude(JsonInclude.Include.NON_NULL) String publicReason,
                   @JsonInclude(JsonInclude.Include.NON_NULL) Boolean canAppeal,
                   boolean directPublish) {}
    record Version(Long version) {}
    record Appeal(Long version, @JsonDeserialize(using = CreationTaskController.StrictText.class) String appeal) {}
    record ReviewItem(String assetId, long version, LocalDateTime submittedAt) {}
    record SavedFavorite(String assetId) {}
    record Favorite(String assetId, String sharePath, Instant savedAt) {}
    record FavoritesPage(List<Favorite> items, String nextBefore) {}
    record Decision(Long version,
                    @JsonDeserialize(using = CreationTaskController.StrictText.class) String outcome,
                    @JsonDeserialize(using = CreationTaskController.StrictText.class) String reviewer,
                    @JsonDeserialize(using = CreationTaskController.StrictText.class) String note) {}
    private record Stored(String key, byte[] digest) {}
    private record ReviewObject(Stored object, long version) {}
    private record FavoriteRow(String id, Favorite item) {}

    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final PrivateAssetStore store;
    private final byte[] reviewKey;
    private final AssetPublication publication;

    AssetController(JdbcTemplate db, TransactionTemplate tx, PrivateAssetStore store,
                    @Value("${AI_ASSET_REVIEW_KEY:}") String reviewKey, AssetPublication publication) {
        if (!reviewKey.isEmpty() && (reviewKey.length()<32 || reviewKey.isBlank())) {
            throw new IllegalArgumentException("Asset review key must contain at least 32 characters");
        }
        this.db = db;
        this.tx = tx;
        this.store = store;
        this.reviewKey = reviewKey.getBytes(StandardCharsets.UTF_8);
        this.publication = publication;
    }

    @GetMapping(PRIVATE_IMAGE)
    ResponseEntity<byte[]> download(@RequestHeader(USER) long user, @PathVariable("assetId") String assetId) {
        var object = stored("SELECT object_key,digest FROM asset WHERE asset_id=? AND owner_id=?",id(assetId),user);
        return png(read(object),"attachment");
    }

    @GetMapping("/api/assets/{assetId}/sharing")
    ResponseEntity<Sharing> sharing(@RequestHeader(USER) long user, @PathVariable("assetId") String assetId) {
        return response(owned(id(assetId),user,false));
    }

    ResponseEntity<Sharing> resubmit(long user, String assetId, Appeal input) {
        if (input.appeal()==null || input.appeal().strip().length()<2 || input.appeal().strip().length()>500) {
            throw new ApiException(BAD_REQUEST,"INVALID_APPEAL","请填写 2 至 500 字的复核说明。",null);
        }
        long asset = id(assetId), version = validVersion(input.version());
        return response(tx.execute(status -> {
            AssetModeration.appeal(db,asset,user,version,input.appeal().strip());
            return owned(asset,user,false);
        }));
    }

    @PostMapping("/api/assets/{assetId}/sharing/submit")
    ResponseEntity<Sharing> submit(@RequestHeader(USER) long user, @PathVariable("assetId") String assetId,
                                   @RequestBody Version input) {
        long asset = id(assetId);
        return response(tx.execute(status -> {
            var current = owned(asset,user,true);
            requireVersion(input.version(),current.version());
            if (!"UNREVIEWED".equals(current.auditStatus()) || !"PRIVATE".equals(current.visibility())) {
                throw new ResponseStatusException(CONFLICT,"ASSET_NOT_SUBMITTABLE");
            }
            db.update("""
                    UPDATE asset SET audit_status='PENDING',submitted_at=UTC_TIMESTAMP(3),share_version=share_version+1
                     WHERE asset_id=?
                    """,asset);
            return owned(asset,user,false);
        }));
    }

    @PostMapping("/api/assets/{assetId}/sharing/publish")
    ResponseEntity<Sharing> publish(@RequestHeader(USER) long user, @PathVariable("assetId") String assetId,
                                    @RequestBody Version input) {
        long asset = id(assetId);
        return response(tx.execute(status -> {
            var current = owned(asset,user,true);
            requireVersion(input.version(),current.version());
            if (!publication.publishLocked(db,asset)) {
                throw new ResponseStatusException(CONFLICT,"ASSET_NOT_PUBLISHABLE");
            }
            return owned(asset,user,false);
        }));
    }

    @PostMapping("/api/assets/{assetId}/sharing/withdraw")
    ResponseEntity<Sharing> withdraw(@RequestHeader(USER) long user, @PathVariable("assetId") String assetId,
                                     @RequestBody Version input) {
        long asset = id(assetId);
        return response(tx.execute(status -> {
            var current = owned(asset,user,true);
            requireVersion(input.version(),current.version());
            if (!"PUBLIC".equals(current.visibility())) {
                throw new ResponseStatusException(CONFLICT,"ASSET_NOT_PUBLISHED");
            }
            db.update("""
                    UPDATE asset SET visibility='PRIVATE',share_token=NULL,share_version=share_version+1 WHERE asset_id=?
                    """,asset);
            // The asset row is locked before the post row in every authorization transition.
            com.lingcanvas.ai.creation.community.CommunityPosts.hideLocked(db,asset);
            return owned(asset,user,false);
        }));
    }

    @GetMapping(SHARED_IMAGE)
    ResponseEntity<byte[]> shared(@PathVariable("token") String token) {
        requireShareToken(token);
        var object = stored("""
                SELECT object_key,digest FROM asset WHERE share_token=? AND %s
                """.formatted(PUBLISHED),token);
        try {
            return png(read(object),"inline");
        } finally {
            // A withdrawal committed during object I/O takes precedence over its result.
            requireActiveShare(token);
        }
    }

    private void requireActiveShare(String token) {
        if (!Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM asset WHERE share_token=? AND %s)
                """.formatted(PUBLISHED),Boolean.class,token))) throw notFound();
    }

    @PutMapping(SHARED_IMAGE+"/favorite")
    ResponseEntity<SavedFavorite> favorite(@RequestHeader(USER) long user,@PathVariable("token") String token) {
        requireShareToken(token);
        return response(tx.execute(status -> {
            var asset = lockSharedAsset(token);
            db.update("""
                    INSERT INTO asset_favorite(user_id,asset_id) VALUES (?,?)
                    ON DUPLICATE KEY UPDATE favorite_id=favorite_id
                    """,user,asset);
            return new SavedFavorite(Long.toString(asset));
        }));
    }

    @DeleteMapping(SHARED_IMAGE+"/favorite")
    ResponseEntity<Void> removeFavoriteByToken(@RequestHeader(USER) long user,@PathVariable("token") String token) {
        requireShareToken(token);
        return tx.execute(status -> removeFavorite(user,Long.toString(lockSharedAsset(token))));
    }

    private long lockSharedAsset(String token) {
        var asset = db.queryForList("SELECT asset_id FROM asset WHERE share_token=?",Long.class,token)
                .stream().findFirst().orElseThrow(AssetController::notFound);
        // Lock through the primary key, in the same order as withdrawal before altering the token index.
        if (db.queryForList("""
                SELECT asset_id FROM asset FORCE INDEX (PRIMARY)
                 WHERE asset_id=? AND share_token=? AND %s FOR SHARE
                """.formatted(PUBLISHED),Long.class,asset,token).isEmpty()) throw notFound();
        return asset;
    }

    @DeleteMapping("/api/favorites/{assetId}")
    ResponseEntity<Void> removeFavorite(@RequestHeader(USER) long user,@PathVariable("assetId") String assetId) {
        db.update("DELETE FROM asset_favorite WHERE user_id=? AND asset_id=?",user,id(assetId));
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    @GetMapping("/api/favorites")
    ResponseEntity<FavoritesPage> favorites(@RequestHeader(USER) long user,
                                           @RequestParam(value="before",required=false) String before) {
        Long cursor = before==null ? null : id(before);
        var rows = db.query("""
                SELECT f.favorite_id,f.asset_id,f.created_at,a.share_token
                  FROM asset_favorite f JOIN asset a ON a.asset_id=f.asset_id
                 WHERE f.user_id=? AND (? IS NULL OR f.favorite_id<?) AND %s
                 ORDER BY f.favorite_id DESC LIMIT ?
                """.formatted(PUBLISHED),(r,i)->new FavoriteRow(r.getString(1),new Favorite(
                r.getString(2),PUBLIC_LINK+r.getString(4),r.getObject(3,LocalDateTime.class).toInstant(ZoneOffset.UTC))),
                user,cursor,cursor,FAVORITES_PAGE_SIZE+1);
        boolean hasMore = rows.size()>FAVORITES_PAGE_SIZE;
        if (hasMore) rows = rows.subList(0,FAVORITES_PAGE_SIZE);
        String nextBefore = hasMore ? rows.get(rows.size()-1).id() : null;
        return response(new FavoritesPage(rows.stream().map(FavoriteRow::item).toList(),nextBefore));
    }

    @GetMapping("/internal/asset-reviews")
    ResponseEntity<List<ReviewItem>> pending(@RequestHeader(value=REVIEW_HEADER,required=false) String key) {
        requireReviewer(key);
        return response(db.query("""
                SELECT asset_id,share_version,submitted_at FROM asset WHERE audit_status='PENDING'
                 ORDER BY submitted_at,asset_id LIMIT 50
                """,(r,i)->new ReviewItem(r.getString(1),r.getLong(2),r.getObject(3,LocalDateTime.class))));
    }

    @GetMapping(REVIEW_IMAGE)
    ResponseEntity<byte[]> preview(@RequestHeader(value=REVIEW_HEADER,required=false) String key,
                                    @PathVariable("assetId") String assetId) {
        requireReviewer(key);
        long asset = id(assetId);
        var review = db.query("""
                SELECT object_key,digest,share_version FROM asset WHERE asset_id=? AND audit_status='PENDING'
                """,(row,n) -> new ReviewObject(new Stored(row.getString(1),row.getBytes(2)),row.getLong(3)),asset)
                .stream().findFirst().orElseThrow(AssetController::notFound);
        try {
            return png(read(review.object()),"inline");
        } finally {
            if (db.queryForList("""
                    SELECT asset_id FROM asset WHERE asset_id=? AND share_version=? AND audit_status='PENDING'
                    """,Long.class,asset,review.version()).isEmpty()) throw notFound();
        }
    }

    @PostMapping("/internal/asset-reviews/{assetId}/decision")
    ResponseEntity<Void> decide(@RequestHeader(value=REVIEW_HEADER,required=false) String key,
                                @PathVariable("assetId") String assetId, @RequestBody Decision input) {
        requireReviewer(key);
        if (!("APPROVED".equals(input.outcome()) || "REJECTED".equals(input.outcome()))
                || input.reviewer()==null || !input.reviewer().matches("[a-zA-Z0-9_.@-]{1,64}")
                || input.note()==null || input.note().isBlank() || input.note().length()>500) {
            throw new IllegalArgumentException("Invalid review decision");
        }
        long asset = id(assetId);
        long version = validVersion(input.version());
        try {
            tx.executeWithoutResult(status -> AssetModeration.decide(db,asset,version,input.outcome(),input.reviewer(),
                    null,input.note().strip()));
        } catch (ApiException invalidState) {
            throw new ResponseStatusException(CONFLICT,"ASSET_REVIEW_CONFLICT");
        }
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    private Sharing owned(long asset,long user,boolean lock) {
        return db.query("""
                SELECT a.asset_id,a.share_version,a.audit_status,a.visibility,a.share_token,m.public_reason,
                       a.audit_status='REJECTED' AND a.visibility='PRIVATE'
                           AND COALESCE(m.appeal_count,0)=0 AND NOT COALESCE(m.blocked,FALSE),
                       a.audit_status='APPROVED' OR (a.audit_status IN ('UNREVIEWED','PENDING') AND m.asset_id IS NULL)
                  FROM asset a LEFT JOIN asset_moderation m ON m.asset_id=a.asset_id WHERE a.asset_id=? AND a.owner_id=?
                """+(lock ? " FOR UPDATE OF a" : ""),(r,i)->{
            String token = r.getString(5);
            return new Sharing(r.getString(1),r.getLong(2),r.getString(3),r.getString(4),
                    token==null ? null : PUBLIC_LINK+token,r.getString(6),r.getBoolean(7) ? true : null,
                    publication.direct() && r.getBoolean(8));
        },asset,user).stream().findFirst().orElseThrow(AssetController::notFound);
    }

    private Stored stored(String sql,Object... parameters) {
        return db.query(sql,(r,i)->new Stored(r.getString(1),r.getBytes(2)),parameters).stream().findFirst()
                .orElseThrow(AssetController::notFound);
    }

    private byte[] read(Stored object) {
        try {
            return store.readVerified(object.key(),object.digest());
        } catch (Exception failure) {
            throw new ResponseStatusException(SERVICE_UNAVAILABLE,"ASSET_UNAVAILABLE",failure);
        }
    }

    private void requireReviewer(String key) {
        if (reviewKey.length==0 || key==null || !MessageDigest.isEqual(reviewKey,key.getBytes(StandardCharsets.UTF_8))) {
            throw new ResponseStatusException(FORBIDDEN,"ASSET_REVIEW_DISABLED_OR_DENIED");
        }
    }

    private static long validVersion(Long version) {
        if (version==null || version<0) throw new IllegalArgumentException("Invalid sharing version");
        return version;
    }

    private static void requireVersion(Long expected,long current) {
        if (validVersion(expected)!=current) throw new ResponseStatusException(CONFLICT,"ASSET_VERSION_CHANGED");
    }

    private static ResponseStatusException notFound() {
        return new ResponseStatusException(NOT_FOUND,"ASSET_NOT_FOUND");
    }

    private static void requireShareToken(String token) {
        if (!SHARE_TOKEN.matcher(token).matches()) throw notFound();
    }

    private static ResponseEntity<byte[]> png(byte[] bytes,String disposition) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .header(HttpHeaders.CONTENT_DISPOSITION,disposition+"; filename=\"lingcanvas.png\"")
                .header("X-Content-Type-Options","nosniff")
                .contentType(MediaType.IMAGE_PNG).body(bytes);
    }

    private static <T> ResponseEntity<T> response(T body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }

    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<?> failure(ResponseStatusException error,HttpServletRequest request) {
        var response = ResponseEntity.status(error.getStatusCode()).cacheControl(CacheControl.noStore());
        Object route = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        if (SHARED_IMAGE.equals(route) || PRIVATE_IMAGE.equals(route) || REVIEW_IMAGE.equals(route)) {
            return response.build();
        }
        return response.body(Map.of("code",String.valueOf(error.getReason())));
    }
}
