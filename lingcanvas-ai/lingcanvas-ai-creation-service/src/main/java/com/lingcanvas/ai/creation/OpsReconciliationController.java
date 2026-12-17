package com.lingcanvas.ai.creation;

import com.lingcanvas.ai.creation.api.CreationApi;
import com.lingcanvas.ai.creation.ops.OpsRoles;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import static com.lingcanvas.ai.creation.ops.OpsRoles.Role.FINANCE;
import static com.lingcanvas.ai.trade.Trade.USER;
import static com.lingcanvas.ai.trade.Trade.id;

@CreationApi
@RequestMapping("/api/ops/discrepancies")
class OpsReconciliationController {
    record Listing(java.util.List<ReconciliationCases.View> items,String nextCursor,boolean writesEnabled,boolean rechecksEnabled) {}

    private final ReconciliationCases cases;
    private final OpsRoles roles;
    private final OpsWrites writes;

    OpsReconciliationController(ReconciliationCases cases,OpsRoles roles,OpsWrites writes) {
        this.cases=cases;
        this.roles=roles;
        this.writes=writes;
    }

    @GetMapping
    ResponseEntity<Listing> list(@RequestHeader(USER) long actor,
            @RequestParam(name="kind",required=false) ReconciliationCases.Kind kind,
            @RequestParam(name="status",required=false) ReconciliationCases.Status status,
            @RequestParam(name="from",required=false) String from,@RequestParam(name="to",required=false) String to,
            @RequestParam(name="cursor",required=false) String cursor,@RequestParam(name="limit",defaultValue="20") int limit) {
        roles.require(actor,FINANCE);
        var page=cases.list(actor,kind,status,from,to,cursor,limit);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(new Listing(page.items(),page.nextCursor(),writes.enabled(),cases.rechecksEnabled()));
    }

    @GetMapping("/{id}")
    ResponseEntity<ReconciliationCases.Detail> detail(@RequestHeader(USER) long actor,@PathVariable("id") String identifier) {
        roles.require(actor,FINANCE);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(cases.detail(id(identifier)));
    }

    @PostMapping("/{id}/recheck")
    ResponseEntity<ReconciliationCases.CommandResult> recheck(@RequestHeader(USER) long actor,@PathVariable("id") String identifier,
            @RequestHeader(name="Idempotency-Key",required=false) String key,@RequestBody ReconciliationCases.Command input) {
        return ResponseEntity.accepted().cacheControl(CacheControl.noStore()).body(cases.command(actor,id(identifier),key,input,false));
    }

    @PostMapping("/{id}/escalate")
    ResponseEntity<ReconciliationCases.CommandResult> escalate(@RequestHeader(USER) long actor,@PathVariable("id") String identifier,
            @RequestHeader(name="Idempotency-Key",required=false) String key,@RequestBody ReconciliationCases.Command input) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(cases.command(actor,id(identifier),key,input,true));
    }
}
