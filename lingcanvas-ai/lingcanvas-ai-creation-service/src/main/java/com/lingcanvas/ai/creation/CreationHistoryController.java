package com.lingcanvas.ai.creation;

import com.lingcanvas.ai.creation.api.CreationApi;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;

import static com.lingcanvas.ai.trade.Trade.USER;

@CreationApi
class CreationHistoryController {
    private final CreationHistory history;

    CreationHistoryController(CreationHistory history) {
        this.history = history;
    }

    @GetMapping("/api/assets")
    ResponseEntity<CreationHistory.Page<CreationHistory.Asset>> assets(@RequestHeader(USER) long user,
            @RequestParam(name="cursor", required=false) String cursor, @RequestParam(name="limit", defaultValue="20") int limit) {
        return privateResponse(history.assets(user, cursor, limit));
    }

    @GetMapping("/api/batches")
    ResponseEntity<CreationHistory.Page<CreationHistory.Batch>> batches(@RequestHeader(USER) long user,
            @RequestParam(name="cursor", required=false) String cursor, @RequestParam(name="limit", defaultValue="20") int limit) {
        return privateResponse(history.batches(user, cursor, limit));
    }

    @GetMapping("/api/tasks/{taskId}/recipe")
    ResponseEntity<CreationHistory.Recipe> recipe(@RequestHeader(USER) long user, @PathVariable("taskId") String taskId) {
        return privateResponse(history.recipe(user, taskId));
    }

    @GetMapping("/api/assets/{assetId}/recipe")
    ResponseEntity<CreationHistory.AssetRecipe> assetRecipe(@RequestHeader(USER) long user, @PathVariable("assetId") String assetId) {
        return privateResponse(history.assetRecipe(user, assetId));
    }

    private static <T> ResponseEntity<T> privateResponse(T value) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(value);
    }
}
