package com.myzhgjb.access.domain;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 一条真实授权。
 *
 * <p>幂等靠 (resource, action) 唯一：同一张申请重复开通不会产生第二条授权，
 * 这样"点了两次开通"不会变成两倍权限。</p>
 */
public class Grant {

    private final String grantId;
    private final String resource;
    private final String action;
    private final Instant grantedAt;
    private final Instant expiresAt;
    private final String idempotencyKey;

    private Instant revokedAt;
    private String revokeReason;

    public Grant(String grantId, String resource, String action, Instant grantedAt,
                 Instant expiresAt, String idempotencyKey) {
        this.grantId = grantId;
        this.resource = resource;
        this.action = action;
        this.grantedAt = grantedAt;
        this.expiresAt = expiresAt;
        this.idempotencyKey = idempotencyKey;
    }

    public String getGrantId() { return grantId; }
    public String getResource() { return resource; }
    public String getAction() { return action; }
    public Instant getGrantedAt() { return grantedAt; }
    public Instant getExpiresAt() { return expiresAt; }
    public String getIdempotencyKey() { return idempotencyKey; }
    public Instant getRevokedAt() { return revokedAt; }
    public String getRevokeReason() { return revokeReason; }

    public boolean isRevoked() {
        return revokedAt != null;
    }

    public void revoke(Instant at, String reason) {
        if (isRevoked()) {
            return;
        }
        this.revokedAt = at;
        this.revokeReason = reason;
    }

    public void restoreRevoked(Instant revokedAt, String reason) {
        this.revokedAt = revokedAt;
        this.revokeReason = reason;
    }

    public Map<String, Object> toView() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("grantId", grantId);
        m.put("resource", resource);
        m.put("action", action);
        m.put("actionLabel", PermissionTemplate.actionLabel(action));
        m.put("grantedAt", grantedAt.toString());
        m.put("expiresAt", expiresAt.toString());
        m.put("idempotencyKey", idempotencyKey);
        m.put("revoked", isRevoked());
        m.put("revokedAt", revokedAt == null ? null : revokedAt.toString());
        m.put("revokeReason", revokeReason);
        return m;
    }
}
