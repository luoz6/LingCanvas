package com.lingcanvas.ai.creation;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lingcanvas.ai.creation.api.ApiException;
import com.lingcanvas.ai.creation.ops.OpsRoles;
import com.lingcanvas.ai.creation.ops.OpsTimeRange;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import static org.springframework.http.HttpStatus.*;

@Repository
class ReconciliationCases {
    enum Kind { PAID_NO_GRANT, PAYMENT_MISMATCH, TASK_LEDGER, FROZEN_OVERDUE, COST_UNKNOWN, OUTBOX_FAILED }
    enum Status { OPEN, CHECKING, RESOLVED, MANUAL }
    record Key(Kind kind,String type,String id) {}
    record Finding(Key key,Status status,Map<String,String> evidence,LocalDateTime next,boolean pending) {
        Finding(Key key,Status status,Map<String,String> evidence,LocalDateTime next) {
            this(key,status,evidence,next,false);
        }
    }
    record Check(long id,Key key,String token) {}
    record View(String id,Kind kind,String source,String businessId,Status status,long version,
                Map<String,String> evidence,Instant createdAt,Instant checkedAt,Instant nextCheckAt)
            implements CreationHistory.Entry {}
    record History(long version,Status status,Map<String,String> evidence,Instant checkedAt) {}
    record Detail(View item,List<History> history) {}
    record Command(Long version,@com.fasterxml.jackson.databind.annotation.JsonDeserialize(
            using=CreationTaskController.StrictText.class) String reason) {}
    record CommandResult(String caseId,String status,long version) {}
    @JsonPropertyOrder({"caseId","version","reason"})
    record CommandSnapshot(long caseId,long version,String reason) {
        List<Map<String,Object>> legacyRequests() {
            Map<String,Object> fields=Map.of("caseId",caseId,"version",version,"reason",reason);
            return List.of(
                    List.of("caseId","version","reason"),List.of("caseId","reason","version"),
                    List.of("version","caseId","reason"),List.of("version","reason","caseId"),
                    List.of("reason","caseId","version"),List.of("reason","version","caseId")
            ).stream().<Map<String,Object>>map(order -> {
                var legacy=new java.util.LinkedHashMap<String,Object>();
                order.forEach(field -> legacy.put(field,fields.get(field)));
                return legacy;
            }).toList();
        }
    }

    private static final String COLUMNS = """
            case_id,kind,biz_type,biz_id,status,version,evidence,created_at,last_checked_at,next_check_at
            """;
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final TransactionTemplate tx;
    private final CreationHistory cursors;
    private final OpsWrites writes;
    private final boolean scannerEnabled;

    ReconciliationCases(JdbcTemplate db,ObjectMapper json,TransactionTemplate transactions,
                        CreationHistory cursors,OpsWrites writes,
                        @Value("${AI_RECONCILIATION_ENABLED:false}") boolean scannerEnabled) {
        this.db=db;
        this.json=json;
        this.tx=new TransactionTemplate(transactions.getTransactionManager());
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.cursors=cursors;
        this.writes=writes;
        this.scannerEnabled=scannerEnabled;
    }

    boolean rechecksEnabled() { return scannerEnabled && writes.enabled(); }

    // Called inside the scan page transaction. The unique key also serializes concurrent sources.
    void observe(Finding finding,LocalDateTime observedAt) {
        var key=finding.key();
        String evidence=encode(finding.evidence());
        int inserted=db.update("""
                INSERT IGNORE INTO reconcile_case(kind,biz_type,biz_id,status,evidence,last_checked_at,next_check_at,is_visible,evidence_at)
                VALUES (?,?,?,?,?,UTC_TIMESTAMP(3),?,?,?)
                """,key.kind().name(),key.type(),key.id(),finding.status().name(),evidence,finding.next(),!finding.pending(),observedAt);
        var item=db.queryForObject("SELECT "+COLUMNS+"""
                 FROM reconcile_case WHERE kind=? AND biz_type=? AND biz_id=? FOR UPDATE
                """,this::view,key.kind().name(),key.type(),key.id());
        long id=Long.parseLong(item.id());
        if (inserted==1) {
            append(id);
            return;
        }
        LocalDateTime latest=db.queryForObject("""
                SELECT COALESCE(evidence_at,last_checked_at) FROM reconcile_case WHERE case_id=?
                """,LocalDateTime.class,id);
        if (latest!=null && observedAt.isBefore(latest)) return;
        if (item.status()==Status.RESOLVED
                || (item.status()!=Status.CHECKING && !item.evidence().equals(finding.evidence()))) {
            db.update("""
                    UPDATE reconcile_case SET status=?,version=version+1,evidence=?,next_check_at=?,
                           last_checked_at=UTC_TIMESTAMP(3),healthy_since=NULL,is_visible=is_visible OR ?,evidence_at=?
                     WHERE case_id=?
                    """,(item.status()==Status.MANUAL ? Status.MANUAL : finding.status()).name(),
                    evidence,finding.next(),!finding.pending(),observedAt,id);
            append(id);
        } else {
            db.update("""
                    UPDATE reconcile_case SET healthy_since=NULL,evidence_at=? WHERE case_id=?
                    """,observedAt,id);
        }
    }

    List<Check> claimDue() {
        return tx.execute(status -> {
            var ids=db.query("""
                    SELECT case_id,kind,biz_type,biz_id FROM reconcile_case
                     WHERE next_check_at<=UTC_TIMESTAMP(3) AND status IN ('OPEN','CHECKING','MANUAL')
                       AND (lease_until IS NULL OR lease_until<=UTC_TIMESTAMP(3))
                     ORDER BY next_check_at,case_id LIMIT 10 FOR UPDATE SKIP LOCKED
                    """,(r,n) -> new Check(r.getLong(1),new Key(Kind.valueOf(r.getString(2)),r.getString(3),r.getString(4)),
                            UUID.randomUUID().toString()));
            for (var row : ids) {
                db.update("""
                        UPDATE reconcile_case SET status='CHECKING',lease_token=?,lease_until=UTC_TIMESTAMP(3)+INTERVAL 2 MINUTE
                         WHERE case_id=?
                        """,row.token(),row.id());
            }
            return ids;
        });
    }

    void checked(Check check,Finding finding,boolean available,LocalDateTime observedAt,LocalDateTime now) {
        tx.executeWithoutResult(status -> {
            var prior=db.query("""
                    SELECT healthy_since,evidence,manually_escalated,COALESCE(evidence_at,last_checked_at) FROM reconcile_case
                     WHERE case_id=? AND lease_token=? AND lease_until>UTC_TIMESTAMP(3) FOR UPDATE
                    """,(r,n) -> new Prior(r.getObject(1,LocalDateTime.class),r.getString(2),r.getBoolean(3),
                    r.getObject(4,LocalDateTime.class)),check.id(),check.token());
            if (prior.isEmpty()) return;
            var previous=prior.get(0);
            if (previous.observedAt()!=null && !observedAt.isAfter(previous.observedAt())) {
                db.update("UPDATE reconcile_case SET lease_token=NULL,lease_until=NULL WHERE case_id=?",check.id());
                return;
            }
            boolean healthy=available && finding==null;
            LocalDateTime since=healthy ? (previous.healthy()==null ? now : previous.healthy()) : null;
            boolean resolved=healthy && !since.plusMinutes(1).isAfter(now);
            Status nextStatus=resolved ? Status.RESOLVED : !available ? Status.OPEN
                    : previous.escalated() ? Status.MANUAL : finding==null ? Status.OPEN : finding.status();
            LocalDateTime next=resolved ? null
                    : healthy ? since.plusMinutes(1) : finding==null ? now.plusMinutes(5) : finding.next();
            String evidence=finding!=null ? encode(finding.evidence()) : previous.evidence();
            db.update("""
                    UPDATE reconcile_case SET status=?,version=version+1,evidence=?,healthy_since=?,
                           last_checked_at=?,next_check_at=?,lease_token=NULL,lease_until=NULL,is_visible=is_visible OR ?,
                           manually_escalated=IF(?,FALSE,manually_escalated),evidence_at=?
                     WHERE case_id=?
                    """,nextStatus.name(),evidence,since,now,next,finding!=null && !finding.pending(),resolved,observedAt,check.id());
            append(check.id(),available ? (healthy ? "CONSISTENT" : "DIFFERENCE") : "SOURCE_UNAVAILABLE");
        });
    }

    private record Prior(LocalDateTime healthy,String evidence,boolean escalated,LocalDateTime observedAt) {}

    CommandResult command(long actor,long caseId,String requestKey,Command input,boolean escalate) {
        String reason=OpsWrites.requireReason(requestKey,input.version(),input.reason());
        String action=escalate ? "RECONCILIATION_ESCALATE" : "RECONCILIATION_RECHECK";
        var request=new CommandSnapshot(caseId,input.version(),reason);
        var result=writes.execute(actor,OpsRoles.Role.FINANCE,action,requestKey,reason,request,request::legacyRequests,() -> {
            if (!escalate && !scannerEnabled) {
                throw new ApiException(SERVICE_UNAVAILABLE,"RECHECK_DISABLED","后台对账已暂停，暂时无法发起复查。",null);
            }
            var before=require(caseId,true);
            boolean queued=!escalate && before.status()==Status.CHECKING;
            if (!queued && before.version()!=input.version()) {
                throw new ApiException(CONFLICT,"VERSION_CONFLICT","差异状态已更新，请刷新后重试。",null);
            }
            if (before.status()==Status.RESOLVED) {
                throw new ApiException(CONFLICT,"CASE_RESOLVED","此差异已关闭。",null);
            }
            if (queued) return new OpsWrites.Change(action,"CASE:"+caseId,summary(before),summary(before),
                    new OpsWrites.Result(before.status().name(),before.version()));
            var status=escalate ? Status.MANUAL : Status.CHECKING;
            db.update("""
                    UPDATE reconcile_case SET status=?,version=version+1,healthy_since=NULL,
                           next_check_at=TIMESTAMPADD(DAY,?,UTC_TIMESTAMP(3)),lease_token=NULL,lease_until=NULL,
                           manually_escalated=manually_escalated OR ?
                     WHERE case_id=?
                    """,status.name(),escalate ? 1 : 0,escalate,caseId);
            append(caseId,action);
            var after=require(caseId,false);
            return new OpsWrites.Change(action,"CASE:"+caseId,summary(before),summary(after),
                    new OpsWrites.Result(after.status().name(),after.version()));
        });
        return new CommandResult(Long.toString(caseId),result.status(),result.version());
    }

    CreationHistory.Page<View> list(long actor,Kind kind,Status status,String from,String to,String cursor,int limit) {
        var range=OpsTimeRange.parse(Instant.now(),from,to);
        String scope="reconciliation:"+kind+":"+status+":"+range.from()+":"+range.to();
        var after=cursors.position(actor,scope,cursor,limit);
        var rows=db.query("SELECT "+COLUMNS+"""
                 FROM reconcile_case WHERE is_visible AND (? IS NULL OR kind=?) AND (? IS NULL OR status=?)
                   AND created_at>=? AND created_at<?
                   AND (created_at<? OR (created_at=? AND case_id<?))
                 ORDER BY created_at DESC,case_id DESC LIMIT ?
                """,this::view,name(kind),name(kind),name(status),name(status),LocalDateTime.ofInstant(range.from(),ZoneOffset.UTC),
                LocalDateTime.ofInstant(range.to(),ZoneOffset.UTC),after.at(),after.at(),after.id(),limit+1);
        return cursors.page(actor,scope,rows,limit);
    }

    Detail detail(long id) {
        var item=require(id,false);
        var history=db.query("""
                SELECT version,status,evidence,checked_at FROM reconcile_history
                 WHERE case_id=? ORDER BY version DESC LIMIT 50
                """,(r,n) -> new History(r.getLong(1),Status.valueOf(r.getString(2)),decode(r.getString(3)),
                instant(r.getObject(4,LocalDateTime.class))),id);
        return new Detail(item,history);
    }

    private View require(long id,boolean lock) {
        return db.query("SELECT "+COLUMNS+" FROM reconcile_case WHERE is_visible AND case_id=?"+(lock ? " FOR UPDATE" : ""),this::view,id)
                .stream().findFirst().orElseThrow(() -> new ApiException(NOT_FOUND,"CASE_NOT_FOUND","未找到该对账差异。",null));
    }

    private static Map<String,?> summary(View item) {
        return Map.of("status",item.status().name(),"version",item.version());
    }

    private void append(long id) { append(id,"DIFFERENCE"); }

    private void append(long id,String outcome) {
        db.update("""
                INSERT INTO reconcile_history(case_id,version,status,evidence)
                SELECT case_id,version,status,JSON_SET(evidence,'$.checkResult',?) FROM reconcile_case WHERE case_id=?
                """,outcome,id);
    }

    private View view(ResultSet row,int number) throws SQLException {
        return new View(row.getString(1),Kind.valueOf(row.getString(2)),row.getString(3),row.getString(4),
                Status.valueOf(row.getString(5)),row.getLong(6),decode(row.getString(7)),
                instant(row.getObject(8,LocalDateTime.class)),instant(row.getObject(9,LocalDateTime.class)),
                instant(row.getObject(10,LocalDateTime.class)));
    }

    private String encode(Map<String,String> evidence) {
        try { return json.writeValueAsString(evidence); }
        catch (JsonProcessingException error) { throw new IllegalStateException("Invalid reconciliation evidence",error); }
    }

    private Map<String,String> decode(String evidence) {
        try { return json.readValue(evidence,new TypeReference<Map<String,String>>() {}); }
        catch (JsonProcessingException error) { throw new IllegalStateException("Invalid stored reconciliation evidence",error); }
    }

    private static String name(Enum<?> value) { return value==null ? null : value.name(); }
    private static Instant instant(LocalDateTime value) { return value==null ? null : value.toInstant(ZoneOffset.UTC); }
}
