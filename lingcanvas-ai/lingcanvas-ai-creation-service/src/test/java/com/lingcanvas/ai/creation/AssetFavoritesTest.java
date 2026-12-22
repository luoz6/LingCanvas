package com.lingcanvas.ai.creation;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import static com.lingcanvas.ai.trade.Trade.id;
import static com.lingcanvas.ai.trade.Trade.newId;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

@EnabledIfEnvironmentVariable(named = "AI_CREATION_TEST_PORT", matches = "[0-9]+")
class AssetFavoritesTest {
    private final DriverManagerDataSource source = new DriverManagerDataSource(
            "jdbc:mysql://127.0.0.1:"+System.getenv("AI_CREATION_TEST_PORT")
                    +"/ai_creation_db?allowPublicKeyRetrieval=true&useSSL=false",
            "task_test",System.getenv("AI_CREATION_TEST_PASSWORD"));
    private final JdbcTemplate db = new JdbcTemplate(source);
    private final TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(source));
    private final AssetController assets = new AssetController(db,tx,mock(PrivateAssetStore.class),"",new AssetPublication(false));
    private final long owner = id(newId());
    private final long viewer = id(newId());

    @AfterEach
    void cleanup() {
        db.update("DELETE FROM asset WHERE owner_id=?",owner);
    }

    @Test
    void concurrentSavesCreateOneFavoriteAndRemovalOnlyAffectsItsOwner() throws Exception {
        var publication = publishAsset();
        var start = new CountDownLatch(1);
        var writes = IntStream.range(0,8).mapToObj(i -> CompletableFuture.supplyAsync(() -> {
            try {
                assertTrue(start.await(8,TimeUnit.SECONDS));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AssertionError(interrupted);
            }
            return assets.favorite(viewer,token(publication)).getBody();
        })).toList();
        start.countDown();
        for (var write : writes) assertEquals(publication.assetId(),write.get(10,TimeUnit.SECONDS).assetId());

        var page = assets.favorites(viewer,null);
        assertEquals("no-store",page.getHeaders().getCacheControl());
        assertEquals(1,count(viewer,publication.assetId()));
        assertEquals(publication.sharePath(),page.getBody().items().get(0).sharePath());
        assertTrue(assets.favorites(owner,null).getBody().items().isEmpty());
        assertEquals(HttpStatus.NO_CONTENT,assets.removeFavorite(owner,publication.assetId()).getStatusCode());
        assertEquals(1,count(viewer,publication.assetId()));
        for (int i=0;i<2;i++) assertEquals(HttpStatus.NO_CONTENT,
                assets.removeFavorite(viewer,publication.assetId()).getStatusCode());
        assertTrue(assets.favorites(viewer,null).getBody().items().isEmpty());
    }

    @Test
    void aCommittedWithdrawalRejectsAWaitingSaveAndHidesExistingFavorites() throws Exception {
        var publication = publishAsset();
        String token = token(publication);
        assets.favorite(owner,token);
        var pending = tx.execute(status -> {
            assets.withdraw(owner,publication.assetId(),new AssetController.Version(publication.version()));
            var waiting = CompletableFuture.supplyAsync(() -> assertThrows(ResponseStatusException.class,
                    ()->assets.favorite(viewer,token)).getStatusCode());
            long deadline = System.nanoTime()+TimeUnit.SECONDS.toNanos(8);
            while (db.queryForList("SHOW FULL PROCESSLIST").stream().noneMatch(row ->
                    String.valueOf(row.get("Info")).contains("SELECT asset_id FROM asset FORCE INDEX (PRIMARY)"))) {
                assertTrue(System.nanoTime()<deadline && !waiting.isDone(),"Expected save to wait for withdrawal");
                db.queryForObject("SELECT SLEEP(0.05)",Integer.class);
            }
            return waiting;
        });
        assertEquals(HttpStatus.NOT_FOUND,pending.get(10,TimeUnit.SECONDS));
        assertEquals(0,count(viewer,publication.assetId()));
        assertEquals(1,count(owner,publication.assetId()));
        assertTrue(assets.favorites(owner,null).getBody().items().isEmpty());
        assertEquals(HttpStatus.NOT_FOUND,assertThrows(ResponseStatusException.class,()->assets.shared(token)).getStatusCode());

        var publishedAgain = assets.publish(owner,publication.assetId(),
                new AssetController.Version(publication.version()+1)).getBody();
        assertNotEquals(publication.sharePath(),publishedAgain.sharePath());
        assertEquals(publishedAgain.sharePath(),assets.favorites(owner,null).getBody().items().get(0).sharePath());
        assertEquals(HttpStatus.NOT_FOUND,assertThrows(ResponseStatusException.class,
                ()->assets.favorite(owner,token)).getStatusCode());

        assets.withdraw(owner,publication.assetId(),new AssetController.Version(publishedAgain.version()));
        assets.removeFavorite(owner,publication.assetId());
        assertEquals(0,count(owner,publication.assetId()));
    }

    @Test
    void cursorListsOnlyPublishedFavoritesAndRemainsUsableAfterTheBoundaryIsRemoved() {
        var publications = IntStream.range(0,53).mapToObj(i->publishAsset()).toList();
        for (var publication : publications) {
            db.update("INSERT INTO asset_favorite(user_id,asset_id) VALUES (?,?)",viewer,id(publication.assetId()));
        }
        var newest = publications.get(52);
        assets.withdraw(owner,newest.assetId(),new AssetController.Version(newest.version()));
        var first = assets.favorites(viewer,null).getBody();
        assertEquals(50,first.items().size());
        assertEquals(publications.get(51).assetId(),first.items().get(0).assetId());
        assertEquals(publications.get(2).assetId(),first.items().get(49).assetId());
        assertNotNull(first.nextBefore());
        assets.removeFavorite(viewer,publications.get(2).assetId());
        var second = assets.favorites(viewer,first.nextBefore()).getBody();
        assertEquals(List.of(publications.get(1).assetId(),publications.get(0).assetId()),
                second.items().stream().map(AssetController.Favorite::assetId).toList());
        assertNull(second.nextBefore());
        assertTrue(assets.favorites(owner,first.nextBefore()).getBody().items().isEmpty());
        assertThrows(IllegalArgumentException.class,()->assets.favorites(viewer,"bad"));
    }

    private AssetController.Sharing publishAsset() {
        String asset = newId();
        db.update("""
                INSERT INTO asset(asset_id,task_id,attempt_id,owner_id,image_index,object_key,digest,audit_status)
                VALUES (?,?,?,?,0,?,?,'APPROVED')
                """,id(asset),id(newId()),id(newId()),owner,"test/"+UUID.randomUUID(),new byte[32]);
        return assets.publish(owner,asset,new AssetController.Version(0L)).getBody();
    }

    private int count(long user,String asset) {
        return db.queryForObject("SELECT COUNT(*) FROM asset_favorite WHERE user_id=? AND asset_id=?",
                Integer.class,user,id(asset));
    }

    private static String token(AssetController.Sharing share) {
        return share.sharePath().substring(share.sharePath().lastIndexOf('/')+1);
    }
}
