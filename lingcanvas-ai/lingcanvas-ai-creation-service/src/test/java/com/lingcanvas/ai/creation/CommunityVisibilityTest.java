package com.lingcanvas.ai.creation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lingcanvas.ai.creation.api.ApiException;
import com.lingcanvas.ai.creation.community.CommunityPosts;
import com.lingcanvas.ai.creation.ops.OpsRoles;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import static com.lingcanvas.ai.trade.Trade.id;
import static com.lingcanvas.ai.trade.Trade.newId;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@EnabledIfEnvironmentVariable(named="AI_CREATION_TEST_PORT",matches="[0-9]+")
class CommunityVisibilityTest {
    private final DriverManagerDataSource source = new DriverManagerDataSource(
            "jdbc:mysql://127.0.0.1:"+System.getenv("AI_CREATION_TEST_PORT")
                    +"/ai_creation_db?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&allowPublicKeyRetrieval=true&useSSL=false",
            "task_test",System.getenv("AI_CREATION_TEST_PASSWORD"));
    private final JdbcTemplate db = new JdbcTemplate(source);
    private final TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(source));
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    private final CommunityPosts posts = new CommunityPosts(db,tx,json,true,"community-test-key",new AssetPublication(false));
    private final PrivateAssetStore store = mock(PrivateAssetStore.class);
    private final AssetController assets = new AssetController(db,tx,store,"",new AssetPublication(false));
    private final CommunityRank rank = mock(CommunityRank.class);
    private final CommunityGallery gallery = new CommunityGallery(db,new CreationHistory(db,"test-key"),json,store,rank,true);
    private final long owner = id(newId());
    private final String asset = newId();
    private final String task = newId();
    private final String token = UUID.randomUUID().toString();

    @BeforeEach
    void seed() throws Exception {
        db.update("""
                INSERT INTO creation_task(task_id,user_id,request_id,payload_hash,model_id,pricing_version,params,cost_credits,status)
                VALUES (?,?,'community',REPEAT('0',32),301,1,
                        '{"prompt":"窗边的白瓷杯","width":768,"height":768,"workspace":"secret","key":"hidden"}',10,'SUCCEEDED')
                """,id(task),owner);
        db.update("""
                INSERT INTO asset(asset_id,task_id,attempt_id,owner_id,image_index,object_key,digest,
                                  visibility,audit_status,share_token,share_version)
                VALUES (?,?,?,?,0,?,REPEAT('0',32),'PUBLIC','APPROVED',?,3)
                """,id(asset),id(task),id(newId()),owner,"community/"+asset,token);
        when(store.readVerified(anyString(),any())).thenReturn(new byte[]{1,2,3});
    }

    @AfterEach
    void cleanup() {
        db.update("DELETE FROM post_like WHERE post_id IN (SELECT post_id FROM community_post WHERE asset_id=?)",id(asset));
        db.update("DELETE FROM post_review WHERE post_id IN (SELECT post_id FROM community_post WHERE asset_id=?)",id(asset));
        db.update("DELETE FROM post_tag WHERE post_id IN (SELECT post_id FROM community_post WHERE asset_id=?)",id(asset));
        db.update("DELETE FROM community_post WHERE asset_id=?",id(asset));
        db.update("DELETE FROM asset_thumbnail WHERE asset_id=?",id(asset));
        db.update("DELETE FROM user_message WHERE user_id=?",owner);
        db.update("DELETE FROM asset_favorite WHERE asset_id=?",id(asset));
        db.update("DELETE FROM asset WHERE asset_id=?",id(asset));
        db.update("DELETE FROM creation_task WHERE task_id=?",id(task));
    }

    @Test
    void oldLinksRemainIndependentAndAuthorMustExplicitlyAuthorizeRemix() {
        var untouched = posts.owned(owner,asset);
        assertFalse(untouched.listed());
        assertFalse(untouched.allowRemix());
        assertNull(untouched.postId());
        assertArrayEquals(new byte[]{1,2,3},assets.shared(token).getBody());
        assertThrows(ApiException.class,() -> posts.owned(owner+1,asset));
        assertThrows(ApiException.class,() -> posts.configure(owner+1,asset,input(3,0,false)));
        var pending = posts.configure(owner,asset,input(3,0,false));
        assertEquals(pending,posts.configure(owner,asset,input(3,0,false)));
        assertEquals(1,pending.revision());
        assertEquals("PENDING",pending.status());
        assertThrows(ApiException.class,() -> posts.authorized(pending.postId()));
        var live = approve(pending);
        assertFalse(posts.authorized(live.postId()).canRemix());
        assertThrows(ApiException.class,() -> posts.remix(live.postId(),live.revision()));
        assertEquals("/api/shared-assets/"+token,posts.authorized(live.postId()).sharePath());
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM user_message WHERE user_id=?",Long.class,owner));
    }

    @Test
    void reviewSnapshotsContainOnlyExplicitPublicParametersAndTurningOffRemixIsImmediate() {
        var pending = posts.configure(owner,asset,input(3,0,true));
        var review = posts.review(pending.postId());
        assertEquals("窗边的白瓷杯",review.recipe().prompt());
        assertEquals("301",review.recipe().modelId());
        String snapshot = json.valueToTree(review).toString();
        for (String forbidden : List.of("workspace","key","taskId","objectKey",Long.toString(owner))) assertFalse(snapshot.contains(forbidden));
        var live = approve(pending);
        assertEquals(review.recipe(),posts.remix(live.postId(),live.revision()));
        var hiddenRecipe = posts.configure(owner,asset,input(3,live.revision(),false));
        assertEquals("LIVE",hiddenRecipe.status());
        assertFalse(posts.authorized(live.postId()).canRemix());
        assertThrows(ApiException.class,() -> posts.remix(live.postId(),live.revision()));
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM post_review WHERE post_id=?",Long.class,id(live.postId())));
        assertArrayEquals(new byte[]{1,2,3},assets.shared(token).getBody());
    }

    @Test
    void editingHidesTheOldRevisionAndStaleApprovalCannotPublishTheNewText() {
        var live = approve(posts.configure(owner,asset,input(3,0,true)));
        var changed = posts.configure(owner,asset,new CommunityPosts.Input(3L,live.revision(),true,true,"修改后的标题","PRODUCT",List.of("minimal")));
        assertEquals("PENDING",changed.status());
        assertThrows(ApiException.class,() -> posts.authorized(changed.postId()));
        assertEquals("VERSION_CONFLICT",assertThrows(ApiException.class,() -> posts.decide(changed.postId(),decision(live.revision(),"APPROVED"))).code());
        var rejected = posts.decide(changed.postId(),decision(changed.revision(),"REJECTED"));
        assertEquals("请修改文案",rejected.publicReason());
        assertFalse(json.valueToTree(rejected).toString().contains("内部审核备注"));
        var resubmitted = posts.configure(owner,asset,input(3,rejected.revision(),false));
        assertEquals("PENDING",resubmitted.status());
    }

    @Test
    void withdrawingTheOriginalShareInvalidatesPendingReviewFavoritesAndEveryPublicRead() {
        var live = approve(posts.configure(owner,asset,input(3,0,true)));
        assets.favorite(owner+1,token);
        assertEquals(1,assets.favorites(owner+1,null).getBody().items().size());
        assets.withdraw(owner,asset,new AssetController.Version(3L));
        var hidden = posts.owned(owner,asset);
        assertEquals("HIDDEN",hidden.status());
        assertFalse(hidden.allowRemix());
        assertTrue(hidden.revision() > live.revision());
        assertThrows(ApiException.class,() -> posts.authorized(live.postId()));
        assertThrows(ApiException.class,() -> posts.remix(live.postId(),live.revision()));
        assertThrows(org.springframework.web.server.ResponseStatusException.class,() -> assets.shared(token));
        assertTrue(assets.favorites(owner+1,null).getBody().items().isEmpty());
        var published = assets.publish(owner,asset,new AssetController.Version(4L)).getBody();
        assertNotEquals("/api/shared-assets/"+token,published.sharePath());
        assertFalse(posts.owned(owner,asset).listed());
        assertThrows(ApiException.class,() -> posts.authorized(live.postId()));
        var fresh = posts.configure(owner,asset,input(5,hidden.revision(),false));
        assertEquals("PENDING",fresh.status());
        assertEquals(5,fresh.shareVersion());
        assets.withdraw(owner,asset,new AssetController.Version(5L));
        assertThrows(ApiException.class,() -> posts.decide(fresh.postId(),decision(fresh.revision(),"APPROVED")));
    }

    @Test
    void concurrentApprovalAndAuthorEditCannotLeaveOldTextOrRecipePublished() throws Exception {
        var pending = posts.configure(owner,asset,input(3,0,true));
        var start = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var approve = pool.submit(() -> {
                start.await();
                try { posts.decide(pending.postId(),decision(pending.revision(),"APPROVED")); return true; }
                catch (ApiException conflict) { assertEquals("VERSION_CONFLICT",conflict.code()); return false; }
            });
            var edit = pool.submit(() -> {
                start.await();
                try {
                    posts.configure(owner,asset,new CommunityPosts.Input(3L,pending.revision(),true,true,"新修订","PRODUCT",List.of()));
                    return true;
                } catch (ApiException conflict) { assertEquals("VERSION_CONFLICT",conflict.code()); return false; }
            });
            start.countDown();
            assertTrue(approve.get(10,TimeUnit.SECONDS) != edit.get(10,TimeUnit.SECONDS));
            var latest = posts.owned(owner,asset);
            if ("LIVE".equals(latest.status())) assertEquals("窗边的白瓷杯",latest.title());
            else {
                assertEquals("新修订",latest.title());
                assertThrows(ApiException.class,() -> posts.authorized(latest.postId()));
            }
        } finally { pool.shutdownNow(); }
    }

    @Test
    void imageReadsReleaseTheConnectionAndRecheckWithdrawalBeforeReturning() throws Exception {
        var pending = posts.configure(owner,asset,input(3,0,true));
        String reviewKey = "community-review-fixture-".repeat(2);
        var images = new PostReviewImageController(posts,db,store,reviewKey);
        assertEquals(403,assertThrows(ApiException.class,() -> images.image(null,pending.postId(),0)).status().value());
        var entered = new CountDownLatch(1);
        var proceed = new CountDownLatch(1);
        when(store.readVerified(anyString(),any())).thenAnswer(call -> {
            assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.hasResource(source));
            entered.countDown();
            assertTrue(proceed.await(10,TimeUnit.SECONDS));
            return new byte[]{1,2,3};
        });
        var pool = Executors.newSingleThreadExecutor();
        try {
            var reading = pool.submit(() -> images.image(reviewKey,pending.postId(),pending.revision()));
            assertTrue(entered.await(10,TimeUnit.SECONDS));
            assets.withdraw(owner,asset,new AssetController.Version(3L));
            proceed.countDown();
            var failure = assertThrows(java.util.concurrent.ExecutionException.class,() -> reading.get(10,TimeUnit.SECONDS));
            assertInstanceOf(ApiException.class,failure.getCause());
            assertEquals("VERSION_CONFLICT",((ApiException)failure.getCause()).code());
        } finally {
            proceed.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void galleryRequiresCurrentApprovalAndAReadyPrivateJpegEvenDuringWithdrawal() throws Exception {
        verifyGallery(publishThroughReviewQueue());
    }

    @Test
    void directPublicationFromPrivateCreatesBothLinkAndLivePostOnlyOnConfirmation() throws Exception {
        db.update("UPDATE asset SET visibility='PRIVATE',audit_status='UNREVIEWED',share_token=NULL,share_version=0 WHERE asset_id=?",id(asset));
        var direct = new CommunityPosts(db,tx,json,true,"community-test-key",new AssetPublication(true));
        var draft = new CommunityPosts.Input(0L,0L,true,false,"窗边的白瓷杯","PRODUCT",List.of("warm"),true);
        assertEquals("REVIEW_REQUIRED",assertThrows(ApiException.class,() -> posts.configure(owner,asset,draft)).code());
        assertThrows(ApiException.class,() -> direct.configure(owner+1,asset,draft));
        assertThrows(ApiException.class,() -> direct.configure(owner,asset,input(0,0,false)));
        assertNull(assets.sharing(owner,asset).getBody().sharePath());
        var live = direct.configure(owner,asset,draft);
        assertEquals("LIVE",live.status());
        assertEquals(1L,live.shareVersion());
        assertFalse(live.allowRemix());
        assertEquals(live,direct.configure(owner,asset,draft));
        assertEquals(assets.sharing(owner,asset).getBody().sharePath(),direct.authorized(live.postId()).sharePath());
        assertThrows(ApiException.class,() -> direct.decide(live.postId(),decision(live.revision(),"APPROVED")));
        var edit = new CommunityPosts.Input(1L,live.revision(),true,true,"白瓷杯","PRODUCT",List.of("warm"),true);
        var updated = direct.configure(owner,asset,edit);
        assertEquals("LIVE",updated.status());
        assertTrue(updated.allowRemix());
        assertThrows(ApiException.class,() -> direct.configure(owner,asset,draft));
        verifyGallery(updated);
    }

    @Test
    void directPostFailureRollsBackLinkAndCannotOverrideRejectionOrBlock() {
        var direct = new CommunityPosts(db,tx,json,true,"community-test-key",new AssetPublication(true));
        var draft = new CommunityPosts.Input(1L,0L,true,true,"窗边的白瓷杯","PRODUCT",List.of(),true);
        db.update("UPDATE creation_task SET params='{}' WHERE task_id=?",id(task));
        db.update("UPDATE asset SET visibility='PRIVATE',audit_status='PENDING',share_token=NULL,share_version=1 WHERE asset_id=?",id(asset));
        assertEquals("RECIPE_UNAVAILABLE",assertThrows(ApiException.class,() -> direct.configure(owner,asset,draft)).code());
        assertNull(assets.sharing(owner,asset).getBody().sharePath());
        assertEquals("PENDING",assets.sharing(owner,asset).getBody().auditStatus());
        assertEquals("NONE",direct.owned(owner,asset).status());
        for (String audit : List.of("BLOCKED","REJECTED")) {
            db.update("UPDATE asset SET audit_status=? WHERE asset_id=?",audit,id(asset));
            assertEquals("SHARE_UNAVAILABLE",assertThrows(ApiException.class,() -> direct.configure(owner,asset,draft)).code());
            assertNull(assets.sharing(owner,asset).getBody().sharePath());
        }
    }

    private void verifyGallery(CommunityPosts.Owner live) throws Exception {
        assertTrue(gallery.list("new",null,null,null,20).getBody().items().isEmpty());
        assertEquals(404,assertThrows(ApiException.class,() -> gallery.detail(live.postId())).status().value());
        var worker = new CommunityThumbnails(db,store,new SimpleMeterRegistry(),true);
        var sourceImage = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(768,384,BufferedImage.TYPE_INT_RGB),"png",sourceImage);
        when(store.readVerified(eq("community/"+asset),any())).thenReturn(sourceImage.toByteArray());
        var written = new java.util.concurrent.atomic.AtomicReference<byte[]>();
        doAnswer(call -> {
            assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.hasResource(source));
            written.set(call.getArgument(1));
            return null;
        }).when(store).ensureThumbnail(anyString(),any(),any());
        db.update("UPDATE asset_thumbnail SET next_run_at=UTC_TIMESTAMP(3)-INTERVAL 1 SECOND WHERE asset_id=?",id(asset));
        worker.processOne();
        assertEquals("READY",posts.owned(owner,asset).thumbnailStatus());
        var jpeg = ImageIO.read(new ByteArrayInputStream(written.get()));
        assertEquals(480,jpeg.getWidth());
        assertEquals(240,jpeg.getHeight());
        var cards = gallery.list("new","PRODUCT","warm",null,20).getBody().items();
        assertEquals(List.of(live.postId()),cards.stream().map(CommunityGallery.Card::postId).toList());
        assertTrue(gallery.list("new","ILLUSTRATION",null,null,20).getBody().items().isEmpty());
        assertTrue(gallery.list("new",null,"ink",null,20).getBody().items().isEmpty());
        String publicJson = json.writeValueAsString(gallery.detail(live.postId()).getBody());
        assertTrue(publicJson.contains(live.postId()));
        for (String privateField : List.of("prompt","objectKey","taskId","authorId","recipe")) {
            assertFalse(publicJson.contains(privateField));
        }
        assertEquals(404,assertThrows(ApiException.class,() -> gallery.thumbnail(live.postId(),0)).status().value());
        when(store.readVerified(startsWith("community/thumb/"),any())).thenThrow(new java.io.IOException("Bad digest"));
        assertEquals(503,assertThrows(ApiException.class,() -> gallery.thumbnail(live.postId(),live.revision())).status().value());
        doAnswer(call -> {
            assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.hasResource(source));
            assets.withdraw(owner,asset,new AssetController.Version(live.shareVersion()));
            return written.get();
        }).when(store).readVerified(startsWith("community/thumb/"),any());
        assertEquals(404,assertThrows(ApiException.class,() -> gallery.thumbnail(live.postId(),live.revision())).status().value());
        assertEquals(404,assertThrows(ApiException.class,() -> gallery.detail(live.postId())).status().value());
        assertTrue(gallery.list("new",null,null,null,20).getBody().items().isEmpty());
        worker.stop();
    }

    private CommunityPosts.Owner publishThroughReviewQueue() {
        db.update("""
                UPDATE asset SET visibility='PRIVATE',audit_status='UNREVIEWED',share_token=NULL,share_version=0
                 WHERE asset_id=?
                """,id(asset));
        long reviewer = id(newId());
        var roles = new OpsRoles(db);
        var reviews = new OpsReviewCommands(db,new OpsWrites(db,tx,json,roles,true),roles,posts);
        db.update("INSERT INTO ops_role(user_id,role) VALUES (?,'REVIEWER')",reviewer);
        try {
            var image = assets.submit(owner,asset,new AssetController.Version(0L)).getBody();
            reviews.decide(reviewer,OpsReviewQueries.Kind.ASSET,id(asset),"approve-image",
                    new OpsReviewCommands.Input(image.version(),"APPROVE","图片审核通过",""));
            var approved = assets.sharing(owner,asset).getBody();
            assertEquals("PRIVATE",approved.visibility());
            assertThrows(ApiException.class,() -> posts.configure(owner,asset,input(approved.version(),0,false)));
            var shared = assets.publish(owner,asset,new AssetController.Version(approved.version())).getBody();
            assertNotNull(shared.sharePath());
            assertFalse(posts.owned(owner,asset).listed());
            var pending = posts.configure(owner,asset,input(shared.version(),0,true));
            assertEquals("PENDING",pending.status());
            assertThrows(ApiException.class,() -> posts.authorized(pending.postId()));
            reviews.decide(reviewer,OpsReviewQueries.Kind.POST,id(pending.postId()),"approve-post",
                    new OpsReviewCommands.Input(pending.revision(),"APPROVE","社区投稿审核通过",""));
            var live = posts.owned(owner,asset);
            assertEquals("LIVE",live.status());
            assertEquals(shared.sharePath(),posts.authorized(live.postId()).sharePath());
            return live;
        } finally {
            db.update("DELETE FROM ops_audit WHERE actor_id=?",reviewer);
            db.update("DELETE FROM ops_command WHERE actor_id=?",reviewer);
            db.update("DELETE FROM ops_role WHERE user_id=?",reviewer);
            db.update("DELETE FROM asset_review_history WHERE asset_id=?",id(asset));
            db.update("DELETE FROM asset_moderation WHERE asset_id=?",id(asset));
        }
    }

    @Test
    void expiredThumbnailLeaseIsRecoveredAndFailuresCanBeRetriedByTheAuthor() throws Exception {
        var live = approve(posts.configure(owner,asset,input(3,0,false)));
        db.update("""
                UPDATE asset_thumbnail SET status='PROCESSING',attempts=1,lease_until=UTC_TIMESTAMP(3)-INTERVAL 1 SECOND
                 WHERE asset_id=?
                """,id(asset));
        var worker = new CommunityThumbnails(db,store,new SimpleMeterRegistry(),true);
        worker.processOne();
        assertEquals("PENDING",posts.owned(owner,asset).thumbnailStatus());
        assertEquals(2,db.queryForObject("SELECT attempts FROM asset_thumbnail WHERE asset_id=?",Integer.class,id(asset)));
        assertTrue(db.queryForObject("SELECT next_run_at > UTC_TIMESTAMP(3) FROM asset_thumbnail WHERE asset_id=?",Boolean.class,id(asset)));
        db.update("UPDATE asset_thumbnail SET attempts=3,next_run_at=UTC_TIMESTAMP(3) WHERE asset_id=?",id(asset));
        worker.processOne();
        assertEquals("FAILED",posts.owned(owner,asset).thumbnailStatus());
        var retried = posts.configure(owner,asset,input(3,live.revision(),false));
        assertEquals("PENDING",retried.thumbnailStatus());
        assertEquals(live.revision(),retried.revision());
        assertEquals(0,db.queryForObject("SELECT attempts FROM asset_thumbnail WHERE asset_id=?",Integer.class,id(asset)));
        worker.stop();
    }

    @Test
    void galleryLikesAreIdempotentAndOnlyDiscloseTheCurrentUsersChoice() {
        var api = new CommunityInteractions(db,tx,json,true);
        try {
            assertThrows(ApiException.class,() -> api.likeReference(owner,"invalid"));
            assertEquals(1,api.likeReference(owner,"aurora").getBody().likeCount());
            assertEquals(1,api.likeReference(owner,"aurora").getBody().likeCount());
            assertTrue(api.mine(owner).getBody().get(0).liked());
            assertFalse(api.mine(owner+1).getBody().get(0).liked());
            assertFalse(api.counts().getBody().get(0).liked());
            assertEquals(2,api.likeReference(owner+1,"aurora").getBody().likeCount());
            assertEquals(1,api.unlikeReference(owner,"aurora").getBody().likeCount());
            assertEquals(1,api.unlikeReference(owner,"aurora").getBody().likeCount());
        } finally {
            db.update("DELETE FROM reference_like WHERE reference_id='aurora' AND user_id IN (?,?)",owner,owner+1);
        }
    }

    @Test
    void concurrentLikesAreUniqueAndHotScoreMatchesCardLikes() throws Exception {
        var live = approve(posts.configure(owner,asset,input(3,0,true)));
        makeThumbnailReady(asset);
        var api = new CommunityInteractions(db,tx,json,true);
        var pool = Executors.newFixedThreadPool(8);
        var start = new CountDownLatch(1);
        try {
            var requests = new java.util.ArrayList<java.util.concurrent.Future<Long>>();
            for (int i=0; i<50; i++) requests.add(pool.submit(() -> {
                start.await();
                return api.like(owner+1,live.postId()).getBody().likeCount();
            }));
            start.countDown();
            for (var request : requests) assertEquals(1L,request.get(15,TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
        assertTrue(api.me(owner+1,live.postId()).getBody().liked());
        assertEquals(1,gallery.detail(live.postId()).getBody().card().likeCount());
        assertEquals(0,api.unlike(owner+1,live.postId()).getBody().likeCount());
        assertEquals(0,api.unlike(owner+1,live.postId()).getBody().likeCount());
        db.update("UPDATE community_post SET published_at=UTC_TIMESTAMP(3)-INTERVAL 1 DAY WHERE post_id=?",id(live.postId()));
        for (int i=1; i<=20; i++) {
            db.update("INSERT INTO asset_favorite(user_id,asset_id) VALUES (?,?)",owner+i,id(asset));
            if (i<=10) db.update("INSERT INTO post_like(post_id,user_id) VALUES (?,?)",id(live.postId()),owner+i);
        }
        db.update("INSERT INTO post_like(post_id,user_id) VALUES (?,?)",id(live.postId()),owner);
        db.update("INSERT INTO asset_favorite(user_id,asset_id) VALUES (?,?)",owner,id(asset));
        for (int days : List.of(2,8)) {
            db.update("INSERT INTO post_like(post_id,user_id,created_at) VALUES (?,?,TIMESTAMPADD(DAY,?,UTC_TIMESTAMP(3)))",
                    id(live.postId()),owner+20+days,-days);
            db.update("INSERT INTO asset_favorite(asset_id,user_id,created_at) VALUES (?,?,TIMESTAMPADD(DAY,?,UTC_TIMESTAMP(3)))",
                    id(asset),owner+20+days,-days);
        }
        var scoring = new CommunityRank(mock(org.springframework.data.redis.core.StringRedisTemplate.class),json,db,
                new SimpleMeterRegistry(),true,true,"test");
        assertEquals(List.of(new CommunityRank.Entry(live.postId(),live.revision(),13)),scoring.scores());
        var plan = db.queryForObject("EXPLAIN ANALYZE " + CommunityRank.SCORE_QUERY,String.class);
        assertTrue(plan.contains("actual time"));
        System.out.println("Community rank plan, 13 likes and 23 favorites:\n" + plan);
        assets.removeFavoriteByToken(owner+1,token);
        assertFalse(api.me(owner+1,live.postId()).getBody().favorited());
        assertEquals(13,scoring.scores().get(0).score());
        assertEquals(gallery.detail(live.postId()).getBody().card().likeCount(),scoring.scores().get(0).score());
        assertEquals(List.of(live.postId()),gallery.likedIds(owner+1,live.postId()).getBody());
        assertTrue(gallery.likedIds(owner+100,live.postId()).getBody().isEmpty());
        assertEquals(live.postId(),gallery.likes(owner+1,null,20).getBody().items().get(0).postId());
        db.update("UPDATE community_post SET author_listed=FALSE WHERE post_id=?",id(live.postId()));
        assertTrue(gallery.likes(owner+1,null,20).getBody().items().isEmpty());
        assertTrue(gallery.likedIds(owner+1,live.postId()).getBody().isEmpty());
        scoring.stop();
    }

    @Test
    void authorizedRecipeIsMinimalAndAdmissionRechecksBeforeFreezingButStillReplays() throws Exception {
        var live = approve(posts.configure(owner,asset,input(3,0,true)));
        makeThumbnailReady(asset);
        var api = new CommunityInteractions(db,tx,json,true);
        var recipe = api.recipe(owner+1,live.postId(),live.revision()).getBody();
        assertEquals(java.util.Set.of("postId","revision","prompt","modelId","width","height"),
                json.convertValue(recipe,java.util.Map.class).keySet());
        assertEquals(409,assertThrows(ApiException.class,() -> api.recipe(owner+1,live.postId(),0)).status().value());
        long viewer = owner+1;
        db.update("INSERT INTO credit_account(user_id,available,granted) VALUES (?,100,100)",viewer);
        try {
            var credits = new TaskCredits(db);
            var wan = mock(WanClient.class);
            var tasks = new CreationTaskController(db,tx,credits,new CreationQuotes(db,wan),
                    new CreationAdmission(db,tx,mock(com.lingcanvas.ai.outbox.LocalEvents.class),credits,wan,json,18,3,5,true,true));
            var input = new CreationTaskController.TaskInput("301",1,recipe.prompt(),768,768,null,live.postId(),live.revision());
            var accepted = tasks.submit(viewer,"remix-first",input);
            assertEquals(id(live.postId()),db.queryForObject("SELECT source_post_id FROM creation_task WHERE task_id=?",
                    Long.class,id(accepted.taskId())));
            posts.configure(owner,asset,input(3,live.revision(),false));
            assertFalse(gallery.detail(live.postId()).getBody().card().canRemix());
            assertEquals(404,assertThrows(ApiException.class,() -> api.recipe(viewer,live.postId(),live.revision())).status().value());
            assertEquals("SOURCE_UNAVAILABLE",assertThrows(ApiException.class,() -> tasks.submit(viewer,"remix-new",input)).code());
            assertEquals(accepted,tasks.submit(viewer,"remix-first",input));
            assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM credit_ledger WHERE user_id=? AND action='FREEZE'",Long.class,viewer));
            assertEquals(90,db.queryForObject("SELECT available FROM credit_account WHERE user_id=?",Long.class,viewer));
        } finally {
            db.update("DELETE FROM credit_ledger WHERE user_id=?",viewer);
            db.update("DELETE FROM credit_account WHERE user_id=?",viewer);
            db.update("DELETE FROM creation_task WHERE user_id=?",viewer);
            db.update("DELETE FROM creation_admission WHERE user_id=?",viewer);
            db.update("DELETE FROM creation_dispatch_user WHERE user_id=?",viewer);
        }
    }

    private void makeThumbnailReady(String assetId) {
        db.update("""
                UPDATE asset_thumbnail SET status='READY',object_key='test-thumbnail.jpg',digest=REPEAT('0',32)
                 WHERE asset_id=?
                """,id(assetId));
    }

    @Test
    void rankCursorSurvivesPointerChangesAndRefillsAfterAWithdrawal() {
        var first = approve(posts.configure(owner,asset,input(3,0,false)));
        makeThumbnailReady(asset);
        var extras = List.of(newId(),newId());
        try {
            for (int i=0; i<extras.size(); i++) {
                String extra = extras.get(i);
                db.update("""
                        INSERT INTO asset(asset_id,task_id,attempt_id,owner_id,image_index,object_key,digest,
                                          visibility,audit_status,share_token,share_version)
                        VALUES (?,?,?,?,?,?,REPEAT('0',32),'PUBLIC','APPROVED',?,3)
                        """,id(extra),id(task),id(newId()),owner,i+1,"fixture/"+extra,UUID.randomUUID().toString());
            }
            var middle = approve(posts.configure(owner,extras.get(0),input(3,0,false)));
            var last = approve(posts.configure(owner,extras.get(1),input(3,0,false)));
            extras.forEach(this::makeThumbnailReady);
            String snapshotId = UUID.randomUUID().toString();
            var snapshot = new CommunityRank.Snapshot(snapshotId,List.of(
                    new CommunityRank.Entry(first.postId(),first.revision(),3),
                    new CommunityRank.Entry(middle.postId(),middle.revision(),2),
                    new CommunityRank.Entry(last.postId(),last.revision(),1)));
            when(rank.enabled()).thenReturn(true);
            when(rank.load(null)).thenReturn(snapshot,new CommunityRank.Snapshot(UUID.randomUUID().toString(),List.of()));
            when(rank.load(snapshotId)).thenReturn(snapshot,null);
            var head = gallery.list("hot","PRODUCT",null,null,1).getBody();
            assertEquals(List.of(first.postId()),head.items().stream().map(CommunityGallery.Card::postId).toList());
            assertNotNull(head.nextCursor());
            assertThrows(ApiException.class,() -> gallery.list("hot","PRODUCT","warm",head.nextCursor(),1));
            assets.withdraw(owner,extras.get(0),new AssetController.Version(3L));
            var tail = gallery.list("hot","PRODUCT",null,head.nextCursor(),1).getBody();
            assertEquals(List.of(last.postId()),tail.items().stream().map(CommunityGallery.Card::postId).toList());
            assertNull(tail.nextCursor());
            assertEquals("RANK_EXPIRED",assertThrows(ApiException.class,
                    () -> gallery.list("hot","PRODUCT",null,head.nextCursor(),1)).code());
            when(rank.load(snapshotId)).thenThrow(new org.springframework.data.redis.RedisConnectionFailureException("fixture"));
            var fallback = gallery.list("hot","PRODUCT",null,head.nextCursor(),1).getBody();
            assertEquals("new",fallback.sort());
            assertEquals("RANK_UNAVAILABLE",fallback.fallback());
        } finally {
            for (String extra : extras) {
                for (String table : List.of("post_review","post_tag")) {
                    db.update("DELETE FROM "+table+" WHERE post_id IN (SELECT post_id FROM community_post WHERE asset_id=?)",id(extra));
                }
                db.update("DELETE FROM community_post WHERE asset_id=?",id(extra));
                db.update("DELETE FROM asset_thumbnail WHERE asset_id=?",id(extra));
                db.update("DELETE FROM asset WHERE asset_id=?",id(extra));
            }
        }
    }

    @Test
    void disabledFeatureAllowsRemovalAndBlockedPostsCannotBeResubmitted() {
        var live = approve(posts.configure(owner,asset,input(3,0,true)));
        var disabled = new CommunityPosts(db,tx,json,false,"community-test-key",new AssetPublication(false));
        assertThrows(ApiException.class,() -> disabled.authorized(live.postId()));
        var hidden = disabled.configure(owner,asset,new CommunityPosts.Input(3L,live.revision(),false,null,null,null,null));
        assertEquals("HIDDEN",hidden.status());
        assertThrows(ApiException.class,() -> disabled.configure(owner,asset,input(3,hidden.revision(),true)));
        db.update("UPDATE community_post SET status='BLOCKED' WHERE post_id=?",id(live.postId()));
        var removed = posts.configure(owner,asset,new CommunityPosts.Input(3L,hidden.revision(),false,null,null,null,null));
        assertEquals("BLOCKED",removed.status());
        assertEquals("POST_BLOCKED",assertThrows(ApiException.class,() -> posts.configure(owner,asset,input(3,removed.revision(),true))).code());
    }

    @Test
    void validatesThePublishedAssetAndOfficialVocabularyBeforeCreatingAnyPost() {
        db.update("UPDATE asset SET visibility='PRIVATE',share_token=NULL WHERE asset_id=?",id(asset));
        assertEquals("SHARE_UNAVAILABLE",assertThrows(ApiException.class,() -> posts.configure(owner,asset,input(3,0,false))).code());
        db.update("UPDATE asset SET visibility='PUBLIC',share_token=? WHERE asset_id=?",token,id(asset));
        for (var tags : List.of(List.of("unknown"),List.of("warm","warm"),List.of("warm","minimal","studio","daylight"))) {
            assertEquals("INVALID_ARGUMENT",assertThrows(ApiException.class,() -> posts.configure(owner,asset,
                    new CommunityPosts.Input(3L,0L,true,false,"标题","PRODUCT",tags))).code());
        }
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM community_post WHERE asset_id=?",Long.class,id(asset)));
        var pending = posts.configure(owner,asset,input(3,0,false));
        var rejected = posts.decide(pending.postId(),decision(pending.revision(),"REJECTED"));
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM user_message WHERE user_id=?",Long.class,owner));
        assertThrows(ApiException.class,() -> posts.decide(pending.postId(),decision(pending.revision(),"REJECTED")));
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM user_message WHERE user_id=?",Long.class,owner));
        assertEquals("REJECTED",rejected.status());
    }

    @Test
    void firstApplicationRejectsAConcurrentConflictingDraftButAllowsAnIdenticalReplay() throws Exception {
        var start = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(2);
        var first = input(3,0,false);
        var second = new CommunityPosts.Input(3L,0L,true,true,"另一页的草稿","PRODUCT",List.of("minimal"));
        try {
            var races = List.of(first,second).stream().map(draft -> pool.submit(() -> {
                start.await();
                try { return posts.configure(owner,asset,draft); }
                catch (ApiException conflict) {
                    assertEquals("VERSION_CONFLICT",conflict.code());
                    return null;
                }
            })).toList();
            start.countDown();
            var left = races.get(0).get(10,TimeUnit.SECONDS);
            var right = races.get(1).get(10,TimeUnit.SECONDS);
            assertTrue((left == null) != (right == null));
            var saved = left == null ? right : left;
            assertEquals(1,saved.revision());
            assertEquals(saved,posts.configure(owner,asset,left == null ? second : first));
            assertEquals(saved,posts.owned(owner,asset));
            assertEquals("VERSION_CONFLICT",assertThrows(ApiException.class,() -> posts.configure(owner,asset,
                    new CommunityPosts.Input(3L,0L,false,null,null,null,null))).code());
        } finally { pool.shutdownNow(); }
    }

    @Test
    void pendingListCanReadDuringWithdrawalAndFiltersTheCommittedChange() throws Exception {
        var pending = posts.configure(owner,asset,input(3,0,true));
        var expected = posts.review(pending.postId());
        var changed = new CountDownLatch(1);
        var commit = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var writer = pool.submit(() -> tx.executeWithoutResult(status -> {
                assets.withdraw(owner,asset,new AssetController.Version(3L));
                changed.countDown();
                try { assertTrue(commit.await(10,TimeUnit.SECONDS)); }
                catch (InterruptedException interrupted) { throw new IllegalStateException(interrupted); }
            }));
            assertTrue(changed.await(10,TimeUnit.SECONDS));
            var listing = pool.submit(posts::pending);
            assertEquals(List.of(expected),listing.get(3,TimeUnit.SECONDS).items());
            commit.countDown();
            writer.get(10,TimeUnit.SECONDS);
            assertTrue(posts.pending().items().isEmpty());
            assertEquals("VERSION_CONFLICT",assertThrows(ApiException.class,
                    () -> posts.decide(pending.postId(),decision(pending.revision(),"APPROVED"))).code());
        } finally {
            commit.countDown();
            pool.shutdownNow();
        }
    }

    private CommunityPosts.Owner approve(CommunityPosts.Owner pending) {
        return posts.decide(pending.postId(),decision(pending.revision(),"APPROVED"));
    }
    private static CommunityPosts.Input input(long shareVersion,long revision,boolean remix) {
        return new CommunityPosts.Input(shareVersion,revision,true,remix,"窗边的白瓷杯","PRODUCT",List.of("warm"));
    }
    private static CommunityPosts.Decision decision(long revision,String outcome) {
        return new CommunityPosts.Decision(revision,outcome,"reviewer-1","REJECTED".equals(outcome) ? "请修改文案" : "","内部审核备注");
    }
}
