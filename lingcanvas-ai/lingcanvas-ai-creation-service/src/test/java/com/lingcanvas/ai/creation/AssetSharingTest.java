package com.lingcanvas.ai.creation;

import java.io.IOException;
import java.sql.SQLException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import static com.lingcanvas.ai.trade.Trade.USER;
import static com.lingcanvas.ai.trade.Trade.id;
import static com.lingcanvas.ai.trade.Trade.newId;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@EnabledIfEnvironmentVariable(named = "AI_CREATION_TEST_PORT", matches = "[0-9]+")
class AssetSharingTest {
    private static final String REVIEW_KEY = "asset-review-fixture-".repeat(2);
    private static final byte[] IMAGE = {1,2,3};
    private final DriverManagerDataSource source = new DriverManagerDataSource(
            "jdbc:mysql://127.0.0.1:"+System.getenv("AI_CREATION_TEST_PORT")
                    +"/ai_creation_db?allowPublicKeyRetrieval=true&useSSL=false",
            "task_test",System.getenv("AI_CREATION_TEST_PASSWORD"));
    private final JdbcTemplate db = new JdbcTemplate(source);
    private final TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(source));
    private final PrivateAssetStore store = mock(PrivateAssetStore.class);
    private final AssetController assets = new AssetController(db,tx,store,REVIEW_KEY,new AssetPublication(false));
    private final long owner = id(newId());
    private final long other = id(newId());
    private final String asset = newId();
    private final String objectKey = "test/"+asset;

    @BeforeEach
    void seed() throws Exception {
        db.update("""
                INSERT INTO asset(asset_id,task_id,attempt_id,owner_id,image_index,object_key,digest)
                VALUES (?,?,?,?,0,?,?)
                """,id(asset),id(newId()),id(newId()),owner,objectKey,new byte[32]);
        when(store.readVerified(eq(objectKey),any(byte[].class))).thenReturn(IMAGE);
    }

    @AfterEach
    void cleanup() {
        db.update("DELETE FROM asset WHERE asset_id=?",id(asset));
    }

    @Test
    void directSharingRequiresTheOwnerAndLeavesCommunityOptInSeparate() {
        var direct = new AssetController(db,tx,store,REVIEW_KEY,new AssetPublication(true));
        assertTrue(direct.sharing(owner,asset).getBody().directPublish());
        assertFalse(assets.sharing(owner,asset).getBody().directPublish());
        var pending = assets.submit(owner,asset,version(0)).getBody();
        assertTrue(direct.sharing(owner,asset).getBody().directPublish());
        assertNull(pending.sharePath());
        assertEquals(404,failure(()->direct.publish(other,asset,version(1))).getStatusCode().value());
        assertEquals(409,failure(()->direct.publish(owner,asset,version(0))).getStatusCode().value());
        var published = direct.publish(owner,asset,version(1)).getBody();
        assertArrayEquals(IMAGE,direct.shared(token(published)).getBody());
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM community_post WHERE asset_id=?",Integer.class,id(asset)));
        assertEquals(409,failure(()->assets.decide(REVIEW_KEY,asset,decision("APPROVED"))).getStatusCode().value());
    }

    @Test
    void approvedWorkStaysPrivateUntilPublishedAndEveryPublicationGetsANewLink() throws Exception {
        assertEquals("UNREVIEWED",assets.sharing(owner,asset).getBody().auditStatus());
        assertEquals(404,failure(()->assets.sharing(other,asset)).getStatusCode().value());
        assertEquals(404,failure(()->assets.submit(other,asset,version(0))).getStatusCode().value());
        assertEquals(409,failure(()->assets.publish(owner,asset,version(0))).getStatusCode().value());
        assertCheckConstraint(()->db.update("UPDATE asset SET visibility='PUBLIC' WHERE asset_id=?",id(asset)));
        assertCheckConstraint(()->db.update("UPDATE asset SET share_token=? WHERE asset_id=?",
                java.util.UUID.randomUUID().toString(),id(asset)));

        var pending = assets.submit(owner,asset,version(0)).getBody();
        assertEquals("PENDING",pending.auditStatus());
        assertEquals("PRIVATE",pending.visibility());
        assertEquals(409,failure(()->assets.publish(owner,asset,version(1))).getStatusCode().value());
        assertEquals(403,failure(()->assets.pending(null)).getStatusCode().value());
        assertEquals(403,failure(()->assets.preview("wrong",asset)).getStatusCode().value());
        assertEquals(403,failure(()->assets.decide(null,asset,decision("APPROVED"))).getStatusCode().value());
        assertEquals(403,failure(()->new AssetController(db,tx,store,"",new AssetPublication(false)).pending(REVIEW_KEY)).getStatusCode().value());
        verifyNoInteractions(store);
        assertEquals(asset,assets.pending(REVIEW_KEY).getBody().get(0).assetId());
        assertArrayEquals(IMAGE,assets.preview(REVIEW_KEY,asset).getBody());
        assertEquals(HttpStatus.NO_CONTENT,assets.decide(REVIEW_KEY,asset,decision("APPROVED")).getStatusCode());
        var approved = assets.sharing(owner,asset).getBody();
        assertEquals("APPROVED",approved.auditStatus());
        assertEquals("PRIVATE",approved.visibility());
        assertNull(approved.sharePath());
        assertEquals("ops",db.queryForObject("SELECT reviewed_by FROM asset WHERE asset_id=?",String.class,id(asset)));
        assertEquals(404,failure(()->assets.preview(REVIEW_KEY,asset)).getStatusCode().value());

        var first = assets.publish(owner,asset,version(2)).getBody();
        assertArrayEquals(IMAGE,assets.download(owner,asset).getBody());
        assertEquals(404,failure(()->assets.download(other,asset)).getStatusCode().value());
        assertEquals(404,failure(()->assets.withdraw(other,asset,version(3))).getStatusCode().value());
        var published = assets.shared(token(first));
        assertArrayEquals(IMAGE,published.getBody());
        assertEquals("no-store",published.getHeaders().getCacheControl());
        var withdrawn = assets.withdraw(owner,asset,version(3)).getBody();
        assertNull(withdrawn.sharePath());
        assertArrayEquals(IMAGE,assets.download(owner,asset).getBody());
        assertEquals(404,failure(()->assets.shared(token(first))).getStatusCode().value());
        assertEquals(409,failure(()->assets.publish(owner,asset,version(2))).getStatusCode().value());

        var second = assets.publish(owner,asset,version(4)).getBody();
        assertNotEquals(first.sharePath(),second.sharePath());
        assertEquals(404,failure(()->assets.shared(token(first))).getStatusCode().value());
        assertArrayEquals(IMAGE,assets.shared(token(second)).getBody());
    }

    @Test
    void rejectedWorkCannotBePublishedOrDecidedAgain() {
        assets.submit(owner,asset,version(0));
        assets.decide(REVIEW_KEY,asset,decision("REJECTED"));
        assertEquals(409,failure(()->assets.decide(REVIEW_KEY,asset,decision("APPROVED"))).getStatusCode().value());
        assertEquals(409,failure(()->assets.publish(owner,asset,version(2))).getStatusCode().value());
        assertEquals("REJECTED",assets.sharing(owner,asset).getBody().auditStatus());
        assertTrue(assets.pending(REVIEW_KEY).getBody().isEmpty());
        verifyNoInteractions(store);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false,true})
    void withdrawalDuringObjectReadInvalidatesTheInFlightLinkEvenAfterRepublishing(boolean readFails) throws Exception {
        assets.submit(owner,asset,version(0));
        assets.decide(REVIEW_KEY,asset,decision("APPROVED"));
        var first = assets.publish(owner,asset,version(2)).getBody();
        var started = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        when(store.readVerified(eq(objectKey),any(byte[].class))).thenAnswer(call -> {
            started.countDown();
            assertTrue(finish.await(8,TimeUnit.SECONDS));
            if (readFails) throw new IOException("Object read timed out");
            return IMAGE;
        });
        var pending = CompletableFuture.supplyAsync(()->failure(()->assets.shared(token(first))));
        try {
            assertTrue(started.await(8,TimeUnit.SECONDS));
            assets.withdraw(owner,asset,version(3));
            var next = assets.publish(owner,asset,version(4)).getBody();
            assertNotEquals(first.sharePath(),next.sharePath());
        } finally {
            finish.countDown();
        }
        assertEquals(404,pending.get(8,TimeUnit.SECONDS).getStatusCode().value());
    }

    @ParameterizedTest
    @ValueSource(strings = {"image/png","image/*"})
    void imageOnlyClientReceivesUncachedErrorsEvenWhenStorageFails(String accept) throws Exception {
        var mvc = MockMvcBuilders.standaloneSetup(assets).build();
        assets.submit(owner,asset,version(0));
        assets.decide(REVIEW_KEY,asset,decision("APPROVED"));
        var published = assets.publish(owner,asset,version(2)).getBody();

        mvc.perform(get(published.sharePath()).accept(accept))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL,"no-store"))
                .andExpect(content().bytes(IMAGE));
        when(store.readVerified(eq(objectKey),any(byte[].class))).thenThrow(new IOException("Object read timed out"));
        mvc.perform(get(published.sharePath()).accept(accept))
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL,"no-store"))
                .andExpect(content().bytes(new byte[0]));

        assets.withdraw(owner,asset,version(3));
        mvc.perform(get(published.sharePath()).accept(accept))
                .andExpect(status().isNotFound())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL,"no-store"))
                .andExpect(content().bytes(new byte[0]));
        mvc.perform(get("/api/assets/{assetId}",asset).header(USER,other).accept(accept))
                .andExpect(status().isNotFound())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL,"no-store"))
                .andExpect(content().bytes(new byte[0]));
        mvc.perform(get("/api/assets/{assetId}/sharing",asset).header(USER,other).accept("application/json"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("ASSET_NOT_FOUND"));
    }

    private static AssetController.Version version(long version) {
        return new AssetController.Version(version);
    }

    private static AssetController.Decision decision(String outcome) {
        return new AssetController.Decision(1L,outcome,"ops","fixture review");
    }

    private static String token(AssetController.Sharing share) {
        return share.sharePath().substring(share.sharePath().lastIndexOf('/')+1);
    }

    private static ResponseStatusException failure(org.junit.jupiter.api.function.Executable action) {
        return assertThrows(ResponseStatusException.class,action);
    }

    private static void assertCheckConstraint(org.junit.jupiter.api.function.Executable update) {
        var error = assertThrows(DataAccessException.class,update);
        assertEquals(3819,assertInstanceOf(SQLException.class,error.getMostSpecificCause()).getErrorCode());
    }
}
