package com.lingcanvas.ai.creation;

import com.lingcanvas.ai.creation.api.ApiException;
import com.lingcanvas.ai.creation.api.CreationApi;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import static com.lingcanvas.ai.trade.Trade.USER;
import static com.lingcanvas.ai.trade.Trade.id;
import static org.springframework.http.HttpStatus.NOT_FOUND;

@CreationApi
class InboxController {
    record Target(String type, String id) {}
    record Message(String messageId, InboxNotice.Kind kind, String title, Target target, Instant createdAt, Instant readAt)
            implements CreationHistory.Entry {
        @Override public String id() { return messageId; }
    }
    record Listing(List<Message> items, String nextCursor, long unreadCount) {}
    record Read(Instant readAt, long unreadCount) {}
    private final JdbcTemplate db;
    private final CreationHistory cursors;
    private final TransactionTemplate tx;
    private final InboxStreams streams;

    InboxController(JdbcTemplate db, CreationHistory cursors, TransactionTemplate transactions, InboxStreams streams) {
        this.db = db;
        this.cursors = cursors;
        this.tx = new TransactionTemplate(transactions.getTransactionManager());
        this.tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.streams = streams;
    }

    @GetMapping("/api/messages")
    ResponseEntity<Listing> list(@RequestHeader(USER) long user, @RequestParam(name="cursor",required=false) String cursor,
            @RequestParam(name="limit",defaultValue="20") int limit,
            @RequestParam(name="unreadOnly",defaultValue="false") boolean unreadOnly) {
        String scope = "inbox:v1:" + unreadOnly;
        var after = cursors.position(user,scope,cursor,limit);
        var rows = db.query("""
                SELECT message_id,kind,target_json->>'$.id' target_id,created_at,read_at
                  FROM user_message WHERE user_id=? AND (?=FALSE OR read_at IS NULL)
                   AND (created_at<? OR (created_at=? AND message_id<?))
                 ORDER BY created_at DESC,message_id DESC LIMIT ?
                """,(r,n) -> {
            var kind = InboxNotice.Kind.valueOf(r.getString("kind"));
            return new Message(r.getString("message_id"),kind,kind.title,new Target(kind.target,r.getString("target_id")),
                    instant(r.getObject("created_at",LocalDateTime.class)),instant(r.getObject("read_at",LocalDateTime.class)));
        },user,unreadOnly,after.at(),after.at(),after.id(),limit+1);
        var page = cursors.page(user,scope,rows,limit);
        return response(new Listing(page.items(),page.nextCursor(),unread(db,user)));
    }

    @PutMapping("/api/messages/{messageId}/read")
    ResponseEntity<Read> read(@RequestHeader(USER) long user, @PathVariable("messageId") String messageId) {
        long message = id(messageId);
        return response(tx.execute(status -> {
            db.update("UPDATE user_message SET read_at=UTC_TIMESTAMP(3) WHERE user_id=? AND message_id=? AND read_at IS NULL",
                    user,message);
            var readAt = db.query("""
                    SELECT read_at FROM user_message WHERE user_id=? AND message_id=?
                    """,(r,n) -> r.getObject(1,LocalDateTime.class),user,message)
                    .stream().findFirst().orElseThrow(() -> new ApiException(NOT_FOUND,"MESSAGE_NOT_FOUND","未找到该消息。",null));
            return new Read(instant(readAt),unread(db,user));
        }));
    }

    @GetMapping("/api/messages/stream")
    ResponseEntity<SseEmitter> stream(@RequestHeader(USER) long user) {
        return ResponseEntity.ok().contentType(MediaType.TEXT_EVENT_STREAM)
                .header("Cache-Control","private, no-store, no-transform")
                .header("X-Accel-Buffering","no")
                .body(streams.open(user));
    }

    static long unread(JdbcTemplate db, long user) {
        return db.queryForObject("SELECT COUNT(*) FROM user_message WHERE user_id=? AND read_at IS NULL",Long.class,user);
    }

    private static Instant instant(LocalDateTime value) {
        return value == null ? null : value.toInstant(ZoneOffset.UTC);
    }

    private static <T> ResponseEntity<T> response(T result) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result);
    }
}
