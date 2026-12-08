# 权限开通工作台（access-provisioning）

最小权限 + 到期回收：申请必须落在权限模板内（超出要额外审批），
申请人与审批人不能是同一人，开通幂等不重复授权，临时权限到点自动回收。

## 一、这个项目想解决什么

权限治理的坑几乎都在"给"和"收"这两端：

1. **给多了**。申请"只读"顺手带上"写入"，审批人没细看就点了同意，权限一路扩散。
2. **自己批自己**。申请人和审批人是同一个人，审批链路变成形式主义。
3. **开了两次**。开通接口超时重试、用户手点两遍，同一份权限变成两条授权记录。
4. **忘了收**。临时权限写着"7 天"，三个月后还在。

这个项目把这四件事做成代码里的硬约束：模板比对、职责分离校验、幂等授权、到期扫描。

## 二、核心工程点

### 1. 权限模板 = 最小权限基线

| 模板 | 允许动作 | 最长有效期 |
|---|---|---|
| TPL_READONLY 只读访问 | read | 30 天 |
| TPL_OPS 运维操作 | read / logs / restart | 14 天 |
| TPL_DBA 数据库运维 | read / write / backup | 7 天 |
| TPL_ADMIN 临时管理员 | read / write / logs / restart / backup / delete | 3 天 |

- **做法**：申请里每个动作都和模板比对，超出的动作进 `extraActions`，
  整单打上 `needsExtraApproval`，安全审核时会看到"含超模板动作，需额外审批"。
- **不直接拒绝的原因**：业务上确实存在合理的临时越权（比如数据修复要 delete），
  一刀切会逼着大家走线下；打标记 + 额外审批才是可执行的治理。
- **期限同样受控**：`effectiveDurationDays = min(申请天数, 模板上限)`，
  申请 30 天的临时管理员权限，实际只给 3 天。

### 2. 职责分离：申请人不可能是审批人

`approveStep` 第一件事就是比对 `operator` 与 `requester`，相同直接抛异常，
并把违规原因写进 `sodViolations`（前端会亮红色告警），同时落一条 `sod_blocked` 审计。

- **问题**：只在流程文档里写"不能自批"，实际没人拦。
- **做法**：代码层硬校验 + 留痕。
- **效果**：`requesterCannotApproveOwnRequest` 断言审批被拒、状态不前进、违规记录可见。

### 3. 两级审批：部门主管 → 安全审核

签完主管才创建安全审核的待办，签完安全审核才进入开通阶段。
审批记录落盘在 `data/approvals/approvals.json`，重启后队列不丢——
否则会出现"申请卡在待审、审批记录却没了"的死锁。

### 4. 开通幂等：一份申请只对应一套授权

幂等键 = `申请单 + 资源 + 动作 + 申请人#期限`，两层保护：

- 账本层：`IdempotencyService` 命中 DONE 直接返回历史结果；
- 领域层：`addGrantIfAbsent` 按 `(resource, action)` 去重。

`provisionIsIdempotent` 断言：连点两次开通，授权条数仍是 3，外部授权流水也是 3。

### 5. 到期回收：不依赖人记得

授权带 `expiresAt`，扫描器 `sweep(now)` 做两件事：

- `ACTIVE` 且 24 小时内到期 → `EXPIRING`（前端倒计时变黄）；
- 已过期 → `REVOKED`，逐条给 grant 打 `revokedAt` 与回收原因。

时间由调用方传入，测试里可以精确构造"23 小时后"和"两天后"两个时点，
不用真的等一天。

### 6. 检查点与崩溃恢复

每步追加 JSONL。崩溃后 `resume` 从最后一条检查点重建，
授权台账（每条 grant 的到期时间、回收状态）一起还原，不会把已发的授权当成没发过。

## 三、架构

```
                 ┌──────────────────────────────────────────────┐
  浏览器 ──────►  │ AccessController  /api/...                    │
  (原生 JS)      └───────┬──────────────────────────────────────┘
                         │
                 ┌───────▼──────────────────────────────────────┐
                 │ AccessEngine                                  │
                 │ 模板校验 / 职责分离 / 两级审批 / 幂等开通 / 到期扫描 │
                 └──┬────────┬──────────┬──────────┬────────────┘
                    │        │          │          │
        ┌───────────▼──┐ ┌───▼──────┐ ┌─▼────────┐ ┌▼─────────────┐
        │ Checkpoint   │ │Approval  │ │Idempotent│ │ AuditService │
        │ Store(JSONL) │ │Gate      │ │Ledger    │ │ (JSONL)      │
        └──────────────┘ └──────────┘ └──────────┘ └──────────────┘
```

状态流转：

```
SUBMITTED ──► MANAGER_APPROVAL ──► SECURITY_REVIEW ──► PROVISIONING ──► ACTIVE
                   │                      │                  │            │
                   └──────────► REJECTED ◄┘                  │      24h内 │ 到期
                                                              │            ▼
                                                              │        EXPIRING
                                                              │            │ 过期/人工
                                                              └──► REVOKED ◄┘
```

## 四、目录结构

```
access-provisioning/
├── pom.xml
├── README.md
├── screenshots/
│   ├── 01-workbench.png
│   └── 02-sod-alert.png
└── src/
    ├── main/
    │   ├── java/com/myzhgjb/access/
    │   │   ├── AccessProvisioningApplication.java
    │   │   ├── api/AccessController.java
    │   │   ├── approval/{ApprovalGate,PendingApproval}.java
    │   │   ├── audit/AuditService.java
    │   │   ├── checkpoint/{Checkpoint,CheckpointStore,AccessCodec}.java
    │   │   ├── domain/{AccessRequest,PermissionTemplate,Grant,ApprovalStep,Money}.java
    │   │   ├── engine/AccessEngine.java
    │   │   ├── idempotency/IdempotencyService.java
    │   │   └── statemachine/RequestState.java
    │   └── resources/
    │       ├── application.yml
    │       └── static/{index.html,style.css,app.js}
    └── test/java/com/myzhgjb/access/{Fixture,AccessFlowTest}.java
```

## 五、运行

### 1. 环境要求

- JDK 17
- Maven 3.9+

### 2. 打包

```bash
export PATH="$HOME/.workbuddy/binaries/maven/apache-maven-3.9.9/bin:$PATH"
env -u http_proxy -u https_proxy -u HTTP_PROXY -u HTTPS_PROXY mvn -B clean package
```

真实输出（节选）：

```
[INFO] Running com.myzhgjb.access.AccessFlowTest
[INFO] Tests run: 17, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 8.283 s
[INFO] Results:
[INFO] Tests run: 17, Failures: 0, Errors: 0, Skipped: 0
[INFO] BUILD SUCCESS
```

### 3. 启动

```bash
java -jar target/access-provisioning-1.0.0.jar --server.port=8153
```

真实启动日志：

```
2026-12-08T11:52:49.095+08:00  INFO 9868 --- [access-provisioning] [main] c.m.a.AccessProvisioningApplication      : Started AccessProvisioningApplication in 4.187 seconds (process running for 4.98)
```

### 4. 打开工作台 / 调接口

浏览器打开 <http://127.0.0.1:8153/>，点右上角「申请一次越权权限」会创建一条
"只读模板 + 申请 write/delete"的单子，直接演示超模板标记。

```bash
# 创建申请（模板 + 动作 + 期限）
curl -s -X POST http://127.0.0.1:8153/api/requests -H 'Content-Type: application/json' \
  -d '{"requester":"陈晨","resource":"prod-order-db","templateCode":"TPL_READONLY",
       "actions":["read","write","delete"],"durationDays":3,"justification":"数据修复"}'

# 提交审批（生成 部门主管 待办）
curl -s -X POST http://127.0.0.1:8153/api/requests/<ID>/submit

# 两级审批
curl -s -X POST http://127.0.0.1:8153/api/approvals/<AP>/approve \
  -H 'Content-Type: application/json' -d '{"operator":"安全负责人李静","comment":"同意"}'

# 开通（幂等）/ 回收 / 到期扫描
curl -s -X POST http://127.0.0.1:8153/api/requests/<ID>/provision
curl -s -X POST http://127.0.0.1:8153/api/requests/<ID>/revoke -d '{"reason":"员工离职"}'
curl -s -X POST "http://127.0.0.1:8153/api/sweep?offsetHours=48"
```

### 5. 跑测试

```bash
env -u http_proxy -u https_proxy -u HTTP_PROXY -u HTTPS_PROXY mvn -B test
```

真实结果：

```
Tests run: 17, Failures: 0, Errors: 0, Skipped: 0
```

## 六、运行截图

### 01-workbench.png

![](screenshots/01-workbench.png)

- 顶部 KPI：待审/待开通 1、生效中 2、即将到期 1、已回收 1、超模板申请 1。
- 权限模板矩阵：四个模板并列，`delete` 用红色 chip 标出（最高危动作），右上角标最长有效期。
- 左侧申请单用左边框颜色区分状态（蓝=审批中、绿=生效、琥珀=即将到期、灰=已回收）。
- 权限清单表逐行动作标"模板内 / 超出模板"与"已授权 / 未授权"，
  `write` 与 `delete` 两行是红色的"超出模板"。
- 合规校验：绿色"职责分离校验通过" + 琥珀"超出模板的动作：write、delete"。
- 审批链路 0/2，第一级"部门主管"标黄待签字。
- 待办审批卡片带审批号与"申请人不能自批"提示。

### 02-sod-alert.png

![](screenshots/02-sod-alert.png)

- 同一条申请被申请人自己点过审批，红色告警条写明"职责分离校验失败：孙丽 既是申请人又是审批人"。
- 到期倒计时卡显示剩余 119 小时（5 天期限，刚开通不久）。
- 已授权列表 1 条，动作 read、到期时间 12-13 01:53、状态"生效中"。
- 审批链路 2/2 全部通过。
- 检查点里能看到 `sod_blocked` 这一条——违规尝试被留痕，而不是悄悄放过。
- 审计日志同样有 `sod_blocked` 记录，actor 就是申请人本人。

## 七、接口一览

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/dashboard` | KPI 汇总 + 审计事件 |
| GET | `/api/requests` | 申请列表 |
| GET | `/api/requests/{id}` | 详情 + 检查点 + 审批记录 |
| POST | `/api/requests` | 创建申请 |
| POST | `/api/requests/{id}/submit` | 提交主管审批 |
| POST | `/api/approvals/{id}/approve` | 逐级签字（含职责分离校验） |
| POST | `/api/approvals/{id}/reject` | 驳回 |
| POST | `/api/requests/{id}/provision` | 开通（幂等） |
| POST | `/api/requests/{id}/revoke` | 人工回收（幂等） |
| POST | `/api/sweep?offsetHours=` | 到期扫描（可指定时间偏移做演示） |
| POST | `/api/requests/{id}/crash` | 模拟强杀 |
| POST | `/api/requests/{id}/resume` | 从检查点恢复 |
| GET | `/api/templates` | 权限模板矩阵 |
| GET | `/api/approvals` | 待审批队列 |
| POST | `/api/reset` | 重置演示数据 |

## 八、实测数据

seed 脚本造了 5 条申请后的真实看板数字：

| 指标 | 值 | 说明 |
|---|---|---|
| 申请总数 | 5 | 1 待审 / 2 生效 / 1 即将到期 / 1 已回收 |
| 待审 / 待开通 | 1 | 越权申请卡在主管审批 |
| 生效中授权 | 2 | 数据库运维 + 只读 |
| 即将到期 | 1 | 1 天期限，扫描后转 EXPIRING，剩余 23 小时 |
| 已回收 | 1 | 演练结束后人工回收 |
| 超模板申请 | 1 | read/write/delete 里有两项超出只读模板 |
| 幂等账本 DONE | 9 | 3 + 2 + 3 + 1 条授权，一一对应 |
| 检查点 run 数 | 5 | 每条申请一个 run |

一次完整的 DBA 申请链路实测产生 8 条检查点、3 条授权。

## 九、与原版/理想方案的差距

- **没有对接真实 IAM**。授权只写本地台账，真实项目应该调用 LDAP / OAuth scope / 云 IAM API，
  并且要有"授权失败回滚"的补偿逻辑。
- **身份来自请求体**。`operator` 由前端传入，真实系统必须从登录态取，
  否则"职责分离"可以被构造请求绕过（这一点在 README 里写明，不装作已解决）。
- **模板是硬编码枚举**。真实项目里模板应该可配置、可版本化，改模板要留审计。
- **到期扫描是手动触发的**。生产上应该是 `@Scheduled` 定时任务（本项目为了演示可控性做成接口）。
- **没有"权限使用情况"回收**。更成熟的做法是结合访问日志：30 天没用过的权限主动建议回收。

## 十、许可

MIT
