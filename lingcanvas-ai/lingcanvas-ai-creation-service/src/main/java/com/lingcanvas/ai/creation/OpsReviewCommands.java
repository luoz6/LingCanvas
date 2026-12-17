package com.lingcanvas.ai.creation;

import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.lingcanvas.ai.creation.api.ApiException;
import com.lingcanvas.ai.creation.community.CommunityPosts;
import com.lingcanvas.ai.creation.ops.OpsRoles;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import static com.lingcanvas.ai.creation.ops.OpsRoles.Role.REVIEWER;
import static org.springframework.http.HttpStatus.BAD_REQUEST;

@Service
class OpsReviewCommands {
    enum Action {
        APPROVE("APPROVED"), REJECT("REJECTED"), BLOCK("BLOCKED"), UNBLOCK("UNBLOCKED");
        final String outcome;
        Action(String outcome) { this.outcome=outcome; }
    }
    record Input(Long version, @JsonDeserialize(using=CreationTaskController.StrictText.class) String action,
                 @JsonDeserialize(using=CreationTaskController.StrictText.class) String reason,
                 @JsonDeserialize(using=CreationTaskController.StrictText.class) String publicReason) {}
    private record Request(String kind, long id, long version, Action action, String reason, String publicReason) {}

    private final JdbcTemplate db;
    private final OpsWrites writes;
    private final OpsRoles roles;
    private final CommunityPosts posts;

    OpsReviewCommands(JdbcTemplate db,OpsWrites writes,OpsRoles roles,CommunityPosts posts) {
        this.db=db;
        this.writes=writes;
        this.roles=roles;
        this.posts=posts;
    }

    boolean enabled() { return writes.enabled(); }

    OpsWrites.Result decide(long actor, OpsReviewQueries.Kind kind, long target, String key, Input input) {
        roles.requireReviewer(actor);
        Request request=normalize(kind,target,key,input);
        return writes.execute(actor,REVIEWER,"REVIEW_DECISION",key,request.reason(),request,() -> apply(actor,kind,request));
    }

    private OpsWrites.Change apply(long actor, OpsReviewQueries.Kind kind, Request request) {
        String before;
        OpsWrites.Result after;
        if (kind==OpsReviewQueries.Kind.ASSET) {
            var result=AssetModeration.decide(db,request.id(),request.version(),request.action().outcome,
                    Long.toString(actor),request.publicReason().isBlank() ? null : request.publicReason(),request.reason());
            before=result.before();
            after=new OpsWrites.Result(result.status(),result.version());
        } else {
            var result=posts.moderate(Long.toString(request.id()),new CommunityPosts.Decision(request.version(),
                    request.action().outcome,Long.toString(actor),request.publicReason(),request.reason()));
            before=result.before();
            after=new OpsWrites.Result(result.after().status(),result.after().revision());
        }
        return new OpsWrites.Change("REVIEW_"+request.action().name(),kind.name()+":"+request.id(),
                Map.of("status",before,"version",request.version()),Map.of("status",after.status(),"version",after.version()),after);
    }

    private static Request normalize(OpsReviewQueries.Kind kind,long target,String key,Input input) {
        if (input==null || input.action()==null) throw invalid();
        String reason=OpsWrites.requireReason(key,input.version(),input.reason());
        Action action;
        try { action=Action.valueOf(input.action()); }
        catch (IllegalArgumentException unknown) { throw invalid(); }
        String publicReason=input.publicReason()==null ? "" : input.publicReason().strip();
        if (publicReason.length()>500 || (action==Action.REJECT || action==Action.BLOCK) && publicReason.isBlank()) throw invalid();
        return new Request(kind.name(),target,input.version(),action,reason,publicReason);
    }

    private static ApiException invalid() {
        return new ApiException(BAD_REQUEST,"INVALID_REVIEW","请检查审核版本、操作和理由。",null);
    }
}
