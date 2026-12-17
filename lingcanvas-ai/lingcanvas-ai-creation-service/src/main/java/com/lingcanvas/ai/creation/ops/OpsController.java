package com.lingcanvas.ai.creation.ops;

import com.lingcanvas.ai.creation.api.CreationApi;
import java.util.List;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import static com.lingcanvas.ai.trade.Trade.USER;

@CreationApi
@RestController
@RequestMapping("/api/ops")
class OpsController {
    private final OpsRoles roles;
    private final OpsOverview overview;

    record Identity(List<OpsRoles.Grant> roles) {}

    OpsController(OpsRoles roles, OpsOverview overview) {
        this.roles = roles;
        this.overview = overview;
    }

    @GetMapping("/me")
    ResponseEntity<Identity> me(@RequestHeader(USER) long user) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new Identity(roles.requireAny(user)));
    }

    @GetMapping("/overview")
    ResponseEntity<OpsOverview.Report> overview(@RequestHeader(USER) long user,
            @RequestParam(name = "from", required = false) String from,
            @RequestParam(name = "to", required = false) String to,
            @RequestParam(name = "providerId", required = false) String provider,
            @RequestParam(name = "modelId", required = false) String model) {
        roles.require(user, OpsRoles.Role.VIEWER);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(overview.snapshot(from,to,provider,model));
    }

    @GetMapping("/filters")
    ResponseEntity<OpsOverview.Filters> filters(@RequestHeader(USER) long user) {
        roles.requireViewer(user);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(overview.filters());
    }
}
