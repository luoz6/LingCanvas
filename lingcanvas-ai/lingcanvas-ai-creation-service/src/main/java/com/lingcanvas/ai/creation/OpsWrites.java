package com.lingcanvas.ai.creation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lingcanvas.ai.creation.api.ApiException;
import com.lingcanvas.ai.creation.ops.OpsRoles;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import static org.springframework.http.HttpStatus.*;

@Service
class OpsWrites {
    record Result(String status, long version) {}
    record Change(String action, String target, Map<String,?> before, Map<String,?> after, Result result) {}
    private record Saved(byte[] hash, String status, Long version) {}
    private static final Logger LOG = LoggerFactory.getLogger(OpsWrites.class);
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final ObjectMapper json;
    private final OpsRoles roles;
    private final boolean enabled;

    OpsWrites(JdbcTemplate db,TransactionTemplate transactions,ObjectMapper json,OpsRoles roles,
              @Value("${AI_OPS_WRITES_ENABLED:false}") boolean enabled) {
        this.db=db;
        this.tx=new TransactionTemplate(transactions.getTransactionManager());
        this.tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.json=json;
        this.roles=roles;
        this.enabled=enabled;
    }

    boolean enabled() { return enabled; }

    Result execute(long actor,OpsRoles.Role role,String action,String key,String reason,Object normalized,Supplier<Change> mutation) {
        return execute(actor,role,action,key,reason,normalized,java.util.List::of,mutation);
    }

    Result execute(long actor,OpsRoles.Role role,String action,String key,String reason,Object normalized,
                   Supplier<? extends Iterable<?>> legacyRequests,Supplier<Change> mutation) {
        try {
            byte[] hash=digest(normalized);
            if (!enabled) {
                Saved saved=find(actor,action,key,false);
                roles.require(actor,role);
                if (saved!=null && saved.version()!=null) return replay(saved,hash,legacyRequests);
                throw new ApiException(SERVICE_UNAVAILABLE,"OPS_WRITES_DISABLED","运营写入暂未开放。",null);
            }
            return tx.execute(status -> {
                roles.lock(actor,role);
                db.update("""
                        INSERT INTO ops_command(actor_id,action,request_id,request_hash) VALUES (?,?,?,?)
                        ON DUPLICATE KEY UPDATE request_id=ops_command.request_id
                        """,actor,action,key,hash);
                Result saved=replay(find(actor,action,key,true),hash,legacyRequests);
                if (saved!=null) {
                    roles.require(actor,role);
                    return saved;
                }
                Change change=mutation.get();
                String trace=MDC.get("traceId");
                db.update("""
                        INSERT INTO ops_audit(actor_id,action,target,reason,before_json,after_json,trace_id,result)
                        VALUES (?,?,?,?,?,?,?,'SUCCESS')
                        """,actor,change.action(),change.target(),reason,encode(change.before()),encode(change.after()),
                        trace==null ? UUID.randomUUID().toString() : trace);
                db.update("""
                        UPDATE ops_command SET result_status=?,result_version=?
                         WHERE actor_id=? AND action=? AND request_id=?
                        """,change.result().status(),change.result().version(),actor,action,key);
                roles.require(actor,role);
                return change.result();
            });
        } catch (ApiException refused) {
            LOG.warn("Ops write refused action={} code={}",action,refused.code());
            throw refused;
        }
    }

    private Saved find(long actor,String action,String key,boolean lock) {
        return db.query("""
                SELECT request_hash,result_status,result_version FROM ops_command
                 WHERE actor_id=? AND action=? AND request_id=?
                """+(lock ? " FOR UPDATE" : ""),(row,n) -> new Saved(row.getBytes(1),row.getString(2),
                row.getObject(3,Long.class)),actor,action,key).stream().findFirst().orElse(null);
    }

    private Result replay(Saved saved,byte[] hash,Supplier<? extends Iterable<?>> legacyRequests) {
        boolean matches=MessageDigest.isEqual(saved.hash(),hash);
        if (!matches) {
            for (var legacy : legacyRequests.get()) {
                if (MessageDigest.isEqual(saved.hash(),digest(legacy))) {
                    matches=true;
                    break;
                }
            }
        }
        if (!matches) {
            throw new ApiException(CONFLICT,"IDEMPOTENCY_CONFLICT","该请求号已用于不同的运营操作。",null);
        }
        return saved.version()==null ? null : new Result(saved.status(),saved.version());
    }

    private byte[] digest(Object request) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(json.writeValueAsBytes(request));
        } catch (NoSuchAlgorithmException | java.io.IOException failure) {
            throw new IllegalStateException("Could not digest operations command",failure);
        }
    }

    private String encode(Map<String,?> snapshot) {
        try { return json.writeValueAsString(snapshot); }
        catch (java.io.IOException failure) { throw new IllegalStateException("Could not encode audit snapshot",failure); }
    }

    static String requireReason(String key,Long version,String reason) {
        String normalized=reason==null ? "" : reason.strip();
        if (key==null || !key.matches("[a-zA-Z0-9_-][a-zA-Z0-9._-]{0,95}") || version==null || version<0
                || normalized.length()<2 || normalized.length()>200) {
            throw new ApiException(BAD_REQUEST,"INVALID_OPS_COMMAND","请检查请求编号、版本和操作理由。",null);
        }
        return normalized;
    }
}
