package com.myzhgjb.access.api;

import com.myzhgjb.access.approval.ApprovalGate;
import com.myzhgjb.access.domain.AccessRequest;
import com.myzhgjb.access.engine.AccessEngine;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 权限开通工作台 REST 接口。
 */
@RestController
@RequestMapping("/api")
public class AccessController {

    private final AccessEngine engine;
    private final ApprovalGate approvalGate;

    public AccessController(AccessEngine engine, ApprovalGate approvalGate) {
        this.engine = engine;
        this.approvalGate = approvalGate;
    }

    @GetMapping("/dashboard")
    public Map<String, Object> dashboard() {
        return engine.dashboard();
    }

    @GetMapping("/requests")
    public List<Map<String, Object>> requests() {
        return engine.listViews();
    }

    @GetMapping("/requests/{id}")
    public Map<String, Object> request(@PathVariable String id) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("request", engine.require(id).toView());
        m.put("checkpoints", engine.checkpointsOf(id));
        m.put("approvals", approvalGate.listBySubject(id).stream()
                .map(a -> {
                    Map<String, Object> v = new LinkedHashMap<>(a.toView());
                    v.put("escalated", approvalGate.needsEscalation(a));
                    return v;
                }).toList());
        return m;
    }

    public record CreateRequest(String requester, String resource, String templateCode,
                                List<String> actions, int durationDays, String justification) {
    }

    @PostMapping("/requests")
    public Map<String, Object> create(@RequestBody CreateRequest req) {
        String requester = req.requester() == null || req.requester().isBlank() ? "陈晨" : req.requester();
        String resource = req.resource() == null || req.resource().isBlank() ? "prod-mysql-01" : req.resource();
        AccessRequest r = engine.create(requester, resource, req.templateCode(), req.actions(),
                req.durationDays() <= 0 ? 7 : req.durationDays(), req.justification());
        return Map.of("request", r.toView());
    }

    @PostMapping("/requests/{id}/submit")
    public Map<String, Object> submit(@PathVariable String id) {
        return engine.submit(id);
    }

    public record DecisionRequest(String operator, String comment) {
    }

    @PostMapping("/approvals/{id}/approve")
    public Map<String, Object> approve(@PathVariable String id,
                                       @RequestBody(required = false) DecisionRequest req) {
        String operator = req == null || req.operator() == null ? "安全负责人" : req.operator();
        return engine.approveStep(id, operator, req == null ? "同意开通" : req.comment());
    }

    @PostMapping("/approvals/{id}/reject")
    public Map<String, Object> reject(@PathVariable String id,
                                      @RequestBody(required = false) DecisionRequest req) {
        String operator = req == null || req.operator() == null ? "安全负责人" : req.operator();
        return engine.rejectStep(id, operator, req == null ? "权限过大，请收窄" : req.comment());
    }

    @PostMapping("/requests/{id}/provision")
    public Map<String, Object> provision(@PathVariable String id) {
        return engine.provision(id);
    }

    public record RevokeRequest(String operator, String reason) {
    }

    @PostMapping("/requests/{id}/revoke")
    public Map<String, Object> revoke(@PathVariable String id,
                                      @RequestBody(required = false) RevokeRequest req) {
        String operator = req == null || req.operator() == null ? "安全负责人" : req.operator();
        return engine.revoke(id, operator, req == null ? null : req.reason());
    }

    /** 到期扫描：不传 offsetHours 就按当前时间扫；演示时可用 +48 模拟两天后 */
    @PostMapping("/sweep")
    public Map<String, Object> sweep(@RequestParam(defaultValue = "0") long offsetHours) {
        return engine.sweep(Instant.now().plusSeconds(offsetHours * 3600));
    }

    @PostMapping("/requests/{id}/crash")
    public Map<String, Object> crash(@PathVariable String id) {
        return engine.simulateCrash(id);
    }

    @PostMapping("/requests/{id}/resume")
    public Map<String, Object> resume(@PathVariable String id) {
        return Map.of("request", engine.resume(id).toView());
    }

    @GetMapping("/templates")
    public List<Map<String, Object>> templates() {
        return engine.templates();
    }

    @GetMapping("/approvals")
    public List<Map<String, Object>> approvals() {
        return approvalGate.viewPending();
    }

    @PostMapping("/reset")
    public Map<String, Object> reset() {
        engine.resetAll();
        return Map.of("ok", true, "message", "演示数据已重置");
    }

    @ExceptionHandler
    public ResponseEntity<Map<String, Object>> handle(Exception e) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", e.getClass().getSimpleName());
        body.put("message", e.getMessage());
        return ResponseEntity.badRequest().body(body);
    }
}
