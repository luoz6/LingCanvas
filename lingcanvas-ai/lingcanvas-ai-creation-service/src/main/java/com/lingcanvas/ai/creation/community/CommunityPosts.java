package com.lingcanvas.ai.creation.community;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.lingcanvas.ai.creation.AssetPublication;
import com.lingcanvas.ai.creation.InboxNotice;
import com.lingcanvas.ai.creation.api.ApiException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import static com.lingcanvas.ai.trade.Trade.id;
import static com.lingcanvas.ai.trade.Trade.newId;
import static org.springframework.http.HttpStatus.*;

@Service
public class CommunityPosts {
    public static final List<String> TAGS = List.of("daylight","minimal","warm","studio","editorial","contrast",
            "watercolor","ink","gouache","collage","pastel","poster");
    private static final TypeReference<List<String>> TAG_LIST = new TypeReference<>() {};

    public record Input(Long shareVersion, Long revision, Boolean listed, Boolean allowRemix,
                        @JsonDeserialize(using=CommunityText.class) String title,
                        @JsonDeserialize(using=CommunityText.class) String category,
                        @JsonDeserialize(contentUsing=CommunityText.class) List<String> tags, Boolean publishNow) {
        public Input(Long shareVersion, Long revision, Boolean listed, Boolean allowRemix,
                     String title, String category, List<String> tags) {
            this(shareVersion,revision,listed,allowRemix,title,category,tags,false);
        }
    }
    public record Decision(Long revision, @JsonDeserialize(using=CommunityText.class) String outcome,
                           @JsonDeserialize(using=CommunityText.class) String reviewer,
                           @JsonDeserialize(using=CommunityText.class) String publicReason,
                           @JsonDeserialize(using=CommunityText.class) String privateNote) {}
    public record Recipe(String prompt, String modelId, int width, int height) {}
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Owner(String postId, long shareVersion, long revision, boolean listed, boolean allowRemix,
                        String title, String category, List<String> tags, String status, String publicReason,
                        String thumbnailStatus, boolean enabled, String alias) {}
    public record Review(String postId, long revision, long shareVersion, String title, String category,
                         String alias, List<String> tags, boolean allowRemix, Recipe recipe, Instant submittedAt) {}
    public record ReviewPage(List<Review> items) {}
    public record Moderated(String before, Owner after) {}
    public record Authorized(String postId, long revision, String title, String alias, String category,
                             List<String> tags, String sharePath, boolean canRemix) {}
    private record Asset(long id, long author, long version, boolean published, boolean blocked) {}
    private record Post(long id, long revision, long shareVersion, String title, String category, String alias,
                        String status, boolean remix, String recipe, String publicReason, Instant submittedAt,boolean listed) {}

    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final ObjectMapper json;
    private final boolean enabled;
    private final AssetPublication publication;
    private final byte[] aliasKey;

    public CommunityPosts(JdbcTemplate db, TransactionTemplate transactions, ObjectMapper json,
                          @Value("${AI_COMMUNITY_ENABLED:false}") boolean enabled,
                          @Value("${AI_INTERNAL_KEY}") String key, AssetPublication publication) {
        this.db = db;
        this.tx = new TransactionTemplate(transactions.getTransactionManager());
        this.tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.json = json;
        this.enabled = enabled;
        this.publication = publication;
        this.aliasKey = key.getBytes(StandardCharsets.UTF_8);
    }

    public Owner owned(long user, String assetId) {
        return tx.execute(status -> {
            var asset = ownedAsset(user, id(assetId), false);
            return owner(asset, post(asset.id(), false));
        });
    }

    public Owner configure(long user, String assetId, Input input) {
        if (input == null || input.listed() == null) throw invalid();
        return tx.execute(status -> {
            var asset = ownedAsset(user, id(assetId), true);
            var current = post(asset.id(), true);
            if (!input.listed()) {
                requireVersion(input.shareVersion(), asset.version());
                requireVersion(input.revision(), current == null ? 0 : current.revision());
                if (current != null && current.listed()) hideLocked(db, asset.id());
                return owner(asset, post(asset.id(), false));
            }
            requireEnabled();
            boolean direct = Boolean.TRUE.equals(input.publishNow());
            if (direct && !publication.direct()) {
                throw new ApiException(CONFLICT,"REVIEW_REQUIRED","发布方式已变更，请刷新页面。",null);
            }
            if (current != null && "BLOCKED".equals(current.status())) {
                throw new ApiException(CONFLICT,"POST_BLOCKED","该帖子已下架，请联系审核人员。",null);
            }
            validate(input);
            var tags = input.tags().stream().sorted().toList();
            String title = input.title().strip();
            boolean sameContent = asset.published() && current != null && current.listed() && current.shareVersion()==asset.version()
                    && ("LIVE".equals(current.status()) || (!direct && "PENDING".equals(current.status())))
                    && title.equals(current.title()) && input.category().equals(current.category()) && tags.equals(tags(current.id()));
            boolean sameAuthorization = sameContent && current.remix() == input.allowRemix();
            boolean firstReplay = Long.valueOf(0).equals(input.revision()) && sameAuthorization && current.revision()==1
                    && (direct ? "LIVE" : "PENDING").equals(current.status());
            if (firstReplay && direct && Long.valueOf(asset.version()-1).equals(input.shareVersion())) return owner(asset,current);
            requireVersion(input.shareVersion(), asset.version());
            if (firstReplay) return owner(asset,current);
            requireVersion(input.revision(), current == null ? 0 : current.revision());
            if (!asset.published()) {
                // The link and the post commit together. Invalid recipes or tags leave the image private.
                if (!direct || !publication.publishLocked(db,asset.id())) {
                    throw new ApiException(CONFLICT,"SHARE_UNAVAILABLE","当前作品暂时无法公开。",null);
                }
                asset = lockAsset(asset.id());
            }
            if (sameAuthorization) {
                db.update("""
                        UPDATE asset_thumbnail SET status='PENDING',attempts=0,next_run_at=UTC_TIMESTAMP(3)
                         WHERE asset_id=? AND status='FAILED'
                        """,asset.id());
                return owner(asset,current);
            }
            boolean disableOnly = current != null && current.remix() && !input.allowRemix()
                    && sameContent;
            if (disableOnly) {
                db.update("UPDATE community_post SET allow_remix=FALSE,recipe_json=NULL,revision=revision+1 WHERE post_id=?",current.id());
            } else {
                var recipe = input.allowRemix() ? extractRecipe(asset.id()) : null;
                if (current == null) {
                    db.update("""
                            INSERT INTO community_post(post_id,asset_id,author_id,share_version,title,category,alias,status,revision,
                                                       allow_remix,recipe_json,submitted_at,author_listed,published_at)
                            VALUES (?,?,?,?,?,?,?,IF(?,'LIVE','PENDING'),1,?,?,UTC_TIMESTAMP(3),TRUE,IF(?,UTC_TIMESTAMP(3),NULL))
                            """,id(newId()),asset.id(),user,asset.version(),title,input.category(),alias(user),
                            direct,input.allowRemix(),recipe == null ? null : encode(recipe),direct);
                } else {
                    db.update("""
                            UPDATE community_post SET revision=revision+1,share_version=?,title=?,category=?,status=IF(?,'LIVE','PENDING'),
                                   allow_remix=?,recipe_json=?,public_reason=NULL,submitted_at=UTC_TIMESTAMP(3),published_at=IF(?,UTC_TIMESTAMP(3),NULL),
                                   author_listed=TRUE
                             WHERE post_id=?
                            """,asset.version(),title,input.category(),direct,input.allowRemix(),recipe == null ? null : encode(recipe),direct,current.id());
                }
                var saved = post(asset.id(), false);
                db.update("DELETE FROM post_tag WHERE post_id=?",saved.id());
                for (String tag : tags) db.update("INSERT INTO post_tag(post_id,tag) VALUES (?,?)",saved.id(),tag);
            }
            db.update("INSERT IGNORE INTO asset_thumbnail(asset_id) VALUES (?)",asset.id());
            return owner(asset, post(asset.id(), false));
        });
    }

    // Called only while holding the asset row lock, including original-link withdrawal.
    public static void hideLocked(JdbcTemplate db, long asset) {
        db.update("""
                UPDATE community_post SET public_reason=IF(status='BLOCKED',public_reason,NULL),
                       status=IF(status='BLOCKED','BLOCKED','HIDDEN'),allow_remix=FALSE,recipe_json=NULL,revision=revision+1,
                       published_at=NULL,author_listed=FALSE WHERE asset_id=?
                """,asset);
    }

    public ReviewPage pending() {
        requireEnabled();
        return new ReviewPage(db.query("""
                SELECT p.post_id,p.revision,p.share_version,p.title,p.category,p.alias,p.allow_remix,
                       p.recipe_json,p.submitted_at,
                       COALESCE((SELECT JSON_ARRAYAGG(t.tag) FROM post_tag t WHERE t.post_id=p.post_id),JSON_ARRAY()) tags
                  FROM community_post p JOIN asset a ON a.asset_id=p.asset_id
                 WHERE p.status='PENDING' AND p.author_listed AND a.visibility='PUBLIC' AND a.audit_status='APPROVED'
                   AND a.share_token IS NOT NULL AND a.share_version=p.share_version
                 ORDER BY p.submitted_at,p.post_id LIMIT 50
                """,(r,n) -> {
            var recipe = r.getString("recipe_json");
            var submitted = r.getObject("submitted_at",LocalDateTime.class);
            List<String> tags;
            try {
                tags = json.readValue(r.getString("tags"),TAG_LIST).stream().sorted().toList();
            } catch (java.io.IOException invalidTags) {
                throw new IllegalStateException("Could not read community review tags",invalidTags);
            }
            return new Review(r.getString("post_id"),r.getLong("revision"),r.getLong("share_version"),
                    r.getString("title"),r.getString("category"),r.getString("alias"),tags,r.getBoolean("allow_remix"),
                    recipe == null ? null : decode(recipe),submitted == null ? null : submitted.toInstant(ZoneOffset.UTC));
        }));
    }

    public Review review(String postId) {
        requireEnabled();
        return tx.execute(status -> {
            var asset = assetForPost(id(postId));
            var locked = lockAsset(asset);
            var post = post(asset, true);
            requirePending(locked, post);
            return reviewOf(post);
        });
    }

    public Owner decide(String postId, Decision input) {
        if (input == null || !("APPROVED".equals(input.outcome()) || "REJECTED".equals(input.outcome()))) {
            throw invalid();
        }
        return moderate(postId,input).after();
    }

    public Moderated moderate(String postId, Decision input) {
        requireEnabled();
        if (input == null || input.revision() == null
                || !Set.of("APPROVED","REJECTED","BLOCKED","UNBLOCKED").contains(input.outcome() == null ? "" : input.outcome())
                || input.reviewer() == null || !input.reviewer().matches("[a-zA-Z0-9_.@-]{1,64}")
                || input.publicReason() == null || input.publicReason().length() > 500
                || ("REJECTED".equals(input.outcome()) || "BLOCKED".equals(input.outcome())) && input.publicReason().isBlank()
                || input.privateNote() == null || input.privateNote().isBlank() || input.privateNote().length() > 1000) {
            throw invalid();
        }
        return tx.execute(status -> {
            long assetId = assetForPost(id(postId));
            var asset = lockAsset(assetId);
            var post = post(assetId, true);
            requireVersion(input.revision(), post.revision());
            switch (input.outcome()) {
                case "APPROVED","REJECTED" -> requirePending(asset, post);
                case "BLOCKED" -> requireModeration(!"BLOCKED".equals(post.status()));
                case "UNBLOCKED" -> requireModeration("BLOCKED".equals(post.status()) && !asset.blocked());
                default -> throw invalid();
            }
            db.update("""
                    INSERT INTO post_review(post_id,revision,snapshot_digest,decision,reviewer_id,public_reason,private_note)
                    VALUES (?,?,?,?,?,?,?)
                    """,post.id(),post.revision(),digest(encode(reviewOf(post))),input.outcome(),input.reviewer(),
                    input.publicReason().strip(),input.privateNote().strip());
            if ("BLOCKED".equals(input.outcome()) || "UNBLOCKED".equals(input.outcome())) {
                boolean unblock = "UNBLOCKED".equals(input.outcome());
                boolean reviewAgain=unblock && post.listed() && asset.published() && post.shareVersion()==asset.version();
                db.update("""
                        UPDATE community_post SET status=?,revision=revision+1,public_reason=?,
                               allow_remix=FALSE,recipe_json=NULL,published_at=NULL,
                               submitted_at=IF(?,UTC_TIMESTAMP(3),submitted_at),
                               author_listed=IF(? AND NOT ?,FALSE,author_listed) WHERE post_id=?
                        """,unblock ? (reviewAgain ? "PENDING" : "HIDDEN") : "BLOCKED",
                        unblock ? null : input.publicReason().strip(),reviewAgain,unblock,reviewAgain,post.id());
            } else {
                boolean approved = "APPROVED".equals(input.outcome());
                db.update("""
                        UPDATE community_post SET status=?,revision=revision+1,public_reason=?,
                               published_at=IF(?,UTC_TIMESTAMP(3),NULL) WHERE post_id=?
                        """,approved ? "LIVE" : "REJECTED",input.publicReason().strip(),approved,post.id());
            }
            InboxNotice.insert(db,asset.author(),InboxNotice.Kind.POST_REVIEW,postId+":"+post.revision(),assetId);
            return new Moderated(post.status(),owner(asset, post(assetId, false)));
        });
    }

    private static void requireModeration(boolean allowed) {
        if (!allowed) throw new ApiException(CONFLICT,"REVIEW_STATE_CONFLICT","当前状态无法执行此审核操作。",null);
    }

    public Authorized authorized(String postId) {
        requireEnabled();
        return db.query("""
                SELECT p.post_id,p.revision,p.title,p.alias,p.category,a.share_token,p.allow_remix
                  FROM community_post p JOIN asset a ON a.asset_id=p.asset_id
                 WHERE p.post_id=? AND p.status='LIVE' AND p.author_listed AND a.visibility='PUBLIC' AND a.audit_status='APPROVED'
                   AND a.share_token IS NOT NULL AND a.share_version=p.share_version
                """,(r,n) -> new Authorized(r.getString(1),r.getLong(2),r.getString(3),r.getString(4),r.getString(5),
                tags(r.getLong(1)),"/api/shared-assets/"+r.getString(6),r.getBoolean(7)),id(postId))
                .stream().findFirst().orElseThrow(CommunityPosts::notFound);
    }

    public Recipe remix(String postId, long revision) {
        var current = authorized(postId);
        if (!current.canRemix()) throw notFound();
        requireVersion(revision, current.revision());
        var recipe = db.queryForList("SELECT recipe_json FROM community_post WHERE post_id=? AND revision=? AND allow_remix=TRUE",
                String.class,id(postId),revision).stream().findFirst().orElseThrow(CommunityPosts::notFound);
        var result = decode(recipe);
        // A revision or withdrawal that committed between the reads takes precedence.
        requireVersion(revision, authorized(postId).revision());
        return result;
    }

    private void requirePending(Asset asset, Post post) {
        if (post == null || !post.listed() || !"PENDING".equals(post.status()) || !asset.published() || post.shareVersion() != asset.version()) {
            throw new ApiException(CONFLICT,"VERSION_CONFLICT","申请已变更，请重新读取。",null);
        }
    }

    private Review reviewOf(Post post) {
        return new Review(Long.toString(post.id()),post.revision(),post.shareVersion(),post.title(),post.category(),
                post.alias(),tags(post.id()),post.remix(),post.recipe() == null ? null : decode(post.recipe()),post.submittedAt());
    }

    private Owner owner(Asset asset, Post post) {
        if (post == null) return new Owner(null,asset.version(),0,false,false,"","PRODUCT",List.of(),"NONE",null,null,enabled,alias(asset.author()));
        String thumb = db.queryForList("SELECT status FROM asset_thumbnail WHERE asset_id=?",String.class,asset.id())
                .stream().findFirst().orElse("PENDING");
        return new Owner(Long.toString(post.id()),asset.version(),post.revision(),
                post.listed() && post.shareVersion()==asset.version() && asset.published(),post.remix(),post.title(),post.category(),
                tags(post.id()),post.status(),post.publicReason(),thumb,enabled,post.alias());
    }

    private Asset ownedAsset(long user, long asset, boolean lock) {
        var value = asset(asset, lock);
        if (value.author() != user) throw notFound();
        return value;
    }

    private Asset lockAsset(long asset) { return asset(asset, true); }

    private Asset asset(long asset, boolean lock) {
        return db.query("""
                SELECT asset_id,owner_id,share_version,
                       visibility='PUBLIC' AND audit_status='APPROVED' AND share_token IS NOT NULL,
                       audit_status='BLOCKED'
                  FROM asset WHERE asset_id=?
                """+(lock ? " FOR UPDATE" : ""),(r,n) -> new Asset(r.getLong(1),r.getLong(2),r.getLong(3),r.getBoolean(4),r.getBoolean(5)),asset)
                .stream().findFirst().orElseThrow(CommunityPosts::notFound);
    }

    private long assetForPost(long post) {
        return db.queryForList("SELECT asset_id FROM community_post WHERE post_id=?",Long.class,post)
                .stream().findFirst().orElseThrow(CommunityPosts::notFound);
    }

    private Post post(long asset, boolean lock) {
        return db.query("""
                SELECT post_id,revision,share_version,title,category,alias,status,allow_remix,recipe_json,public_reason,submitted_at,author_listed
                  FROM community_post WHERE asset_id=?
                """+(lock ? " FOR UPDATE" : ""),(r,n) -> new Post(r.getLong(1),r.getLong(2),r.getLong(3),r.getString(4),
                r.getString(5),r.getString(6),r.getString(7),r.getBoolean(8),r.getString(9),r.getString(10),
                r.getObject(11,LocalDateTime.class) == null ? null : r.getObject(11,LocalDateTime.class).toInstant(ZoneOffset.UTC),
                r.getBoolean(12)),asset)
                .stream().findFirst().orElse(null);
    }

    private List<String> tags(long post) {
        return db.queryForList("SELECT tag FROM post_tag WHERE post_id=? ORDER BY tag",String.class,post);
    }

    private Recipe extractRecipe(long asset) {
        return db.query("""
                SELECT t.params->>'$.prompt',t.model_id,COALESCE(t.params->>'$.width',768),COALESCE(t.params->>'$.height',768)
                  FROM asset a JOIN creation_task t ON t.task_id=a.task_id AND t.user_id=a.owner_id WHERE a.asset_id=?
                """,(r,n) -> new Recipe(r.getString(1),r.getString(2),r.getInt(3),r.getInt(4)),asset)
                .stream().filter(recipe -> recipe.prompt() != null && !recipe.prompt().isBlank())
                .findFirst().orElseThrow(() -> new ApiException(CONFLICT,"RECIPE_UNAVAILABLE","作品参数暂时不可用。",null));
    }

    private String alias(long user) {
        try {
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(aliasKey,"HmacSHA256"));
            return "创作者 "+HexFormat.of().formatHex(mac.doFinal(Long.toString(user).getBytes(StandardCharsets.UTF_8))).substring(0,10);
        } catch (GeneralSecurityException error) { throw new IllegalStateException(error); }
    }

    private void validate(Input input) {
        if (input.allowRemix() == null || input.title() == null || input.title().isBlank() || input.title().strip().length() > 40
                || input.category() == null || !Set.of("ILLUSTRATION","PRODUCT").contains(input.category())
                || input.tags() == null || input.tags().size() > 3 || input.tags().stream().anyMatch(tag -> tag == null || !TAGS.contains(tag))
                || input.tags().stream().distinct().count() != input.tags().size()) throw invalid();
    }

    private void requireEnabled() {
        if (!enabled) throw new ApiException(SERVICE_UNAVAILABLE,"COMMUNITY_DISABLED","社区申请暂未开放。",null);
    }

    private static void requireVersion(Long expected, long actual) {
        if (expected == null || expected < 0) throw invalid();
        if (expected != actual) throw new ApiException(CONFLICT,"VERSION_CONFLICT","状态已更新，请重新读取后确认。",null);
    }

    private static ApiException invalid() { return new ApiException(BAD_REQUEST,"INVALID_ARGUMENT","社区申请参数无效。",null); }
    private static ApiException notFound() { return new ApiException(NOT_FOUND,"POST_NOT_FOUND","未找到该作品的社区配置。",null); }

    private String encode(Object value) {
        try { return json.writeValueAsString(value); }
        catch (java.io.IOException error) { throw new IllegalStateException("Could not encode community data",error); }
    }
    private Recipe decode(String value) {
        try { return json.readValue(value,Recipe.class); }
        catch (java.io.IOException error) { throw new IllegalStateException("Could not read community recipe",error); }
    }
    private static byte[] digest(String value) {
        try { return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)); }
        catch (GeneralSecurityException error) { throw new IllegalStateException(error); }
    }
}
