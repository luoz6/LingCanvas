package com.lingcanvas.ai.creation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lingcanvas.ai.creation.api.ApiException;
import com.lingcanvas.ai.creation.api.CreationApiErrors;
import com.lingcanvas.ai.creation.community.CommunityPosts;
import com.lingcanvas.ai.creation.ops.OpsRoles;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import static com.lingcanvas.ai.creation.OpsReviewQueries.Kind.*;
import static com.lingcanvas.ai.trade.Trade.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@EnabledIfEnvironmentVariable(named="AI_CREATION_TEST_PORT",matches="[0-9]+")
class OpsReviewTest {
    private static final String KEY = "internal-review-test-".repeat(2);
    private final long asset=id(newId()), post=id(newId()), owner=id(newId()), reviewer=id(newId()), other=id(newId());
    private final DriverManagerDataSource source = new DriverManagerDataSource(
            "jdbc:mysql://127.0.0.1:"+System.getenv("AI_CREATION_TEST_PORT")+"/ai_creation_db?allowPublicKeyRetrieval=true&useSSL=false",
            "task_test",System.getenv("AI_CREATION_TEST_PASSWORD"));
    private final JdbcTemplate db = new JdbcTemplate(source);
    private final TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(source));
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    private final PrivateAssetStore store = mock(PrivateAssetStore.class);
    private final AssetController assets = new AssetController(db,tx,store,KEY,new AssetPublication(false));
    private final OpsRoles roles = new OpsRoles(db);
    private final CommunityPosts posts = new CommunityPosts(db,tx,json,true,KEY,new AssetPublication(false));
    private final OpsReviewQueries queries = new OpsReviewQueries(db,new CreationHistory(db,KEY),json);
    private final OpsReviewCommands commands = new OpsReviewCommands(db,new OpsWrites(db,tx,json,roles,true),roles,posts);
    private final OpsReviewController controller = new OpsReviewController(roles,queries,commands,store,assets);

    @BeforeEach
    void seed() throws Exception {
        db.update("""
                INSERT INTO asset(asset_id,task_id,attempt_id,owner_id,image_index,object_key,digest)
                VALUES (?,?,?,?,0,?,?)
                """,asset,id(newId()),id(newId()),owner,"qa/"+asset,new byte[32]);
        db.update("INSERT INTO ops_role(user_id,role) VALUES (?,'REVIEWER'),(?,'REVIEWER')",reviewer,other);
        when(store.readVerified(anyString(),any(byte[].class))).thenReturn(new byte[]{1,2,3});
    }

    @AfterEach
    void cleanup() {
        db.update("DELETE FROM ops_audit WHERE actor_id IN (?,?)",reviewer,other);
        db.update("DELETE FROM ops_command WHERE actor_id IN (?,?)",reviewer,other);
        db.update("DELETE FROM ops_role WHERE user_id IN (?,?)",reviewer,other);
        db.update("DELETE FROM user_message WHERE user_id=?",owner);
        db.update("DELETE FROM asset_review_history WHERE asset_id=?",asset);
        db.update("DELETE FROM asset_moderation WHERE asset_id=?",asset);
        db.update("DELETE FROM post_review WHERE post_id=?",post);
        db.update("DELETE FROM post_tag WHERE post_id=?",post);
        db.update("DELETE FROM community_post WHERE post_id=?",post);
        db.update("DELETE FROM asset WHERE asset_id=?",asset);
    }

    @Test
    void competingReviewsCommitOneHistoryAuditAndIdempotentResult() throws Exception {
        assets.submit(owner,assetId(),new AssetController.Version(0L));
        var start = new CountDownLatch(1);
        var a=CompletableFuture.supplyAsync(() -> compete(start,reviewer,"approve",decision(1,"APPROVE")));
        var b=CompletableFuture.supplyAsync(() -> compete(start,other,"reject",decision(1,"REJECT")));
        start.countDown();
        var results = List.of(a.get(12,TimeUnit.SECONDS),b.get(12,TimeUnit.SECONDS));
        assertEquals(1,results.stream().filter(OpsWrites.Result.class::isInstance).count());
        assertEquals(1,results.stream().filter("VERSION_CONFLICT"::equals).count());
        assertEquals(1,count("SELECT COUNT(*) FROM asset_review_history WHERE asset_id=?",asset));
        assertEquals(1,count("SELECT COUNT(*) FROM ops_audit WHERE target=?","ASSET:"+asset));
        boolean approved = results.get(0) instanceof OpsWrites.Result;
        long winner = approved ? reviewer : other;
        String key = approved ? "approve" : "reject";
        var original = decision(1,approved ? "APPROVE" : "REJECT");
        var saved = commands.decide(winner,ASSET,asset,key,original);
        assertEquals(2,saved.version());
        assertEquals("IDEMPOTENCY_CONFLICT",assertThrows(ApiException.class,
                () -> commands.decide(winner,ASSET,asset,key,decision(2,"BLOCK"))).code());
        assertEquals(1,count("SELECT COUNT(*) FROM ops_command WHERE actor_id IN (?,?)",reviewer,other));
        var readOnly = new OpsReviewCommands(db,new OpsWrites(db,tx,json,roles,false),roles,posts);
        assertEquals(saved,readOnly.decide(winner,ASSET,asset,key,original));
        assertEquals("OPS_WRITES_DISABLED",assertThrows(ApiException.class,
                () -> readOnly.decide(winner,ASSET,asset,"distinct",decision(2,"BLOCK"))).code());
    }

    @Test
    void blockingAssetInvalidatesOriginalAndCommunityThenUnblocksPrivately() {
        String token = publishAndList();
        assets.favorite(other,token);
        assertTrue(posts.authorized(postId()).canRemix());
        assertNotNull(posts.remix(postId(),4L));
        assertEquals("BLOCKED",commands.decide(reviewer,ASSET,asset,"block",decision(3,"BLOCK")).status());
        assertEquals(404,assertThrows(ResponseStatusException.class,() -> assets.shared(token)).getStatusCode().value());
        assertTrue(assets.favorites(other,null).getBody().items().isEmpty());
        assertEquals(404,assertThrows(ApiException.class,() -> posts.remix(postId(),4L)).status().value());
        assertEquals("HIDDEN",queries.detail(POST,post,true).item().status());
        assertFalse(queries.detail(POST,post,true).canPreview());
        assertEquals("VERSION_CONFLICT",assertThrows(ApiException.class,
                () -> queries.image(POST,post,4L)).code());
        assertEquals(409,assertThrows(ResponseStatusException.class,
                () -> assets.decide(KEY,assetId(),new AssetController.Decision(4L,"APPROVED","legacy","stale"))).getStatusCode().value());
        assertEquals("PENDING",commands.decide(reviewer,ASSET,asset,"unblock",decision(4,"UNBLOCK")).status());
        assertEquals("PRIVATE",assets.sharing(owner,assetId()).getBody().visibility());
        assertNull(assets.sharing(owner,assetId()).getBody().sharePath());
        assertEquals("HIDDEN",queries.detail(POST,post,true).item().status());
        commands.decide(reviewer,ASSET,asset,"review-again",decision(5,"APPROVE"));
        var newShare=assets.publish(owner,assetId(),new AssetController.Version(6L)).getBody();
        assertNotEquals("/api/shared-assets/"+token,newShare.sharePath());
        assertThrows(ApiException.class,() -> posts.authorized(postId()));
    }

    @Test
    void postUnblockReturnsToPendingWithRemixOff() {
        String token = publishAndList();
        var blocked=commands.decide(reviewer,POST,post,"post-block",decision(4,"BLOCK"));
        assertEquals("BLOCKED",blocked.status());
        assertThrows(ApiException.class,() -> posts.authorized(postId()));
        assertThrows(ApiException.class,() -> posts.decide(postId(),new CommunityPosts.Decision(
                blocked.version(),"APPROVED","legacy","","must not bypass block")));
        assertNotNull(assets.shared(token).getBody());
        var pending=commands.decide(reviewer,POST,post,"post-unblock",decision(5,"UNBLOCK"));
        assertEquals("PENDING",pending.status());
        assertNull(queries.detail(POST,post,true).recipe());
        assertEquals(List.of("UNBLOCKED","BLOCKED"),queries.detail(POST,post,true).history().stream()
                .map(OpsReviewQueries.History::decision).toList());
        assertThrows(ApiException.class,() -> posts.authorized(postId()));
        commands.decide(reviewer,POST,post,"post-approve",decision(6,"APPROVE"));
        assertFalse(posts.authorized(postId()).canRemix());
    }

    @Test
    void postUnblockAfterAuthorWithdrawalDoesNotRestoreConsent() {
        publishAndList();
        commands.decide(reviewer,POST,post,"block-before-withdraw",decision(4,"BLOCK"));
        assertTrue(posts.owned(owner,assetId()).listed());
        assets.withdraw(owner,assetId(),new AssetController.Version(3L));
        assets.publish(owner,assetId(),new AssetController.Version(4L));
        var hidden=commands.decide(reviewer,POST,post,"unblock-after-withdraw",decision(6,"UNBLOCK"));
        assertEquals("HIDDEN",hidden.status());
        assertFalse(posts.owned(owner,assetId()).listed());
        assertThrows(ApiException.class,() -> commands.decide(reviewer,POST,post,"invalid-approve",decision(7,"APPROVE")));
        assertThrows(ApiException.class,() -> posts.authorized(postId()));
        assertEquals(3L,db.queryForObject("SELECT share_version FROM community_post WHERE post_id=?",Long.class,post));
    }

    @Test
    void ownerMayAppealOnceAndReviewNotesRemainPrivate() {
        assets.submit(owner,assetId(),new AssetController.Version(0L));
        commands.decide(reviewer,ASSET,asset,"rejection",decision(1,"REJECT"));
        var rejected=assets.sharing(owner,assetId()).getBody();
        assertEquals(Boolean.TRUE,rejected.canAppeal());
        assertEquals("公开理由",rejected.publicReason());
        var appeal = new AssetController.Appeal(2L,"复核说明");
        assertEquals(404,assertThrows(ApiException.class,() -> assets.resubmit(other,assetId(),appeal)).status().value());
        assertEquals("PENDING",assets.resubmit(owner,assetId(),appeal).getBody().auditStatus());
        commands.decide(reviewer,ASSET,asset,"reject-again",decision(3,"REJECT"));
        assertNull(assets.sharing(owner,assetId()).getBody().canAppeal());
        assertEquals("APPEAL_UNAVAILABLE",assertThrows(ApiException.class,
                () -> assets.resubmit(owner,assetId(),new AssetController.Appeal(4L,"不能再次提交"))).code());
        var history=queries.detail(ASSET,asset,true).history();
        assertEquals(List.of("REJECTED","RESUBMITTED","REJECTED"),history.stream().map(OpsReviewQueries.History::decision).toList());
        assertEquals("复核说明",history.get(1).reason());
    }

    @Test
    void protectedPreviewRechecksExpiryAfterReadingStorage() throws Exception {
        assets.submit(owner,assetId(),new AssetController.Version(0L));
        var mvc=MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(new CreationApiErrors()).build();
        String image="/api/ops/reviews/ASSET/"+assetId()+"/image";
        mvc.perform(get(image).header(USER,owner).param("version","1"))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("OPS_FORBIDDEN"));
        verifyNoInteractions(store);
        mvc.perform(get(image).header(USER,reviewer).param("version","1"))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control","no-store"))
                .andExpect(content().bytes(new byte[]{1,2,3}));
        doAnswer(call -> {
            db.update("UPDATE ops_role SET expires_at=UTC_TIMESTAMP(3) WHERE user_id=?",reviewer);
            return new byte[]{1,2,3};
        }).when(store).readVerified(anyString(),any(byte[].class));
        mvc.perform(get(image).header(USER,reviewer).param("version","1"))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("OPS_FORBIDDEN"));
    }

    private Object compete(CountDownLatch start,long actor,String key,OpsReviewCommands.Input input) {
        try {
            assertTrue(start.await(8,TimeUnit.SECONDS));
            return commands.decide(actor,ASSET,asset,key,input);
        } catch (ApiException unavailable) {
            return unavailable.code();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }

    private String publishAndList() {
        assets.submit(owner,assetId(),new AssetController.Version(0L));
        assets.decide(KEY,assetId(),new AssetController.Decision(1L,"APPROVED","legacy","reviewed"));
        String share=assets.publish(owner,assetId(),new AssetController.Version(2L)).getBody().sharePath();
        db.update("""
                INSERT INTO community_post(post_id,asset_id,author_id,revision,share_version,title,category,alias,status,
                  allow_remix,recipe_json,submitted_at,published_at,author_listed)
                VALUES (?,?,?,4,3,'公开作品','PRODUCT','演示作者','LIVE',TRUE,
                  JSON_OBJECT('prompt','demo','modelId','301','width',768,'height',768),UTC_TIMESTAMP(3),UTC_TIMESTAMP(3),TRUE)
                """,post,asset,owner);
        return share.substring(share.lastIndexOf('/')+1);
    }

    private OpsReviewCommands.Input decision(long version,String action) {
        return new OpsReviewCommands.Input(version,action,"内部记录","公开理由");
    }

    private int count(String sql,Object... parameters) { return db.queryForObject(sql,Integer.class,parameters); }
    private String assetId() { return Long.toString(asset); }
    private String postId() { return Long.toString(post); }
}
