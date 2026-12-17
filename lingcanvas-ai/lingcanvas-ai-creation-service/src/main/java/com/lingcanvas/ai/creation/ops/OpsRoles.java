package com.lingcanvas.ai.creation.ops;

import com.lingcanvas.ai.creation.api.ApiException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import static org.springframework.http.HttpStatus.FORBIDDEN;
import static org.springframework.http.HttpStatus.UNAUTHORIZED;

@Component
public class OpsRoles {
    public enum Role { VIEWER, REVIEWER, OPERATOR, FINANCE, AUDITOR }
    record Grant(Role role, Instant expiresAt) {}

    private static final Logger LOG = LoggerFactory.getLogger(OpsRoles.class);
    private final JdbcTemplate db;

    public OpsRoles(JdbcTemplate db) {
        this.db = db;
    }

    List<Grant> assigned(long user) {
        if (user <= 0) throw new ApiException(UNAUTHORIZED, "UNAUTHORIZED", "请先登录。", null);
        return db.query("""
                SELECT role,expires_at FROM ops_role
                 WHERE user_id=? AND revoked_at IS NULL AND (expires_at IS NULL OR expires_at>UTC_TIMESTAMP(3))
                 ORDER BY role
                """, (row, i) -> {
            var expiry = row.getObject("expires_at", LocalDateTime.class);
            return new Grant(Role.valueOf(row.getString("role")), expiry == null ? null : expiry.toInstant(ZoneOffset.UTC));
        }, user);
    }

    List<Grant> requireAny(long user) {
        var roles = assigned(user);
        if (roles.isEmpty()) throw denied("ANY");
        return roles;
    }

    public void require(long user, Role required) {
        if (assigned(user).stream().noneMatch(grant -> grant.role() == required)) throw denied(required.name());
    }

    public void requireReviewer(long user) {
        require(user, Role.REVIEWER);
    }

    public void requireViewer(long user) {
        require(user, Role.VIEWER);
    }

    public void requireAuditor(long user) {
        require(user, Role.AUDITOR);
    }

    public void lock(long user, Role role) {
        if (user <= 0) throw new ApiException(UNAUTHORIZED, "UNAUTHORIZED", "请先登录。", null);
        if (db.queryForList("""
                SELECT user_id FROM ops_role
                 WHERE user_id=? AND role=? AND revoked_at IS NULL
                   AND (expires_at IS NULL OR expires_at>UTC_TIMESTAMP(3)) FOR SHARE
                """, Long.class, user,role.name()).isEmpty()) throw denied(role.name());
    }

    private static ApiException denied(String required) {
        LOG.warn("Ops access denied requiredRole={}", required);
        return new ApiException(FORBIDDEN, "OPS_FORBIDDEN", "当前账号没有此运营权限。", null);
    }
}
