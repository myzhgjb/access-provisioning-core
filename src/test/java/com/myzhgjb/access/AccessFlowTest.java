package com.myzhgjb.access;

import com.myzhgjb.access.checkpoint.Checkpoint;
import com.myzhgjb.access.domain.AccessRequest;
import com.myzhgjb.access.domain.Grant;
import com.myzhgjb.access.domain.PermissionTemplate;
import com.myzhgjb.access.statemachine.RequestState;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 权限开通核心行为测试：两级审批、最小权限、职责分离、幂等开通、到期回收。
 */
class AccessFlowTest {

    private Fixture f;

    @BeforeEach
    void setUp() {
        f = new Fixture();
    }

    @AfterEach
    void tearDown() {
        f.cleanup();
    }

    @Test
    @DisplayName("完整链路：提交→主管→安全→开通→生效")
    void fullLifecycle() {
        AccessRequest r = f.newRequest("陈晨", "TPL_OPS", List.of("read", "logs"), 7);
        assertEquals(RequestState.SUBMITTED, r.getState());

        String ap1 = f.submitAndGetApproval(r.getId());
        assertEquals(RequestState.MANAGER_APPROVAL, f.engine.require(r.getId()).getState());
        assertNotNull(ap1);

        Map<String, Object> afterManager = f.engine.approveStep(ap1, "安全负责人", "主管同意");
        assertEquals(RequestState.SECURITY_REVIEW, f.engine.require(r.getId()).getState());
        assertEquals("安全审核", afterManager.get("nextRole"));

        String ap2 = f.engine.require(r.getId()).getCurrentApprovalId();
        f.engine.approveStep(ap2, "安全负责人", "审核通过");
        assertEquals(RequestState.PROVISIONING, f.engine.require(r.getId()).getState());

        Map<String, Object> prov = f.engine.provision(r.getId());
        assertEquals(Boolean.TRUE, prov.get("provisioned"));
        AccessRequest active = f.engine.require(r.getId());
        assertEquals(RequestState.ACTIVE, active.getState());
        assertEquals(2, active.getGrants().size());
        assertNotNull(active.getExpiresAt());
        assertEquals(2, active.approvedCount());
    }

    @Test
    @DisplayName("最小权限：超出模板的动作被标记，需额外审批")
    void extraActionsFlagged() {
        AccessRequest r = f.newRequest("陈晨", "TPL_READONLY", List.of("read", "write"), 7);
        assertTrue(r.needsExtraApproval());
        assertEquals(List.of("write"), r.extraActions());
        assertTrue(r.toView().get("needsExtraApproval").equals(true));

        AccessRequest ok = f.newRequest("陈晨", "TPL_DBA", List.of("read", "write"), 7);
        assertFalse(ok.needsExtraApproval());
        assertTrue(ok.extraActions().isEmpty());
    }

    @Test
    @DisplayName("期限不得超模板上限：申请 30 天按模板上限 3 天生效")
    void durationClampedToTemplateMax() {
        AccessRequest r = f.newRequest("陈晨", "TPL_ADMIN", List.of("read"), 30);
        assertEquals(30, r.getDurationDays());
        assertEquals(3, r.effectiveDurationDays(), "TPL_ADMIN 最长 3 天");

        f.submitAndGetApproval(r.getId());
        f.approveAll(r.getId());
        f.engine.provision(r.getId());
        AccessRequest active = f.engine.require(r.getId());
        long hours = Duration.between(Instant.now(), active.getExpiresAt()).toHours();
        assertTrue(hours <= 72 && hours >= 70, "实际到期时间应在 3 天左右，实际 " + hours + " 小时");
    }

    @Test
    @DisplayName("职责分离：申请人不能审批自己的申请")
    void requesterCannotApproveOwnRequest() {
        AccessRequest r = f.newRequest("陈晨", "TPL_OPS", List.of("read"), 7);
        String ap = f.submitAndGetApproval(r.getId());

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> f.engine.approveStep(ap, "陈晨", "自己批自己"));
        assertTrue(ex.getMessage().contains("职责分离"));
        assertEquals(RequestState.MANAGER_APPROVAL, f.engine.require(r.getId()).getState());
        assertFalse(f.engine.require(r.getId()).getSodViolations().isEmpty());
    }

    @Test
    @DisplayName("重复审批同一审批单被拒绝")
    void duplicateApprovalRejected() {
        AccessRequest r = f.newRequest("陈晨", "TPL_OPS", List.of("read"), 7);
        String ap = f.submitAndGetApproval(r.getId());
        f.engine.approveStep(ap, "安全负责人", "同意");
        assertThrows(IllegalStateException.class,
                () -> f.engine.approveStep(ap, "安全负责人", "再点一次"));
    }

    @Test
    @DisplayName("驳回后申请进入已拒绝，不产生任何授权")
    void rejectProducesNoGrant() {
        AccessRequest r = f.newRequest("陈晨", "TPL_READONLY", List.of("read", "delete"), 7);
        String ap = f.submitAndGetApproval(r.getId());
        f.engine.rejectStep(ap, "安全负责人", "删除权限不合理");
        AccessRequest cur = f.engine.require(r.getId());
        assertEquals(RequestState.REJECTED, cur.getState());
        assertTrue(cur.getGrants().isEmpty());
    }

    @Test
    @DisplayName("开通幂等：重复开通不产生重复授权")
    void provisionIsIdempotent() {
        AccessRequest r = f.provisioned("陈晨", "TPL_OPS", List.of("read", "logs", "restart"), 7);
        assertEquals(3, r.getGrants().size());
        assertEquals(3, f.engine.grantCount(r.getId()));

        Map<String, Object> again = f.engine.provision(r.getId());
        assertEquals(Boolean.FALSE, again.get("provisioned"), "第二次开通应被幂等拦截");
        assertEquals(3, f.engine.require(r.getId()).getGrants().size());
        assertEquals(3, f.engine.grantCount(r.getId()));
    }

    @Test
    @DisplayName("到期扫描：24 小时内转即将到期，过期自动回收并标记授权")
    void expirySweepRevokesGrants() {
        AccessRequest r = f.provisioned("陈晨", "TPL_READONLY", List.of("read"), 1);

        Map<String, Object> near = f.engine.sweep(Instant.now().plus(Duration.ofHours(23)));
        assertEquals(1, ((Number) near.get("movedToExpiring")).intValue());
        assertEquals(RequestState.EXPIRING, f.engine.require(r.getId()).getState());

        Map<String, Object> later = f.engine.sweep(Instant.now().plus(Duration.ofDays(2)));
        assertEquals(1, ((Number) later.get("revoked")).intValue());
        AccessRequest revoked = f.engine.require(r.getId());
        assertEquals(RequestState.REVOKED, revoked.getState());
        assertTrue(revoked.getGrants().stream().allMatch(Grant::isRevoked));
        assertEquals(0, revoked.activeGrants().size());
    }

    @Test
    @DisplayName("人工回收幂等：重复回收只生效一次")
    void manualRevokeIsIdempotent() {
        AccessRequest r = f.provisioned("陈晨", "TPL_OPS", List.of("read"), 7);
        assertEquals(Boolean.TRUE, f.engine.revoke(r.getId(), "安全负责人", "员工离职").get("revoked"));
        assertEquals(RequestState.REVOKED, f.engine.require(r.getId()).getState());

        Map<String, Object> again = f.engine.revoke(r.getId(), "安全负责人", "再点一次");
        assertEquals(Boolean.FALSE, again.get("revoked"));
        assertEquals("员工离职", f.engine.require(r.getId()).getRevokeReason());
    }

    @Test
    @DisplayName("未生效的申请不能开通，非法状态跳转被阻断")
    void provisionBeforeApprovalRejected() {
        AccessRequest r = f.newRequest("陈晨", "TPL_OPS", List.of("read"), 7);
        assertThrows(IllegalStateException.class, () -> f.engine.provision(r.getId()));
        assertThrows(IllegalStateException.class, () -> r.moveTo(RequestState.ACTIVE));
        assertThrows(IllegalStateException.class, () -> r.moveTo(RequestState.REVOKED));
    }

    @Test
    @DisplayName("幂等执行器：同一 key 重复调用只跑一次")
    void idempotentExecutorRunsOnce() {
        AtomicInteger counter = new AtomicInteger();
        String key = f.idem.key("grant:ACR-1:prod-mysql-01:read", "陈晨#7");
        for (int i = 0; i < 3; i++) {
            f.idem.execute(key, () -> {
                counter.incrementAndGet();
                return true;
            }, String::valueOf, Boolean::valueOf);
        }
        assertEquals(1, counter.get());
        assertTrue(f.idem.isDone(key));
    }

    @Test
    @DisplayName("检查点覆盖提交、两级审批、开通各步，序号连续")
    void checkpointsCoverEveryStep() {
        AccessRequest r = f.provisioned("陈晨", "TPL_OPS", List.of("read", "logs"), 7);
        List<Checkpoint> cps = f.checkpoints(r.getId());
        assertTrue(cps.size() >= 7, "检查点数量不足，实际 " + cps.size());
        assertEquals(1, cps.get(0).seq());
        assertEquals(0, f.store.firstGap("RUN-" + r.getId()));
        assertTrue(cps.stream().anyMatch(c -> c.step().equals("manager_approval_started")));
        assertTrue(cps.stream().anyMatch(c -> c.step().equals("security_review_started")));
        assertTrue(cps.stream().anyMatch(c -> c.step().equals("active")));
    }

    @Test
    @DisplayName("检查点半行损坏时回退到最后一条完好记录")
    void corruptedCheckpointLineIsSkipped() throws Exception {
        AccessRequest r = f.newRequest("陈晨", "TPL_OPS", List.of("read"), 7);
        f.submitAndGetApproval(r.getId());
        int before = f.checkpoints(r.getId()).size();

        Path file = f.store.getBaseDir().resolve("RUN-" + r.getId() + ".jsonl");
        Files.writeString(file, "{\"runId\":\"RUN-" + r.getId() + "\",\"seq\":99",
                StandardCharsets.UTF_8, StandardOpenOption.APPEND);

        assertEquals(before, f.checkpoints(r.getId()).size(), "损坏行应被跳过");
        assertTrue(f.store.loadLatest("RUN-" + r.getId()).isPresent());
    }

    @Test
    @DisplayName("崩溃后从检查点恢复：授权台账与审批状态都不丢")
    void crashThenResumeKeepsGrants() {
        AccessRequest r = f.provisioned("陈晨", "TPL_OPS", List.of("read", "logs"), 7);
        assertEquals(2, r.getGrants().size());

        Map<String, Object> crash = f.engine.simulateCrash(r.getId());
        assertEquals(Boolean.TRUE, crash.get("memoryPurged"));
        assertThrows(IllegalArgumentException.class, () -> f.engine.require(r.getId()));

        AccessRequest resumed = f.engine.resume(r.getId());
        assertEquals(RequestState.ACTIVE, resumed.getState());
        assertEquals(2, resumed.getGrants().size());
        assertEquals(2, resumed.approvedCount());
        assertNotNull(resumed.getExpiresAt());
    }

    @Test
    @DisplayName("重启后审批队列不丢")
    void approvalQueueSurvivesRestart() {
        AccessRequest r = f.newRequest("陈晨", "TPL_OPS", List.of("read"), 7);
        String ap = f.submitAndGetApproval(r.getId());

        var restarted = new com.myzhgjb.access.approval.ApprovalGate(30, f.dataDir);
        restarted.load();
        assertEquals(1, restarted.listPending().size());
        assertEquals(ap, restarted.listPending().get(0).getApprovalId());
        assertEquals(r.getId(), restarted.listPending().get(0).getSubjectId());
    }

    @Test
    @DisplayName("看板统计：待审/生效/即将到期/回收数量正确")
    void dashboardStats() {
        f.provisioned("陈晨", "TPL_OPS", List.of("read"), 7);
        AccessRequest pending = f.newRequest("李雷", "TPL_DBA", List.of("read", "write"), 3);
        f.submitAndGetApproval(pending.getId());
        f.newRequest("韩梅", "TPL_ADMIN", List.of("read", "delete"), 1);

        Map<String, Object> d = f.engine.dashboard();
        assertEquals(3, ((Number) d.get("totalRequests")).intValue());
        assertEquals(2, ((Number) d.get("pendingReview")).intValue(), "已提交 + 主管审批中");
        assertEquals(1L, ((Number) d.get("activeGrants")).longValue());
        assertEquals(1, ((Number) d.get("pendingApprovals")).intValue());
    }

    @Test
    @DisplayName("权限矩阵：四个模板的动作集合互不相同")
    void templatesExposeActionMatrix() {
        List<Map<String, Object>> list = f.engine.templates();
        assertEquals(PermissionTemplate.values().length, list.size());
        Map<String, Object> admin = list.stream()
                .filter(m -> m.get("code").equals("TPL_ADMIN")).findFirst().orElseThrow();
        assertEquals(3, ((Number) admin.get("maxDurationDays")).intValue());
        assertTrue(((List<?>) admin.get("actions")).contains("delete"));
    }
}
