package com.lingcanvas.ai.trade;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.List;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/internal/reconciliation")
public class OutboxInspection {
    public enum State { FAILED, PENDING, SENDING }
    public record Event(String eventId,String topic,String bizId,String state,int attempts,
                        LocalDateTime nextSendAt,LocalDateTime leaseUntil,LocalDateTime updatedAt) {}
    public record Cursor(State state,LocalDateTime at,String eventId) {}
    public record Page(List<Event> items,Cursor nextCursor,LocalDateTime asOf) {}
    public record Lookup(List<String> eventIds) {}

    private static final String SELECT = """
            SELECT event_id,topic,biz_id,state,attempts,next_send_at,lease_until,updated_at FROM outbox_event
            """;
    private final JdbcTemplate db;

    public OutboxInspection(JdbcTemplate db) { this.db=db; }

    @GetMapping("/outbox-anomalies")
    public Page anomalies(@RequestParam("asOf") @DateTimeFormat(iso=DateTimeFormat.ISO.DATE_TIME) LocalDateTime asOf,
                          @RequestParam("state") State state,
                          @RequestParam("after") @DateTimeFormat(iso=DateTimeFormat.ISO.DATE_TIME) LocalDateTime after,
                          @RequestParam(value="afterId",defaultValue="") String afterId) {
        if (asOf==null || after==null || (!afterId.isEmpty() && !validEventId(afterId))) throw new IllegalArgumentException();
        String column=state==State.SENDING ? "lease_until" : "next_send_at";
        String index=state==State.SENDING ? "ix_lease" : "ix_ready";
        String deadline=state==State.FAILED ? "" : " AND "+column+"<=?";
        var args=new java.util.ArrayList<Object>(List.of(state.name(),after,after,afterId));
        if (state!=State.FAILED) args.add(asOf.minusMinutes(10));
        List<Event> events=db.query(SELECT+" FORCE INDEX("+index+") WHERE state=? AND ("+column
                +">? OR ("+column+"=? AND event_id>?))"+deadline+" ORDER BY "+column+",event_id LIMIT 101",
                OutboxInspection::event,args.toArray());
        Cursor next=null;
        if (events.size()>100) {
            var last=events.get(99);
            next=new Cursor(state,state==State.SENDING ? last.leaseUntil() : last.nextSendAt(),last.eventId());
        }
        return new Page(List.copyOf(events.subList(0,Math.min(100,events.size()))),next,asOf);
    }

    @PostMapping("/outbox-lookup")
    public List<Event> lookup(@RequestBody Lookup request) {
        if (request==null || request.eventIds()==null || request.eventIds().size()>100
                || request.eventIds().stream().anyMatch(id -> !validEventId(id))) throw new IllegalArgumentException();
        if (request.eventIds().isEmpty()) return List.of();
        Object[] ids=request.eventIds().stream().distinct().toArray();
        return db.query(SELECT+" WHERE event_id IN ("+String.join(",",java.util.Collections.nCopies(ids.length,"?"))+")",
                OutboxInspection::event,ids);
    }

    private static boolean validEventId(String id) {
        return id!=null && id.matches("[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}");
    }

    private static Event event(ResultSet row,int number) throws SQLException {
        return new Event(row.getString(1),row.getString(2),row.getString(3),row.getString(4),row.getInt(5),
                row.getObject(6,LocalDateTime.class),row.getObject(7,LocalDateTime.class),row.getObject(8,LocalDateTime.class));
    }
}
