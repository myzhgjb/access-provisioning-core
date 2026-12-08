package com.myzhgjb.access.domain;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 审批链路上的一环。
 *
 * <p>每个角色对应一条待审批记录（ApprovalGate 里持久化），
 * 上一个人签完才创建下一个人的待办——这样审批队列里永远只有"当前该谁签"。</p>
 */
public class ApprovalStep {

    public enum Status { WAITING, PENDING, APPROVED, REJECTED }

    private final String role;
    private Status status = Status.WAITING;
    private String operator;
    private String comment;
    private Instant decidedAt;
    private String approvalId;

    public ApprovalStep(String role) {
        this.role = role;
    }

    public String getRole() { return role; }
    public Status getStatus() { return status; }
    public String getOperator() { return operator; }
    public String getComment() { return comment; }
    public Instant getDecidedAt() { return decidedAt; }
    public String getApprovalId() { return approvalId; }

    public void markPending(String approvalId) {
        this.status = Status.PENDING;
        this.approvalId = approvalId;
    }

    public void approve(String operator, String comment) {
        if (status == Status.APPROVED) {
            throw new IllegalStateException("角色「" + role + "」已审批，不能重复签字");
        }
        this.status = Status.APPROVED;
        this.operator = operator;
        this.comment = comment;
        this.decidedAt = Instant.now();
    }

    public void reject(String operator, String comment) {
        if (status == Status.APPROVED) {
            throw new IllegalStateException("角色「" + role + "」已审批，不能再驳回");
        }
        this.status = Status.REJECTED;
        this.operator = operator;
        this.comment = comment;
        this.decidedAt = Instant.now();
    }

    public void restore(Status status, String operator, String comment, Instant decidedAt, String approvalId) {
        this.status = status;
        this.operator = operator;
        this.comment = comment;
        this.decidedAt = decidedAt;
        this.approvalId = approvalId;
    }

    public Map<String, Object> toView() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("role", role);
        m.put("status", status.name());
        m.put("operator", operator);
        m.put("comment", comment);
        m.put("decidedAt", decidedAt == null ? null : decidedAt.toString());
        m.put("approvalId", approvalId);
        return m;
    }
}
