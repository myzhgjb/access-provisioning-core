package com.myzhgjb.access.engine;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.myzhgjb.access.approval.ApprovalGate;
import com.myzhgjb.access.approval.PendingApproval;
import com.myzhgjb.access.audit.AuditService;
import com.myzhgjb.access.checkpoint.AccessCodec;
import com.myzhgjb.access.checkpoint.Checkpoint;
import com.myzhgjb.access.checkpoint.CheckpointStore;
import com.myzhgjb.access.domain.AccessRequest;
import com.myzhgjb.access.domain.ApprovalStep;
import com.myzhgjb.access.domain.Grant;
import com.myzhgjb.access.domain.PermissionTemplate;
import com.myzhgjb.access.idempotency.IdempotencyService;
import com.myzhgjb.access.statemachine.RequestState;
import jakarta.annotation.PostConstruct;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 权限开通引擎。
 *
 * <p>三条硬规则：</p>
 * <ol>
 *   <li><b>最小权限</b>：申请动作超出模板要打"额外审批"标记，且期限不得超模板上限；</li>
 *   <li><b>职责分离</b>：申请人不能审批自己的申请，代码里直接比对；</li>
 *   <li><b>到期回收</b>：授权带 expiresAt，扫描器到点自动回收，不依赖人记得。</li>
 * </ol>
 */
@Service
public class AccessEngine {

    /** 进入"即将到期"的提前量 */
    public static final Duration EXPIRING_WINDOW = Duration.ofHours(24);

    private final Map<String, AccessRequest> requests = new ConcurrentHashMap<>();
    /** 真实发出的授权流水，用来证明"重复开通不重复授权" */
    private final List<String> grantLog = new CopyOnWriteArrayList<>();

    private final CheckpointStore checkpointStore;
    private final IdempotencyService idempotency;
    private final ApprovalGate approvalGate;
    private final AuditService audit;
    private final ObjectMapper mapper = new ObjectMapper();

    public AccessEngine(CheckpointStore checkpointStore,
                        IdempotencyService idempotency,
                        ApprovalGate approvalGate,
                        AuditService audit) {
        this.checkpointStore = checkpointStore;
        this.idempotency = idempotency;
        this.approvalGate = approvalGate;
        this.audit = audit;
    }

    @PostConstruct
    public void recoverUnfinished() {
        for (String runId : checkpointStore.listRuns()) {
            Optional<Checkpoint> last = checkpointStore.loadLatest(runId);
            if (last.isEmpty()) {
                continue;
            }
            try {
                @SuppressWarnings("unchecked")
                Map<String, Object> payload = mapper.readValue(last.get().payload(), Map.class);
                AccessRequest r = AccessCodec.decode(payload);
                if (!r.getState().isTerminal()) {
                    requests.putIfAbsent(r.getId(), r);
                }
            } catch (Exception e) {
                System.err.println("[恢复] 检查点解析失败 run=" + runId + " : " + e.getMessage());
            }
        }
    }

    // ---------------------------------------------------------------- 创建与提交

    public AccessRequest create(String requester, String resource, String templateCode,
                                List<String> actions, int durationDays, String justification) {
        String id = "ACR-" + System.currentTimeMillis() % 1_000_000
                + "-" + (int) (Math.random() * 900 + 100);
        List<String> acts = (actions == null || actions.isEmpty()) ? List.of("read") : actions;
        AccessRequest r = new AccessRequest(id, requester, resource,
                PermissionTemplate.of(templateCode), acts, durationDays, justification);
        r.setRunId("RUN-" + id);
        requests.put(id, r);
        checkpoint(r, "submitted");
        audit.record(id, "submit", requester, "create",
                "申请 " + resource + " 的 " + acts + " 权限，" + r.effectiveDurationDays() + " 天", 0, "ok");
        return r;
    }

    public Map<String, Object> submit(String id) {
        AccessRequest r = require(id);
        synchronized (r) {
            if (r.getState() != RequestState.SUBMITTED) {
                throw new IllegalStateException("只有已提交状态可以进入审批，当前为 " + r.getState().label());
            }
            long t0 = System.currentTimeMillis();
            r.buildApprovalChain();
            r.moveTo(RequestState.MANAGER_APPROVAL);
            ApprovalStep first = r.nextWaitingStep();
            PendingApproval ap = approvalGate.request(id, "approve:" + first.getRole(),
                    "申请 " + r.getResource() + " 的 " + r.getRequestedActions().size()
                            + " 项权限（" + r.effectiveDurationDays() + " 天）",
                    first.getRole(), 0, checkpointStore.count(r.getRunId()) + 1);
            first.markPending(ap.getApprovalId());
            r.setCurrentApprovalId(ap.getApprovalId());
            checkpoint(r, "manager_approval_started");
            audit.record(id, "approval", "系统", "request",
                    "提交部门主管审批" + (r.needsExtraApproval()
                            ? "；超出模板动作 " + r.extraActions() + "，需额外审批" : ""),
                    System.currentTimeMillis() - t0, "pending");

            Map<String, Object> m = new LinkedHashMap<>();
            m.put("request", r.toView());
            m.put("approval", ap.toView());
            return m;
        }
    }

    // ---------------------------------------------------------------- 审批

    /**
     * 逐级审批。部门主管签完自动流转到安全审核，安全审核签完进入开通阶段。
     *
     * <p>职责分离在这里是硬校验：申请人自己来点审批，直接抛异常并记入 sodViolations。</p>
     */
    public Map<String, Object> approveStep(String approvalId, String operator, String comment) {
        PendingApproval ap = approvalGate.get(approvalId);
        if (!ap.isPending()) {
            throw new IllegalStateException("该审批已处理，不能重复决策");
        }
        AccessRequest r = loadOrGet(ap.getSubjectId());
        synchronized (r) {
            if (operator != null && operator.equals(r.getRequester())) {
                String msg = "职责分离校验失败：" + operator + " 既是申请人又是审批人";
                if (!r.getSodViolations().contains(msg)) {
                    r.getSodViolations().add(msg);
                }
                checkpoint(r, "sod_blocked");
                audit.record(r.getId(), "approval", operator, "sod_blocked", msg, 0, "rejected");
                throw new IllegalStateException(msg);
            }
            ApprovalStep step = r.step(ap.getRequiredRole());
            if (step == null) {
                throw new IllegalStateException("审批链路里没有角色: " + ap.getRequiredRole());
            }
            step.approve(operator, comment);
            approvalGate.approve(approvalId, operator, comment);
            r.setCurrentApprovalId(null);
            checkpoint(r, "approval_" + step.getRole());
            audit.record(r.getId(), "approval", operator, "approve",
                    step.getRole() + " 审批通过", 0, "ok");

            Map<String, Object> m = new LinkedHashMap<>();
            if ("部门主管".equals(step.getRole())) {
                r.moveTo(RequestState.SECURITY_REVIEW);
                ApprovalStep next = r.nextWaitingStep();
                if (next == null) {
                    throw new IllegalStateException("审批链路缺少安全审核节点");
                }
                PendingApproval nextAp = approvalGate.request(r.getId(), "approve:" + next.getRole(),
                        "安全审核：" + r.getResource() + " 的 " + r.getRequestedActions()
                                + (r.needsExtraApproval() ? "（含超模板动作，需额外审批）" : ""),
                        next.getRole(), 0, checkpointStore.count(r.getRunId()) + 1);
                next.markPending(nextAp.getApprovalId());
                r.setCurrentApprovalId(nextAp.getApprovalId());
                checkpoint(r, "security_review_started");
                m.put("approval", nextAp.toView());
                m.put("nextRole", next.getRole());
            } else {
                r.moveTo(RequestState.PROVISIONING);
                checkpoint(r, "provisioning");
                audit.record(r.getId(), "approval", operator, "all_approved",
                        "两级审批完成，进入开通阶段", 0, "ok");
            }
            m.put("request", r.toView());
            return m;
        }
    }

    public Map<String, Object> rejectStep(String approvalId, String operator, String comment) {
        PendingApproval ap = approvalGate.get(approvalId);
        if (!ap.isPending()) {
            throw new IllegalStateException("该审批已处理，不能重复决策");
        }
        AccessRequest r = loadOrGet(ap.getSubjectId());
        synchronized (r) {
            ApprovalStep step = r.step(ap.getRequiredRole());
            if (step != null) {
                step.reject(operator, comment);
            }
            approvalGate.reject(approvalId, operator, comment);
            r.setCurrentApprovalId(null);
            r.moveTo(RequestState.REJECTED);
            checkpoint(r, "rejected");
            audit.record(r.getId(), "approval", operator, "reject",
                    "驳回：" + (comment == null ? "" : comment), 0, "rejected");
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("request", r.toView());
            return m;
        }
    }

    // ---------------------------------------------------------------- 开通与回收

    /**
     * 开通权限。幂等：同一 (申请, 资源, 动作) 只产生一条授权，
     * 重复点开通不会变成两倍权限。
     */
    public Map<String, Object> provision(String id) {
        AccessRequest r = require(id);
        synchronized (r) {
            Map<String, Object> m = new LinkedHashMap<>();
            if (r.getState() == RequestState.ACTIVE || r.getState() == RequestState.EXPIRING) {
                m.put("provisioned", false);
                m.put("message", "已开通，重复请求被幂等拦截");
                m.put("request", r.toView());
                return m;
            }
            if (r.getState() != RequestState.PROVISIONING) {
                throw new IllegalStateException("只有开通中状态可以执行开通，当前为 " + r.getState().label());
            }
            long t0 = System.currentTimeMillis();
            Instant now = Instant.now();
            Instant expiresAt = now.plus(Duration.ofDays(r.effectiveDurationDays()));
            r.setExpiresAt(expiresAt);

            int created = 0;
            for (String action : r.getRequestedActions()) {
                String key = idempotency.key("grant:" + r.getId() + ":" + r.getResource() + ":" + action,
                        r.getRequester() + "#" + r.effectiveDurationDays());
                Boolean added = idempotency.execute(key, () -> {
                    Grant g = new Grant("GR-" + Math.abs(key.hashCode() % 100000),
                            r.getResource(), action, now, expiresAt, key);
                    boolean isNew = r.addGrantIfAbsent(g);
                    if (isNew) {
                        grantLog.add(r.getId() + ":" + r.getResource() + ":" + action);
                    }
                    return isNew;
                }, String::valueOf, Boolean::valueOf);
                if (Boolean.TRUE.equals(added)) {
                    created++;
                }
            }
            r.moveTo(RequestState.ACTIVE);
            checkpoint(r, "active");
            audit.record(id, "provision", "权限平台", "provision",
                    "新增授权 " + created + " 条，到期时间 " + expiresAt, System.currentTimeMillis() - t0, "ok");
            m.put("provisioned", true);
            m.put("created", created);
            m.put("request", r.toView());
            return m;
        }
    }

    /**
     * 到期扫描：24 小时内到期 → EXPIRING；已过期 → REVOKED 并逐条回收授权。
     * 时间由调用方传入，测试里可以精确构造"两天后"。
     */
    public Map<String, Object> sweep(Instant now) {
        int toExpiring = 0;
        int revoked = 0;
        for (AccessRequest r : requests.values()) {
            synchronized (r) {
                if (r.getExpiresAt() == null) {
                    continue;
                }
                if (r.getState() == RequestState.ACTIVE
                        && !r.getExpiresAt().isAfter(now.plus(EXPIRING_WINDOW))) {
                    r.moveTo(RequestState.EXPIRING);
                    checkpoint(r, "expiring");
                    audit.record(r.getId(), "lifecycle", "扫描器", "expiring",
                            "授权将在 " + r.hoursToExpiry(now) + " 小时内到期，已提醒", 0, "ok");
                    toExpiring++;
                }
                if ((r.getState() == RequestState.ACTIVE || r.getState() == RequestState.EXPIRING)
                        && !r.getExpiresAt().isAfter(now)) {
                    r.moveTo(RequestState.REVOKED);
                    r.setRevokedAt(now);
                    r.setRevokeReason("临时权限到期自动回收");
                    for (Grant g : r.getGrants()) {
                        g.revoke(now, "到期自动回收");
                    }
                    checkpoint(r, "revoked");
                    audit.record(r.getId(), "lifecycle", "扫描器", "auto_revoke",
                            "授权已到期，自动回收 " + r.getGrants().size() + " 条", 0, "ok");
                    revoked++;
                }
            }
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("now", now.toString());
        m.put("movedToExpiring", toExpiring);
        m.put("revoked", revoked);
        return m;
    }

    /** 人工回收：ACTIVE / EXPIRING → REVOKED */
    public Map<String, Object> revoke(String id, String operator, String reason) {
        AccessRequest r = require(id);
        synchronized (r) {
            Map<String, Object> m = new LinkedHashMap<>();
            if (r.getState() == RequestState.REVOKED) {
                m.put("revoked", false);
                m.put("message", "该申请已回收，重复请求被幂等拦截");
                m.put("request", r.toView());
                return m;
            }
            if (r.getState() != RequestState.ACTIVE && r.getState() != RequestState.EXPIRING) {
                throw new IllegalStateException("只有已生效或即将到期的授权可以回收，当前为 "
                        + r.getState().label());
            }
            Instant now = Instant.now();
            r.moveTo(RequestState.REVOKED);
            r.setRevokedAt(now);
            r.setRevokeReason(reason == null || reason.isBlank() ? "人工回收" : reason);
            for (Grant g : r.getGrants()) {
                g.revoke(now, r.getRevokeReason());
            }
            checkpoint(r, "revoked_manual");
            audit.record(id, "lifecycle", operator, "revoke",
                    "回收授权 " + r.getGrants().size() + " 条：" + r.getRevokeReason(), 0, "ok");
            m.put("revoked", true);
            m.put("request", r.toView());
            return m;
        }
    }

    // ---------------------------------------------------------------- 崩溃与恢复

    public Map<String, Object> simulateCrash(String id) {
        AccessRequest r = require(id);
        int seq = checkpointStore.count(r.getRunId());
        requests.remove(id);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("crashed", true);
        m.put("checkpointSeq", seq);
        m.put("memoryPurged", true);
        return m;
    }

    public AccessRequest resume(String id) {
        AccessRequest r = requests.get(id);
        if (r == null) {
            r = loadFromDisk(id);
            requests.put(id, r);
            audit.record(id, "recover", "system", "load_checkpoint",
                    "内存上下文丢失，已从检查点重建（第 " + checkpointStore.count(r.getRunId()) + " 条）", 0, "ok");
        }
        return r;
    }

    private AccessRequest loadFromDisk(String id) {
        String runId = "RUN-" + id;
        Optional<Checkpoint> last = checkpointStore.loadLatest(runId);
        if (last.isEmpty()) {
            throw new IllegalArgumentException("找不到该申请的检查点: " + id);
        }
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> payload = mapper.readValue(last.get().payload(), Map.class);
            return AccessCodec.decode(payload);
        } catch (Exception e) {
            throw new IllegalStateException("检查点解析失败: " + e.getMessage(), e);
        }
    }

    private AccessRequest loadOrGet(String id) {
        AccessRequest r = requests.get(id);
        if (r == null) {
            r = loadFromDisk(id);
            requests.put(id, r);
        }
        return r;
    }

    // ---------------------------------------------------------------- 查询

    public AccessRequest require(String id) {
        AccessRequest r = requests.get(id);
        if (r == null) {
            throw new IllegalArgumentException("申请单不存在: " + id);
        }
        return r;
    }

    public List<AccessRequest> list() {
        return requests.values().stream()
                .sorted(Comparator.comparing(AccessRequest::getCreatedAt).reversed())
                .toList();
    }

    public List<Map<String, Object>> listViews() {
        List<Map<String, Object>> list = new ArrayList<>();
        for (AccessRequest r : list()) {
            list.add(r.toView());
        }
        return list;
    }

    public List<Map<String, Object>> checkpointsOf(String id) {
        return checkpointStore.loadAll("RUN-" + id).stream()
                .map(cp -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("seq", cp.seq());
                    m.put("step", cp.step());
                    m.put("state", cp.state());
                    m.put("createdAt", cp.createdAt());
                    return m;
                }).toList();
    }

    /** 权限矩阵：模板 × 动作，前端画成对照表 */
    public List<Map<String, Object>> templates() {
        List<Map<String, Object>> list = new ArrayList<>();
        for (PermissionTemplate t : PermissionTemplate.values()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("code", t.name());
            m.put("label", t.label());
            m.put("maxDurationDays", t.maxDurationDays());
            m.put("actions", t.allowedActions());
            list.add(m);
        }
        return list;
    }

    public int grantCount(String id) {
        return (int) grantLog.stream().filter(e -> e.startsWith(id + ":")).count();
    }

    public Map<String, Object> dashboard() {
        List<AccessRequest> all = list();
        long pending = all.stream().filter(r -> r.getState() == RequestState.SUBMITTED
                || r.getState() == RequestState.MANAGER_APPROVAL
                || r.getState() == RequestState.SECURITY_REVIEW
                || r.getState() == RequestState.PROVISIONING).count();
        long active = all.stream().filter(r -> r.getState() == RequestState.ACTIVE).count();
        long expiring = all.stream().filter(r -> r.getState() == RequestState.EXPIRING).count();
        long revoked = all.stream().filter(r -> r.getState() == RequestState.REVOKED).count();
        long extra = all.stream().filter(AccessRequest::needsExtraApproval).count();

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("totalRequests", all.size());
        m.put("pendingReview", pending);
        m.put("activeGrants", active);
        m.put("expiring", expiring);
        m.put("revoked", revoked);
        m.put("extraApproval", extra);
        m.put("pendingApprovals", approvalGate.listPending().size());
        m.put("checkpointRuns", checkpointStore.listRuns().size());
        m.put("ledgerDone", idempotency.doneCount());
        m.put("events", audit.viewEvents(null));
        return m;
    }

    public void resetAll() {
        for (AccessRequest r : requests.values()) {
            checkpointStore.clear(r.getRunId());
        }
        requests.clear();
        grantLog.clear();
        approvalGate.reset();
        idempotency.reset();
        audit.reset();
    }

    private void checkpoint(AccessRequest r, String step) {
        r.setLastCompletedStep(step);
        long seq = checkpointStore.count(r.getRunId()) + 1;
        checkpointStore.append(r.getRunId(), seq, step, r.getState().name(), r.toView());
    }
}
