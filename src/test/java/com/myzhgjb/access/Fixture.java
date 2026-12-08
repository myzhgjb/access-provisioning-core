package com.myzhgjb.access;

import com.myzhgjb.access.approval.ApprovalGate;
import com.myzhgjb.access.audit.AuditService;
import com.myzhgjb.access.checkpoint.Checkpoint;
import com.myzhgjb.access.checkpoint.CheckpointStore;
import com.myzhgjb.access.domain.AccessRequest;
import com.myzhgjb.access.engine.AccessEngine;
import com.myzhgjb.access.idempotency.IdempotencyService;
import com.myzhgjb.access.statemachine.RequestState;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 测试夹具：手工装配组件，不启动 Spring 容器，保证 mvn test 秒级完成。
 */
public class Fixture {

    public final String dataDir;
    public final CheckpointStore store;
    public final IdempotencyService idem;
    public final ApprovalGate gate;
    public final AuditService audit;
    public final AccessEngine engine;

    public Fixture() {
        this.dataDir = "target/test-data/" + UUID.randomUUID();
        this.store = new CheckpointStore(dataDir);
        this.idem = new IdempotencyService(dataDir);
        this.gate = new ApprovalGate(30, dataDir);
        this.audit = new AuditService(dataDir);
        this.engine = new AccessEngine(store, idem, gate, audit);
    }

    public AccessRequest newRequest(String requester, String template, List<String> actions, int days) {
        return engine.create(requester, "prod-mysql-01", template, actions, days, "排查线上慢查询");
    }

    /** 提交并返回当前待审批号 */
    public String submitAndGetApproval(String id) {
        engine.submit(id);
        return engine.require(id).getCurrentApprovalId();
    }

    /** 走完 部门主管 → 安全审核 两级审批 */
    public RequestState approveAll(String id) {
        int guard = 0;
        while (guard++ < 6) {
            String ap = engine.require(id).getCurrentApprovalId();
            if (ap == null) {
                break;
            }
            engine.approveStep(ap, "安全负责人", "同意开通");
        }
        return engine.require(id).getState();
    }

    /** 一路走到已生效 */
    public AccessRequest provisioned(String requester, String template, List<String> actions, int days) {
        AccessRequest r = newRequest(requester, template, actions, days);
        submitAndGetApproval(r.getId());
        approveAll(r.getId());
        engine.provision(r.getId());
        return engine.require(r.getId());
    }

    public List<Checkpoint> checkpoints(String id) {
        return store.loadAll("RUN-" + id);
    }

    public Path dataPath() {
        return Path.of(dataDir);
    }

    public void cleanup() {
        try {
            if (Files.exists(dataPath())) {
                try (var walk = Files.walk(dataPath())) {
                    walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                        try {
                            Files.deleteIfExists(p);
                        } catch (Exception ignore) {
                        }
                    });
                }
            }
        } catch (Exception ignore) {
        }
    }
}
