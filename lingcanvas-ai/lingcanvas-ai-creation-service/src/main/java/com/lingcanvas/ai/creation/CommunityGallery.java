package com.lingcanvas.ai.creation;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lingcanvas.ai.creation.api.ApiException;
import com.lingcanvas.ai.creation.api.CreationApi;
import com.lingcanvas.ai.creation.community.CommunityPosts;
import java.io.IOException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.RequestHeader;
import static com.lingcanvas.ai.trade.Trade.USER;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;

import static com.lingcanvas.ai.trade.Trade.id;
import static org.springframework.http.HttpStatus.*;

@CreationApi
class CommunityGallery {
    static final String PUBLIC_POST = """
            FROM community_post p JOIN asset a ON a.asset_id=p.asset_id
            JOIN asset_thumbnail t ON t.asset_id=p.asset_id
            WHERE p.status='LIVE' AND p.author_listed AND a.visibility='PUBLIC' AND a.audit_status='APPROVED'
              AND a.share_token IS NOT NULL AND a.share_version=p.share_version
              AND t.status='READY' AND t.object_key IS NOT NULL AND t.digest IS NOT NULL
            """;
    private static final String CARD = """
            SELECT p.post_id,p.revision,p.title,p.alias,p.category,p.allow_remix,p.published_at,a.share_token,
                   (SELECT COUNT(*) FROM post_like l WHERE l.post_id=p.post_id) like_count,
                   COALESCE((SELECT JSON_ARRAYAGG(tag) FROM post_tag WHERE post_id=p.post_id),JSON_ARRAY()) tags
            """;
    private static final String CACHE = "private, no-store";
    private static final TypeReference<List<String>> TAG_LIST = new TypeReference<>() {};
    private final JdbcTemplate db;
    private final CreationHistory cursors;
    private final ObjectMapper json;
    private final PrivateAssetStore store;
    private final boolean enabled;
    private final CommunityRank rank;

    record Card(String postId, String title, String alias, String category, List<String> tags,
                String thumbUrl, int width, int height, long likeCount, boolean canRemix, Instant publishedAt,
                long revision) implements CreationHistory.Entry {
        @Override public String id() { return postId; }
        @Override public Instant createdAt() { return publishedAt; }
    }
    record Detail(@JsonUnwrapped Card card, String sharePath) {}
    record Listing(List<Card> items, String nextCursor, String sort, String fallback) {}
    private record Thumbnail(String key, byte[] digest) {}

    CommunityGallery(JdbcTemplate db, CreationHistory cursors, ObjectMapper json, PrivateAssetStore store, CommunityRank rank,
                     @Value("${AI_COMMUNITY_ENABLED:false}") boolean enabled) {
        this.db = db;
        this.cursors = cursors;
        this.json = json;
        this.store = store;
        this.enabled = enabled;
        this.rank = rank;
    }

    @GetMapping("/api/community/posts")
    ResponseEntity<Listing> list(@RequestParam(name="sort",defaultValue="new") String sort,
            @RequestParam(name="category",required=false) String category, @RequestParam(name="tag",required=false) String tag,
            @RequestParam(name="cursor",required=false) String cursor, @RequestParam(name="limit",defaultValue="20") int limit) {
        if (!enabled) throw new ApiException(SERVICE_UNAVAILABLE,"COMMUNITY_DISABLED","灵感社区暂未开放。",null);
        if (!List.of("new","hot").contains(sort) || limit < 1 || limit > 50
                || category != null && !List.of("PRODUCT","ILLUSTRATION").contains(category)
                || tag != null && !CommunityPosts.TAGS.contains(tag)) {
            throw new ApiException(BAD_REQUEST,"INVALID_ARGUMENT","社区筛选条件无效。",null);
        }
        var listing = "hot".equals(sort) ? hot(category,tag,cursor,limit) : latest(category,tag,cursor,limit,null);
        return ResponseEntity.ok().header("Cache-Control",CACHE).body(listing);
    }

    @GetMapping("/api/community/likes")
    ResponseEntity<Listing> likes(@RequestHeader(USER) long user, @RequestParam(name="cursor",required=false) String cursor,
                                  @RequestParam(name="limit",defaultValue="20") int limit) {
        if (!enabled) throw notFound();
        if (limit < 1 || limit > 50) throw new ApiException(BAD_REQUEST,"INVALID_ARGUMENT","分页大小无效。",null);
        String scope = "community:likes:v1";
        var after = cursors.position(user,scope,cursor,limit);
        var items = db.query(CARD + PUBLIC_POST + """
                AND EXISTS(SELECT 1 FROM post_like l WHERE l.user_id=? AND l.post_id=p.post_id)
                AND (p.published_at<? OR (p.published_at=? AND p.post_id<?))
                ORDER BY p.published_at DESC,p.post_id DESC LIMIT ?
                """, (r,n) -> card(r),user,after.at(),after.at(),after.id(),limit+1);
        var page = cursors.page(user,scope,items,limit);
        return ResponseEntity.ok().header("Cache-Control",CACHE).body(new Listing(page.items(),page.nextCursor(),"new",null));
    }

    @GetMapping("/api/community/liked-ids")
    ResponseEntity<List<String>> likedIds(@RequestHeader(USER) long user, @RequestParam("ids") String ids) {
        if (!enabled) throw notFound();
        if (!ids.matches("[1-9][0-9]{0,18}(,[1-9][0-9]{0,18}){0,49}"))
            throw new ApiException(BAD_REQUEST,"INVALID_ARGUMENT","作品编号无效。",null);
        var values = new ArrayList<Object>();
        values.add(user);
        for (String post : ids.split(",")) values.add(id(post));
        var marks = String.join(",",Collections.nCopies(values.size()-1,"?"));
        var liked = db.queryForList("SELECT p.post_id " + PUBLIC_POST
                + " AND EXISTS(SELECT 1 FROM post_like l WHERE l.user_id=? AND l.post_id=p.post_id)"
                + " AND p.post_id IN (" + marks + ")",String.class,values.toArray());
        return ResponseEntity.ok().header("Cache-Control",CACHE).body(liked);
    }

    private Listing latest(String category, String tag, String cursor, int limit, String fallback) {
        String scope = "community:new:v1:" + category + ":" + tag;
        var after = cursors.position(0,scope,cursor,limit);
        var values = filterValues(category,tag);
        values.addAll(List.of(after.at(),after.at(),after.id(),limit+1));
        var items = db.query(CARD + PUBLIC_POST + filters(category,tag)
                + " AND (p.published_at<? OR (p.published_at=? AND p.post_id<?))"
                + " ORDER BY p.published_at DESC,p.post_id DESC LIMIT ?", (r, n) -> card(r), values.toArray());
        var page = cursors.page(0,scope,items,limit);
        return new Listing(page.items(),page.nextCursor(),"new",fallback);
    }

    private Listing hot(String category, String tag, String cursor, int limit) {
        if (!rank.enabled()) return latest(category,tag,null,limit,"RANK_UNAVAILABLE");
        String snapshotId = null;
        String scope = "community:hot:v1:" + category + ":" + tag + ":";
        int start = 0;
        if (cursor != null) {
            if (!cursor.matches("[a-f0-9-]{36}\\.[A-Za-z0-9_-]{64}"))
                throw new ApiException(BAD_REQUEST,"INVALID_CURSOR","榜单分页位置无效。",null);
            snapshotId = cursor.substring(0,36);
            long offset = cursors.position(0,scope + snapshotId,cursor.substring(37),limit).id();
            if (offset < 1 || offset >= 500) throw new ApiException(BAD_REQUEST,"INVALID_CURSOR","榜单分页位置无效。",null);
            start = (int) offset;
        }
        CommunityRank.Snapshot snapshot;
        try {
            snapshot = rank.load(snapshotId);
        } catch (DataAccessException | IllegalStateException unavailable) {
            return latest(category,tag,null,limit,"RANK_UNAVAILABLE");
        }
        if (snapshot == null) {
            if (snapshotId != null) throw new ApiException(CONFLICT,"RANK_EXPIRED","榜单已更新，请从第一页查看。",null);
            return latest(category,tag,null,limit,"RANK_UNAVAILABLE");
        }
        var entries = snapshot.entries();
        if (start >= entries.size()) return new Listing(List.of(),null,"hot",null);
        var candidates = entries.subList(start,entries.size());
        var values = filterValues(category,tag);
        candidates.forEach(entry -> values.add(id(entry.postId())));
        String placeholders = String.join(",",Collections.nCopies(candidates.size(),"?"));
        var current = db.query(CARD + PUBLIC_POST + filters(category,tag) + " AND p.post_id IN (" + placeholders + ")",
                (r,n) -> card(r),values.toArray()).stream().collect(Collectors.toMap(Card::postId,Function.identity()));
        var cards = new ArrayList<Card>();
        int next = 0;
        for (int index = start; index < entries.size(); index++) {
            var entry = entries.get(index);
            var card = current.get(entry.postId());
            if (card == null || card.revision() != entry.revision()) continue;
            if (cards.size() == limit) { next = index; break; }
            cards.add(card);
        }
        String more = next == 0 ? null : snapshot.id() + "." + cursors.cursor(0,scope + snapshot.id(),0,next);
        return new Listing(cards,more,"hot",null);
    }

    private static ArrayList<Object> filterValues(String category, String tag) {
        var values = new ArrayList<>();
        if (category != null) values.add(category);
        if (tag != null) values.add(tag);
        return values;
    }

    private static String filters(String category, String tag) {
        return (category == null ? "" : " AND p.category=?")
                + (tag == null ? "" : " AND EXISTS(SELECT 1 FROM post_tag WHERE post_id=p.post_id AND tag=?)");
    }

    @GetMapping("/api/community/posts/{postId}")
    ResponseEntity<Detail> detail(@PathVariable("postId") String postId) {
        if (!enabled) throw notFound();
        var item = db.query(CARD + PUBLIC_POST + " AND p.post_id=?", (r, n) -> new Detail(card(r),
                "/api/shared-assets/" + r.getString("share_token")),id(postId)).stream().findFirst()
                .orElseThrow(CommunityGallery::notFound);
        return ResponseEntity.ok().header("Cache-Control",CACHE).body(item);
    }

    @GetMapping("/api/community/posts/{postId}/thumb")
    ResponseEntity<byte[]> thumbnail(@PathVariable("postId") String postId, @RequestParam("revision") long revision) {
        long post = id(postId);
        var image = activeThumbnail(post,revision);
        try {
            return ResponseEntity.ok().header("Cache-Control",CACHE).header("X-Content-Type-Options","nosniff")
                    .contentType(MediaType.IMAGE_JPEG).body(store.readVerified(image.key(),image.digest()));
        } catch (Exception failure) {
            throw new ApiException(SERVICE_UNAVAILABLE,"THUMBNAIL_UNAVAILABLE","缩略图暂时无法读取，请稍后重试。",null);
        } finally {
            activeThumbnail(post,revision);
        }
    }

    private Thumbnail activeThumbnail(long post, long revision) {
        if (!enabled) throw notFound();
        return db.query("SELECT t.object_key,t.digest " + PUBLIC_POST + " AND p.post_id=? AND p.revision=?",
                (r,n) -> new Thumbnail(r.getString(1),r.getBytes(2)),post,revision)
                .stream().findFirst().orElseThrow(CommunityGallery::notFound);
    }

    private Card card(java.sql.ResultSet row) throws java.sql.SQLException {
        String post = row.getString("post_id");
        long revision = row.getLong("revision");
        List<String> tags;
        try {
            tags = json.readValue(row.getString("tags"),TAG_LIST);
        } catch (IOException invalid) {
            throw new IllegalStateException("Invalid stored tags",invalid);
        }
        return new Card(post,row.getString("title"),row.getString("alias"),row.getString("category"),
                tags.stream().sorted().toList(),"/api/community/posts/" + post + "/thumb?revision=" + revision,
                768,768,row.getLong("like_count"),row.getBoolean("allow_remix"),
                row.getObject("published_at",LocalDateTime.class).toInstant(ZoneOffset.UTC),revision);
    }

    static ApiException notFound() {
        return new ApiException(NOT_FOUND,"POST_NOT_FOUND","此作品已下架或暂不可见。",null);
    }
}
