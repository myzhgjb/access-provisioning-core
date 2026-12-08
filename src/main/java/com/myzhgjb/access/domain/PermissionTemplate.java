package com.myzhgjb.access.domain;

import java.util.List;

/**
 * 权限模板：最小权限的落地载体。
 *
 * <p>模板定义"这类角色最多能拿到哪些动作"。申请落在模板内是常规流程；
 * 超出模板就要打上"额外审批"标记，由安全审核专门看一遍——
 * 而不是直接拒绝，因为业务上确实存在合理的临时越权需求。</p>
 */
public enum PermissionTemplate {

    TPL_READONLY("只读访问", 30, List.of("read")),
    TPL_OPS("运维操作", 14, List.of("read", "logs", "restart")),
    TPL_DBA("数据库运维", 7, List.of("read", "write", "backup")),
    TPL_ADMIN("临时管理员", 3, List.of("read", "write", "logs", "restart", "backup", "delete"));

    private final String label;
    private final int maxDurationDays;
    private final List<String> allowedActions;

    PermissionTemplate(String label, int maxDurationDays, List<String> allowedActions) {
        this.label = label;
        this.maxDurationDays = maxDurationDays;
        this.allowedActions = allowedActions;
    }

    public String label() { return label; }
    public int maxDurationDays() { return maxDurationDays; }
    public List<String> allowedActions() { return allowedActions; }

    public boolean allows(String action) {
        return allowedActions.contains(action);
    }

    /** 申请里超出模板的动作 */
    public List<String> violations(List<String> requested) {
        return requested.stream().filter(a -> !allows(a)).toList();
    }

    public static PermissionTemplate of(String code) {
        if (code == null || code.isBlank()) {
            return TPL_READONLY;
        }
        try {
            return valueOf(code.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            return TPL_READONLY;
        }
    }

    /** 动作的中文名，前端直接展示 */
    public static String actionLabel(String action) {
        return switch (action) {
            case "read" -> "读取";
            case "write" -> "写入";
            case "logs" -> "查看日志";
            case "restart" -> "重启服务";
            case "backup" -> "备份";
            case "delete" -> "删除";
            default -> action;
        };
    }
}
