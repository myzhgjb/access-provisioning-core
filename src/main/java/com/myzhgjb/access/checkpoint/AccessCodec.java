package com.myzhgjb.access.checkpoint;

import com.myzhgjb.access.domain.AccessRequest;
import com.myzhgjb.access.domain.ApprovalStep;
import com.myzhgjb.access.domain.Grant;
import com.myzhgjb.access.domain.PermissionTemplate;
import com.myzhgjb.access.statemachine.RequestState;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 检查点快照与领域对象之间的编解码。
 *
 * <p>恢复时必须把授权台账（每条 grant 的到期时间与回收状态）一起还原，
 * 否则重启后会把已经发出的授权当成"没发过"，重复开通。</p>
 */
public final class AccessCodec {

    private AccessCodec() {
    }

    @SuppressWarnings("unchecked")
    public static AccessRequest decode(Map<String, Object> v) {
        List<String> actions = new ArrayList<>();
        Object rawActions = v.get("requestedActions");
        if (rawActions instanceof List<?> list) {
            for (Object o : list) {
                actions.add(String.valueOf(o));
            }
        }
        AccessRequest r = new AccessRequest(
                (String) v.get("id"),
                (String) v.get("requester"),
                (String) v.get("resource"),
                PermissionTemplate.of((String) v.get("templateCode")),
                actions,
                v.get("durationDays") == null ? 1 : ((Number) v.get("durationDays")).intValue(),
                (String) v.get("justification"));

        String state = (String) v.get("state");
        if (state != null) {
            r.restoreState(RequestState.valueOf(state));
        }
        r.setRunId((String) v.get("runId"));
        r.setLastCompletedStep((String) v.get("lastCompletedStep"));
        r.setCurrentApprovalId((String) v.get("currentApprovalId"));
        r.setExpiresAt(instantOf(v.get("expiresAt")));
        r.setRevokedAt(instantOf(v.get("revokedAt")));
        r.setRevokeReason((String) v.get("revokeReason"));

        Object sod = v.get("sodViolations");
        if (sod instanceof List<?> list) {
            for (Object o : list) {
                r.getSodViolations().add(String.valueOf(o));
            }
        }

        List<Map<String, Object>> steps = (List<Map<String, Object>>) v.get("approvalSteps");
        if (steps != null) {
            for (Map<String, Object> sv : steps) {
                ApprovalStep s = new ApprovalStep((String) sv.get("role"));
                String status = (String) sv.get("status");
                s.restore(status == null ? ApprovalStep.Status.WAITING : ApprovalStep.Status.valueOf(status),
                        (String) sv.get("operator"), (String) sv.get("comment"),
                        instantOf(sv.get("decidedAt")), (String) sv.get("approvalId"));
                r.getApprovalSteps().add(s);
            }
        }

        List<Map<String, Object>> grants = (List<Map<String, Object>>) v.get("grants");
        if (grants != null) {
            for (Map<String, Object> gv : grants) {
                Grant g = new Grant(
                        (String) gv.get("grantId"),
                        (String) gv.get("resource"),
                        (String) gv.get("action"),
                        instantOf(gv.get("grantedAt")),
                        instantOf(gv.get("expiresAt")),
                        (String) gv.get("idempotencyKey"));
                g.restoreRevoked(instantOf(gv.get("revokedAt")), (String) gv.get("revokeReason"));
                r.getGrants().add(g);
            }
        }
        return r;
    }

    private static Instant instantOf(Object o) {
        if (o == null) {
            return null;
        }
        try {
            return Instant.parse(o.toString());
        } catch (RuntimeException e) {
            return null;
        }
    }
}
