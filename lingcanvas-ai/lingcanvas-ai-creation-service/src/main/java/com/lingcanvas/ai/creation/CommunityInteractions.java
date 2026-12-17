package com.lingcanvas.ai.creation;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lingcanvas.ai.creation.api.ApiException;
import com.lingcanvas.ai.creation.api.CreationApi;
import com.lingcanvas.ai.creation.community.CommunityPosts;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;

import static com.lingcanvas.ai.trade.Trade.USER;
import static com.lingcanvas.ai.trade.Trade.id;
import static org.springframework.http.HttpStatus.*;

@CreationApi
class CommunityInteractions {
    private static final String POST = "/api/community/posts/{postId}";
    private static final String RECIPE = "SELECT p.revision,p.recipe_json " + CommunityGallery.PUBLIC_POST
            + " AND p.post_id=? AND p.allow_remix=TRUE AND p.recipe_json IS NOT NULL";
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final ObjectMapper json;
    private final boolean enabled;

    record Personal(boolean liked, boolean favorited) {}
    record Like(boolean liked, long likeCount) {}
    record Recipe(String postId, long revision, String prompt, String modelId, int width, int height) {}
    private record ApprovedRecipe(long revision, String json) {}

    CommunityInteractions(JdbcTemplate db, TransactionTemplate transactions, ObjectMapper json,
                          @Value("${AI_COMMUNITY_ENABLED:false}") boolean enabled) {
        this.db = db;
        this.tx = new TransactionTemplate(transactions.getTransactionManager());
        this.tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.json = json;
        this.enabled = enabled;
    }

    @GetMapping(POST + "/me")
    ResponseEntity<Personal> me(@RequestHeader(USER) long user, @PathVariable("postId") String postId) {
        requireEnabled();
        return response(db.query("""
                SELECT EXISTS(SELECT 1 FROM post_like l WHERE l.post_id=p.post_id AND l.user_id=?),
                       EXISTS(SELECT 1 FROM asset_favorite f WHERE f.asset_id=p.asset_id AND f.user_id=?)
                """ + CommunityGallery.PUBLIC_POST + " AND p.post_id=?",
                (r,n) -> new Personal(r.getBoolean(1),r.getBoolean(2)),user,user,id(postId))
                .stream().findFirst().orElseThrow(CommunityGallery::notFound));
    }

    @PutMapping(POST + "/like")
    ResponseEntity<Like> like(@RequestHeader(USER) long user, @PathVariable("postId") String postId) {
        return response(changeLike(user,id(postId),true));
    }

    @DeleteMapping(POST + "/like")
    ResponseEntity<Like> unlike(@RequestHeader(USER) long user, @PathVariable("postId") String postId) {
        return response(changeLike(user,id(postId),false));
    }

    private Like changeLike(long user, long post, boolean liked) {
        requireEnabled();
        return tx.execute(status -> {
            if (!lockPost(db,post,true) || db.queryForList("SELECT p.post_id " + CommunityGallery.PUBLIC_POST
                    + " AND p.post_id=?",Long.class,post).isEmpty()) throw CommunityGallery.notFound();
            if (liked) {
                db.update("""
                        INSERT INTO post_like(post_id,user_id) VALUES (?,?)
                        ON DUPLICATE KEY UPDATE user_id=post_like.user_id
                        """,post,user);
            } else {
                db.update("DELETE FROM post_like WHERE post_id=? AND user_id=?",post,user);
            }
            return new Like(liked,db.queryForObject("SELECT COUNT(*) FROM post_like WHERE post_id=?",Long.class,post));
        });
    }

    @GetMapping(POST + "/recipe")
    ResponseEntity<Recipe> recipe(@RequestHeader(USER) long user, @PathVariable("postId") String postId,
                                  @RequestParam("revision") long revision) {
        requireEnabled();
        var snapshot = db.query(RECIPE,(r,n) -> new ApprovedRecipe(r.getLong(1),r.getString(2)),id(postId))
                .stream().findFirst().orElseThrow(CommunityGallery::notFound);
        if (snapshot.revision() != revision) {
            throw new ApiException(CONFLICT,"VERSION_CONFLICT","作品已更新，请刷新后重试。",null);
        }
        try {
            var fields = json.readValue(snapshot.json(),CommunityPosts.Recipe.class);
            return response(new Recipe(postId,revision,fields.prompt(),fields.modelId(),fields.width(),fields.height()));
        } catch (JsonProcessingException invalid) {
            throw new IllegalStateException("Invalid approved community recipe",invalid);
        }
    }

    // Caller holds the admission transaction. Replays return before this check and never freeze twice.
    static void requireSource(JdbcTemplate db, boolean enabled, long post, long revision) {
        if (!enabled || !lockPost(db,post,false) || db.queryForList(
                "SELECT p.post_id " + CommunityGallery.PUBLIC_POST
                + " AND p.post_id=? AND p.revision=? AND p.allow_remix=TRUE AND p.recipe_json IS NOT NULL",
                Long.class,post,revision).isEmpty()) {
            throw new ApiException(CONFLICT,"SOURCE_UNAVAILABLE","同款来源已更新或撤回。请移除来源关联后重新确认。",null);
        }
    }

    private static boolean lockPost(JdbcTemplate db, long post, boolean write) {
        var asset = db.queryForList("SELECT asset_id FROM community_post WHERE post_id=?",Long.class,post)
                .stream().findFirst().orElse(null);
        if (asset == null || db.queryForList("SELECT asset_id FROM asset WHERE asset_id=? FOR SHARE",Long.class,asset).isEmpty())
            return false;
        return !db.queryForList("SELECT post_id FROM community_post WHERE post_id=?"
                + (write ? " FOR UPDATE" : " FOR SHARE"),Long.class,post).isEmpty();
    }

    private void requireEnabled() {
        if (!enabled) throw CommunityGallery.notFound();
    }

    private static <T> ResponseEntity<T> response(T result) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result);
    }
}
