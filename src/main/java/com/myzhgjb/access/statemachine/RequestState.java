package com.myzhgjb.access.statemachine;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * 权限申请状态机。
 *
 * <p>权限系统的危险在于"多给"和"忘了收"，所以状态设计围绕两件事：</p>
 * <ul>
 *   <li>开通必须走完 部门主管 → 安全审核 两级，跳不过去；</li>
 *   <li>授权生效后只有 EXPIRING / REVOKED 两个出口，不存在"永久有效"这种状态。</li>
 * </ul>
 */
public enum RequestState {

    /** 已提交 */
    SUBMITTED,
    /** 部门主管审批 */
    MANAGER_APPROVAL,
    /** 安全审核 */
    SECURITY_REVIEW,
    /** 开通中（已批准，等待执行授权） */
    PROVISIONING,
    /** 已生效 */
    ACTIVE,
    /** 即将到期（24 小时内） */
    EXPIRING,
    /** 已回收 */
    REVOKED,
    /** 已拒绝 */
    REJECTED;

    private static final Map<RequestState, Set<RequestState>> ALLOWED = new EnumMap<>(RequestState.class);

    static {
        ALLOWED.put(SUBMITTED, EnumSet.of(MANAGER_APPROVAL, REJECTED));
        ALLOWED.put(MANAGER_APPROVAL, EnumSet.of(SECURITY_REVIEW, REJECTED));
        ALLOWED.put(SECURITY_REVIEW, EnumSet.of(PROVISIONING, REJECTED));
        ALLOWED.put(PROVISIONING, EnumSet.of(ACTIVE, REJECTED));
        ALLOWED.put(ACTIVE, EnumSet.of(EXPIRING, REVOKED));
        ALLOWED.put(EXPIRING, EnumSet.of(REVOKED));
        ALLOWED.put(REVOKED, EnumSet.noneOf(RequestState.class));
        ALLOWED.put(REJECTED, EnumSet.noneOf(RequestState.class));
    }

    public boolean canTransitionTo(RequestState next) {
        return ALLOWED.getOrDefault(this, Set.of()).contains(next);
    }

    public Set<RequestState> allowedNext() {
        return ALLOWED.getOrDefault(this, Set.of());
    }

    public boolean isTerminal() {
        return this == REVOKED || this == REJECTED;
    }

    /** 是否已产生真实授权 */
    public boolean hasGrants() {
        return this == ACTIVE || this == EXPIRING || this == REVOKED;
    }

    public RequestState requireTransitionTo(RequestState next) {
        if (!canTransitionTo(next)) {
            throw new IllegalStateException(
                    "非法状态流转: " + this + " -> " + next + "，允许的下一个状态: " + allowedNext());
        }
        return next;
    }

    public String label() {
        return switch (this) {
            case SUBMITTED -> "已提交";
            case MANAGER_APPROVAL -> "主管审批";
            case SECURITY_REVIEW -> "安全审核";
            case PROVISIONING -> "开通中";
            case ACTIVE -> "已生效";
            case EXPIRING -> "即将到期";
            case REVOKED -> "已回收";
            case REJECTED -> "已拒绝";
        };
    }
}
