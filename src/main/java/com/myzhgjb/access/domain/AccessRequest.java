package com.myzhgjb.access.domain;

import com.myzhgjb.access.statemachine.RequestState;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 权限申请单聚合根。
 *
 * <p>它同时承担三件事：</p>
 * <ol>
 *   <li>最小权限校验：申请的动作是否落在模板内，超出的部分打标记；</li>
 *   <li>审批链路：部门主管 → 安全审核，两级都要签字；</li>
 *   <li>授权台账：每条授权带 (resource, action) 唯一性，到期自动回收。</li>
 * </ol>
 */
public class AccessRequest {

    private final String id;
    private final String requester;
    private final String resource;
    private final PermissionTemplate template;
    private final List<String> requestedActions;
    private final int durationDays;
    private final String justification;
    private final Instant createdAt = Instant.now();

    private RequestState state = RequestState.SUBMITTED;
    private Instant updatedAt = Instant.now();

    private String runId;
    private String lastCompletedStep;
    private String currentApprovalId;

    private final List<ApprovalStep> approvalSteps = new ArrayList<>();
    private final List<Grant> grants = new ArrayList<>();
    private final List<String> sodViolations = new ArrayList<>();

    private Instant expiresAt;
    private Instant revokedAt;
    private String revokeReason;

    public AccessRequest(String id, String requester, String resource, PermissionTemplate template,
                         List<String> requestedActions, int durationDays, String justification) {
        this.id = id;
        this.requester = requester;
        this.resource = resource;
        this.template = template;
        this.requestedActions = new ArrayList<>(requestedActions);
        this.durationDays = Math.max(1, durationDays);
        this.justification = justification;
    }

    public String getId() { return id; }
    public String getRequester() { return requester; }
    public String getResource() { return resource; }
    public PermissionTemplate getTemplate() { return template; }
    public List<String> getRequestedActions() { return requestedActions; }
    public int getDurationDays() { return durationDays; }
    public String getJustification() { return justification; }
    public Instant getCreatedAt() { return createdAt; }
    public RequestState getState() { return state; }
    public Instant getUpdatedAt() { return updatedAt; }
    public String getRunId() { return runId; }
    public void setRunId(String runId) { this.runId = runId; }
    public String getLastCompletedStep() { return lastCompletedStep; }
    public void setLastCompletedStep(String step) { this.lastCompletedStep = step; }
    public String getCurrentApprovalId() { return currentApprovalId; }
    public void setCurrentApprovalId(String id) { this.currentApprovalId = id; }
    public List<ApprovalStep> getApprovalSteps() { return approvalSteps; }
    public List<Grant> getGrants() { return grants; }
    public List<String> getSodViolations() { return sodViolations; }
    public Instant getExpiresAt() { return expiresAt; }
    public void setExpiresAt(Instant at) { this.expiresAt = at; }
    public Instant getRevokedAt() { return revokedAt; }
    public void setRevokedAt(Instant at) { this.revokedAt = at; }
    public String getRevokeReason() { return revokeReason; }
    public void setRevokeReason(String reason) { this.revokeReason = reason; }

    public void moveTo(RequestState next) {
        this.state = this.state.requireTransitionTo(next);
        this.updatedAt = Instant.now();
    }

    public void restoreState(RequestState restored) {
        this.state = restored;
        this.updatedAt = Instant.now();
    }

    /** 超出模板的动作：需要额外审批 */
    public List<String> extraActions() {
        return template.violations(requestedActions);
    }

    public boolean needsExtraApproval() {
        return !extraActions().isEmpty();
    }

    /** 实际生效的期限：不得超过模板上限 */
    public int effectiveDurationDays() {
        return Math.min(durationDays, template.maxDurationDays());
    }

    public void buildApprovalChain() {
        approvalSteps.clear();
        approvalSteps.add(new ApprovalStep("部门主管"));
        approvalSteps.add(new ApprovalStep("安全审核"));
    }

    public ApprovalStep step(String role) {
        return approvalSteps.stream().filter(s -> s.getRole().equals(role)).findFirst().orElse(null);
    }

    public ApprovalStep nextWaitingStep() {
        return approvalSteps.stream()
                .filter(s -> s.getStatus() == ApprovalStep.Status.WAITING)
                .findFirst().orElse(null);
    }

    public ApprovalStep pendingStep() {
        return approvalSteps.stream()
                .filter(s -> s.getStatus() == ApprovalStep.Status.PENDING)
                .findFirst().orElse(null);
    }

    public int approvedCount() {
        return (int) approvalSteps.stream()
                .filter(s -> s.getStatus() == ApprovalStep.Status.APPROVED).count();
    }

    /**
     * 幂等新增授权：同一 (resource, action) 只保留一条。
     * 返回 true 表示本次真的新增了授权。
     */
    public boolean addGrantIfAbsent(Grant grant) {
        boolean exists = grants.stream().anyMatch(g ->
                g.getResource().equals(grant.getResource()) && g.getAction().equals(grant.getAction()));
        if (exists) {
            return false;
        }
        grants.add(grant);
        return true;
    }

    public Grant grantOf(String action) {
        return grants.stream().filter(g -> g.getAction().equals(action)).findFirst().orElse(null);
    }

    public List<Grant> activeGrants() {
        return grants.stream().filter(g -> !g.isRevoked()).toList();
    }

    /** 距离到期还有多少小时，已回收或未生效返回 null */
    public Long hoursToExpiry(Instant now) {
        if (expiresAt == null || state == RequestState.REVOKED) {
            return null;
        }
        long minutes = Duration.between(now, expiresAt).toMinutes();
        return Math.max(0, minutes / 60);
    }

    public Map<String, Object> toView() {
        Instant now = Instant.now();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("requester", requester);
        m.put("resource", resource);
        m.put("templateCode", template.name());
        m.put("templateLabel", template.label());
        m.put("templateMaxDays", template.maxDurationDays());
        m.put("durationDays", durationDays);
        m.put("effectiveDurationDays", effectiveDurationDays());
        m.put("justification", justification);
        m.put("state", state.name());
        m.put("stateLabel", state.label());
        m.put("createdAt", createdAt.toString());
        m.put("updatedAt", updatedAt.toString());
        m.put("runId", runId);
        m.put("lastCompletedStep", lastCompletedStep);
        m.put("currentApprovalId", currentApprovalId);
        m.put("extraActions", extraActions());
        m.put("needsExtraApproval", needsExtraApproval());
        m.put("sodViolations", sodViolations);
        m.put("expiresAt", expiresAt == null ? null : expiresAt.toString());
        m.put("revokedAt", revokedAt == null ? null : revokedAt.toString());
        m.put("revokeReason", revokeReason);
        m.put("hoursToExpiry", hoursToExpiry(now));
        m.put("approvalSteps", approvalSteps.stream().map(ApprovalStep::toView).toList());
        m.put("approvedCount", approvedCount());
        m.put("grants", grants.stream().map(Grant::toView).toList());
        m.put("activeGrantCount", activeGrants().size());

        // 权限清单：每个申请的动作都标出是否在模板内、是否已授权
        List<Map<String, Object>> items = new ArrayList<>();
        for (String action : requestedActions) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("action", action);
            item.put("actionLabel", PermissionTemplate.actionLabel(action));
            item.put("inTemplate", template.allows(action));
            Grant g = grantOf(action);
            item.put("granted", g != null && !g.isRevoked());
            items.add(item);
        }
        m.put("permissionItems", items);
        m.put("allowedActions", template.allowedActions());
        return m;
    }
}
