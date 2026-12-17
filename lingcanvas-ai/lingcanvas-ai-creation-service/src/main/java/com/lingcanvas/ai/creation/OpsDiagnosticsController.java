package com.lingcanvas.ai.creation;

import com.lingcanvas.ai.creation.api.CreationApi;
import com.lingcanvas.ai.creation.ops.OpsRoles;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import static com.lingcanvas.ai.trade.Trade.USER;
import static com.lingcanvas.ai.trade.Trade.id;

@CreationApi
@RestController
@RequestMapping("/api/ops")
class OpsDiagnosticsController {
    private final OpsDiagnostics diagnostics;
    private final OpsRoles roles;

    OpsDiagnosticsController(OpsDiagnostics diagnostics,OpsRoles roles) {
        this.diagnostics=diagnostics;
        this.roles=roles;
    }

    @GetMapping("/tasks")
    ResponseEntity<CreationHistory.Page<OpsDiagnostics.Task>> tasks(@RequestHeader(USER) long actor,
            @RequestParam(name="status",required=false) String status,
            @RequestParam(name="batchId",required=false) String batch,
            @RequestParam(name="taskId",required=false) String task,
            @RequestParam(name="providerId",required=false) String provider,
            @RequestParam(name="from",required=false) String from,
            @RequestParam(name="to",required=false) String to,
            @RequestParam(name="cursor",required=false) String cursor,
            @RequestParam(name="limit",defaultValue="20") int limit) {
        roles.requireViewer(actor);
        return noStore(diagnostics.tasks(actor,new OpsDiagnostics.TaskFilter(status,batch,task,provider,from,to),cursor,limit));
    }

    @GetMapping("/tasks/{id}")
    ResponseEntity<OpsDiagnostics.Detail> task(@RequestHeader(USER) long actor,@PathVariable("id") String task) {
        roles.requireViewer(actor);
        return noStore(diagnostics.task(id(task)));
    }

    @GetMapping("/audit")
    ResponseEntity<CreationHistory.Page<OpsDiagnostics.Audit>> audit(@RequestHeader(USER) long actor,
            @RequestParam(name="actorId",required=false) String operator,
            @RequestParam(name="action",required=false) String action,
            @RequestParam(name="targetId",required=false) String target,
            @RequestParam(name="from",required=false) String from,
            @RequestParam(name="to",required=false) String to,
            @RequestParam(name="cursor",required=false) String cursor,
            @RequestParam(name="limit",defaultValue="20") int limit) {
        roles.requireAuditor(actor);
        return noStore(diagnostics.audit(actor,new OpsDiagnostics.AuditFilter(operator,action,target,from,to),cursor,limit));
    }

    private static <T> ResponseEntity<T> noStore(T body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }
}
