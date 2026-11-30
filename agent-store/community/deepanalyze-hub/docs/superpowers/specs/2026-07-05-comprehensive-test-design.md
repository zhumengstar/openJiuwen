# 综合 E2E 测试设计（Hub + DA + 集成）

## 上下文

最近 2 天合入了大量代码（Hub 30+ commits、DA 20+ commits），覆盖 3 个独立子系统：

- **Hub 侧**（Plan 2.2 备份生命周期 + Plan 2.1 B-mode 部署 follow-ups）
- **DA 侧**（T21 多租户 SSO/config sync/module health + 模块化重构 + 首启向导）
- **Hub↔DA 集成**（worker 注册 / heartbeat / skill 分发 / config 下发 / 跨 host 备份）

审计发现：worker_backups 表 0 行（Plan 2.2 完全未在生产路径验证）、0 个 B-mode worker 容器（deployWorkerStack 仅 hermetic 测试覆盖）、6 个 deferred Minors 待处理、零集成测试串联 deploy→backup→upgrade→cleanup 全链路、Plan 2.2 spec/plan 文档缺失。

本设计目标：通过 5 层测试金字塔系统覆盖全部新特性，使用 Playwright + Vision model 自动验证 UI，搭建 CI regression 基础设施，补齐 deferred Minors 与文档差距，达到企业级工程质量。

## 目标

1. **覆盖率**：核心生产路径 100%、边界路径 ≥85%、错误路径 ≥75%
2. **回归保护**：C-1 envVars 回归等 6 个 deferred Minors 都有 regression test
3. **UI 自动验证**：50+ 关键页面截图由 vision model 自动 PASS/FAIL 评估
4. **CI 集成**：push/PR 触发 fast tier 自动跑、slow tier 手动触发、报告归档
5. **文档完备**：补齐 Plan 2.1 follow-ups 与 Plan 2.2 与代码状态一致的文档
6. **真实端到端 smoke**：1 个真实 B-mode worker 全生命周期（deploy → heartbeat → backup → upgrade → delete）

## 非目标（Out of Scope）

- Plan 2.2 spec/plan 文档补全（推迟到下一轮）
- 性能测试、压力测试、chaos 故障注入（用户已选择"企业级"不含此项）
- backup restore 实现（推迟到 Plan 2.3）
- Plan 2.1 wontfix 的 10 个 cosmetic 项

## 测试架构（5 层金字塔）

```
                    ┌──────────────────────┐
                    │  L5 Cross-repo E2E   │  Hub↔DA 集成（25-30 cases）
                    ├──────────────────────┤
                    │  L4 Live B-mode Smoke │  真实 Docker 部署 1 个 worker 全链路
                    ├──────────────────────┤
                    │  L3 Frontend + Vision │  Playwright + Vision model（50+ 截图）
                    ├──────────────────────┤
                    │  L2 API/Route 集成    │  Hono route + 真 PG（40+ cases）
                    ├──────────────────────┤
                    │  L1 Hermetic Unit     │  MockSshExecutor + mock DB（30+ cases）
                    └──────────────────────┘
```

- **L1**：单文件/单函数级。所有外部依赖（SSH、DB、加密、HTTP）通过 DI mock。秒级。
- **L2**：多函数或路由级。真 PG（独立 `deepanalyze_test` DB），mock SSH/外部 API。10 秒级。
- **L3**：Playwright 驱动浏览器。真前后端服务、真 PG、mock SSH。Vision model 验证截图。分钟级。
- **L4**：真实 Docker 部署 1 个 B-mode worker（da-net + da-pg + da-app），跨 host SSH。10 分钟级。
- **L5**：跨 repo 端到端，Hub 和 DA 都在 main 最新，真实或 mock 的 worker。分钟到小时级。

分层执行：
- `bun test`（默认）：fast tier = L1 + L2
- `bun test --slow`：加 L4 真实 Docker 拉镜像相关（B4.3 MinerU/GLM-OCR）
- `bun test --e2e`：加 L3 + L5（Playwright + Vision）
- CI：fast tier 每次 push 跑；slow / e2e 用 `workflow_dispatch` 手动触发

## 模块清单

- **Module A**（Hub 多租户 + B-mode + 备份）：~55-60 用例 + 18 截图
- **Module B**（DA T21 + 模块化）：~45-50 用例 + 25 截图
- **Module C**（Hub↔DA 集成）：~25-30 用例 + 10 截图
- **Module D**（deferred Minors + CI + 基础设施）：6 个 Minor fix + CI workflow + vision infra + seed fixtures + 文档同步

总计约 144 用例 + 53 vision 截图（详见文末用例总数估算表）。

---

## Module A — Hub 多租户 + B-mode + 备份

### A1 — 备份生命周期（Plan 2.2）

#### A1.1 Migration 039 schema 校验
- **L1** — idempotency 调 `up(query)` 二次、CHECK 约束验证、data_type 严格断言
- 文件：`tests/migrations/039_worker_backups_extend.test.ts`（扩展）
- 状态：已有覆盖，加固 3 个 edge case

#### A1.2 Manifest 读写
- **L1** — 写入→读取 roundtrip、sha256 校验、文件缺失、损坏 JSON、并发写入
- 文件：`tests/domain/worker-backup-manifest.test.ts`（扩展）
- 状态：已有 7 tests，补 4 个 edge case

#### A1.3 executeWorkerBackup orchestration
- **L1+L2** — B-mode happy / A-mode noop（无 da-pg-<id>）/ PG_PASSWORD 不在 argv（M-2 已修）/ workerId regex（M-3 已修）/ ssh fail / pg_dump fail / disk full + partial file cleanup
- 文件：`tests/domain/worker-backup-executor.test.ts`（扩展）
- 状态：补 disk full 与 partial file cleanup 路径

#### A1.4 upgradeWorker abort-on-backup-fail
- **L2** — skipBackup=true 跳过 / backup fail abort 整个升级 / backup success 流到 deploy / BackupResult 字段匹配 / deploy_jobs 状态转换
- 文件：`tests/domain/worker-upgrade-backup.test.ts`（新建或扩展）
- 状态：T4 已覆盖 happy，加 abort 路径 DB 状态校验

#### A1.5 cleanupExpiredBackups
- **L1+L2** — status='verified' 删 / status='failed' 删 / status='deletion_failed' 重试 / status='deleting' 跳过 / 文件不存在 graceful / 保留未过期 / 嵌套子目录清理
- 文件：`tests/domain/backup-cleanup.test.ts`（扩展）
- 状态：补 deletion_failed retry 与嵌套目录清理

#### A1.6 backup restore
- **推迟到 Plan 2.3**：当前未实现 restore 函数。wontfix for this round.

#### A1.7 Backup API 路由
- **L2** — GET /:id/backups / GET /:bid/manifest / DELETE /:bid / 全部者的权限校验 / 跨 org 访问被拒
- 文件：`tests/routes/worker-backups.test.ts`（扩展）
- 状态：路由已存在，端到端校验

### A2 — B-mode 容器部署（Plan 2.1）

#### A2.1 deployWorkerStack 全链路
- **L1+L2** — happy（net+pg+app 三容器起来）/ 部分失败回滚 / host_port 写入 workers / PG_* env 注入 / source 透传（C-1 回归）/ volumeMounts 默认与自定义 / envVars 合并优先级（caller 覆盖 PG_*）/ 大量 envVars 不被截断
- 文件：`tests/domain/worker-deployment-stack.test.ts`（扩展，已有 5 tests）
- 状态：补 8 个 case（C-1 已加 2 个，扩到 10+）

#### A2.2 ensureWorkerNetwork
- **L1** — 不存在→创建 / 已存在跳过 / 创建失败 / workerId regex / **T3-M fix: networkExists / removeWorkerNetwork 加 regex**
- 文件：`tests/domain/worker-network.test.ts`（扩展）
- 状态：T3-M fix + 加 2 tests

#### A2.3 ensurePgContainer
- **L1+L2** — 不存在→创建+waitHealthy / 已存在跳过 / 容器 unhealthy 超时 / orgId regex（#8 已修）/ pg_dump version mismatch / volume 持久化
- 文件：`tests/domain/worker-pg-container.test.ts`（扩展）
- 状态：补 waitHealthy 超时与 pg_dump version mismatch 路径

#### A2.4 ensurePgCredentials
- **L1** — 生成→保存→加载 roundtrip / 非空校验（#5 已修）/ password 含单引号 / 解密失败 / 跨 worker 凭据隔离
- 文件：`tests/domain/worker-pg-credentials.test.ts`（扩展）
- 状态：已覆盖，加固 2 个 edge

#### A2.5 POST /deploy 路由
- **L2** — 干跑（dry_run=1）/ host_server_id 模式 / legacy body SSH 模式 / envVars 合并（C-1 重点回归）/ volumeMounts 默认+自定义 / source 三态（hub_stream / docker_pull / 未传）/ 重复 deploy 同 worker 报错 / joinToken 单次使用
- 文件：`tests/routes/workers-deploy.test.ts`（新建或扩展）
- 状态：C-1 重点回归

#### A2.6 deleteWorkerStack
- **L1+L2** — 全删（app+pg+net+volume）/ 部分缺失 graceful / 按 workerId 删 / 删除后 deploy 同 workerId 重新创建 / audit_log 写入
- 文件：`tests/domain/worker-deployment-stack.test.ts`（扩展）
- 状态：已覆盖

#### A2.7 migrate-workers-to-b 脚本
- **L1+L2** — A→B 全链路 / pg_dump 迁移 / 端口保留（docker inspect）/ 老容器清理 / 重复迁移 idempotent / **B6 fix: 删 stale TODO 注释**
- 文件：`tests/scripts/migrate-workers-to-b.test.ts`（扩展）
- 状态：补 idempotent 路径

### A3 — SSH helper + 输入校验（Plan 2.1 follow-ups）

#### A3.1 resolveSshCredentials
- **L1** — 5 个分支（worker 全 / fallback / opts.hostServerId 覆盖 / 全 null throw / 不存在 throw）+ host_server 不存在但 worker 有 host_id
- 文件：`tests/domain/worker-ssh.test.ts`（扩展）
- 状态：已 5 tests，补 1 个 edge

#### A3.2 connectSshForWorker
- **L1** — resolve+decrypt+connect happy / decrypt fail / connect fail / decryptSshKey 注入 / **T6-M fix: 修复双重包装错误消息** / ssh 会话泄漏检测（ownsSsh=true 时必须 close）
- 文件：`tests/domain/worker-ssh.test.ts`（扩展）
- 状态：T6-M fix

#### A3.3 端口分配一致性
- **L2** — 4 个站点都读 host_port（routes INSERT / upgradeWorker SELECT / deployWorkerStack LEFT JOIN / migrateWorker docker inspect）+ host_port 为 null 时的 fallback 链（host_port → port_range_start → 21000）
- 文件：`tests/integration/port-allocation.test.ts`（新建）
- 状态：覆盖 #9 全部 4 个站点

#### A3.4 输入校验
- **L1** — workerId/orgId regex / password 单引号 / generatePgCredentials 同步 + 性能（1ms 内） / database/username regex（ensurePgContainer 现有）
- 文件：`tests/domain/validation.test.ts`（新建汇总）
- 状态：汇总现有 + 加 3 个 edge

#### A3.5 Deferred Minors fix（本轮 commit）
- **T3-M**：`worker-network.ts:11,29` — `networkExists` / `removeWorkerNetwork` 加 workerId regex
- **T6-M**：`worker-ssh.ts` connectSshForWorker — 去掉 try/catch 重新包装
- **T7-I1**：`worker-deployment.ts:331-333` — 重排 guard 顺序，让 host_server fallback 真正生效
- **T8-M**：`tests/domain/worker-stop-cleanup.test.ts` — 加 stopWorker dual-name 测试
- **B5**：`worker-backup-manifest.ts:15` — 删 `readdir` import + `FileKey` 类型别名
- **B6**：`scripts/migrate-workers-to-b.ts:256` — 删 stale `// TODO: 其他 DA_* env`
- 综合 1 个 commit（按文件分组）

### A4 — Hub 前端 + Vision 验证

#### A4.1 Workers 列表（5 截图）
- 列表渲染 + status 颜色（online/offline/pending）
- 搜索 + 分页 + 排序
- 操作按钮可见性（按角色）
- 空状态
- 错误状态

#### A4.2 Worker 详情（4 截图）
- 概览 tab（deploy/stop/restart/upgrade 按钮）
- backup 历史 tab
- status 转换图
- 日志展开

#### A4.3 Backup 面板（3 截图）
- backup 列表
- manifest 详情 modal
- status 图标（verified/failed/deletion_failed）

#### A4.4 Host servers 页（3 截图）
- 列表
- 详情（含关联 worker）
- SSH 凭据表单（密码遮罩）

#### A4.5 Settings + SSO（3 截图）
- 配置 tab
- SSO 配置
- 健康检查 + 用户管理

### A5 — Live B-mode Smoke（1 个真实 worker 全链路）

新增 host_server 行指向本机 SSH（`localhost:22` + `~/.ssh/id_ed25519`），真实部署 1 个 test worker：

1. **POST /api/v1/workers/deploy** → workers 行写入、host_port 非空、da_url 端口一致
2. **Host 上 docker ps** → da-net-<id> / da-pg-<id> / da-app-<id> 三容器
3. **da-app /api/health** → 200 + JSON 字段（version / module_states）
4. **POST /:id/upgrade**（同 image） → worker_backups 行写入、文件落 disk、manifest.json valid、deploy_jobs success
5. **手动设 expires_at 过期 + 触发 cron** → 文件删除、行 status='deleted'
6. **POST /:id/stop** → da-app-<id> 停止、worker.status='offline'
7. **POST /:id/restart** → 重新启动、worker.status='online'
8. **DELETE（deleteWorkerStack）** → 三容器+网络+卷全清、workers 行归档

文件：`tests/e2e/live-b-mode-smoke.spec.ts`（新建，标记 `test.slow`）

---

## Module B — DA T21 多租户 + 模块化

### B1 — SSO + 认证流

#### B1.1 SSO callback（4 cases）
- GET /api/auth/sso/callback?ticket=valid → 302 + cookie/token
- 无效 ticket → 401 + 错误页
- 已过期 ticket → 401
- 重放 ticket（已 used=true）→ 401

#### B1.2 Session 持久化（4 cases + 4 截图）
- localStorage 存 token
- 刷新页面保活
- logout 清除
- token 过期重定向到 /login

#### B1.3 authMiddleware（5 cases）
- PUBLIC_AUTH_PATHS 直通（含 `/api/health`、`/api/hub/config/sync-*`）
- 受保护路径无 token → 401
- 无效 token → 401
- 合法 token → 注入 user context
- 跨 org token 越权 → 401

#### B1.4 SSO 端到端（1 case）
- Hub 发起（POST /api/v1/auth/sso/login） → DA callback → 写 session → 跳首页 → 调 API 带 token → 用户身份正确

### B2 — Config Sync

#### B2.1 Sync 路由（5 cases）
- GET /api/hub/config/sync-all（PUBLIC_AUTH_PATHS）
- /sync-models / /sync-modules / /sync-skills / /sync-server
- 未认证 → 直通（PUBLIC_AUTH_PATHS 验证）
- 配置不全 → 部分默认值

#### B2.2 Sync 应用（5 cases）
- 收到 config → 写入 RecommendedConfig → 持久化
- 部分字段不覆盖本地
- 冲突解决策略（hub 优先 vs 本地优先）
- 多 module config 数组合并
- sync 失败回滚

#### B2.3 前端 Tab（3 cases + 3 截图）
- Settings 新 tab "Sync from Hub" 渲染
- 点 sync 按钮 → loading → success toast
- 错误显示 + retry

#### B2.4 多租户覆盖（1 case）
- sync 不会跨 org 污染
- org 切换后 sync 拿对应配置

### B3 — Module Health Probe

#### B3.1 Probe 抽象（3 cases）
- Probe 接口 contract（implements）
- probeType 注册机制
- unknown type graceful（不抛错，跳过）

#### B3.2 7 个 Probe 实现（7 cases × 3 状态 = 21 sub-cases）
- **Ollama** — 真实调用 :11434
- **MinerU local** — 走"已在 host 上的镜像"分支（前提 `docker images` 有），否则 skip
- **MinerU remote** — mock HTTP
- **GLM-OCR** — 同 MinerU local
- **Docling** — 真实或 mock HTTP
- **Whisper** — mock（无服务运行）
- **PaddleOCR-VL** — mock
- 每个 probe：healthy / unhealthy / timeout 三态

#### B3.3 HubClient heartbeat（4 cases）
- 定时上报 moduleHealth + daVersion
- hub 不可达 graceful + 指数退避
- 不阻塞主流程
- 持久化待发送队列

#### B3.4 Hub 收到 heartbeat（3 cases）
- 写入 worker_health_history
- 更新 worker.last_seen_at + status
- 触发 alert（如配置）

### B4 — Module 生命周期

#### B4.1 /api/modules/* 路由（5 cases）
- GET / 列出所有 module + states
- GET /:id 详情
- POST /:id/install → state='installing'
- POST /:id/uninstall → state='not_installed'
- 状态机转换校验（不允许 installed → installing 直接跳）

#### B4.2 module_states 流转（5 cases）
- not_installed → installing → installed
- installing → error
- installed → not_installed
- 重试 installing
- 非法状态转换拒绝

#### B4.3 MinerU/GLM-OCR Docker lifecycle（4 cases，标记 `test.slow`）
- 拉镜像（如本地无）
- 启动容器 + waitHealthy
- stop + remove
- 端口分配 + 网络隔离

#### B4.4 Docling remote（3 cases）
- HTTP 健康检查
- 远程调用（解析 PDF）
- 超时 + 404 graceful

#### B4.5 install 中断恢复（2 cases）
- installing 中重启 DA
- 启动后检测实际状态 + 修正 module_states

### B5 — 首次运行向导

#### B5.1 Wizard 流程（5 cases + 5 截图）
- 首启检测（无 module_states）
- 4 步引导：欢迎 → bundle 选择 → 预下载 → 完成
- 跳过按钮
- 完成 → 进入正常模式
- 中断后重新进入

#### B5.2 Dual-track（3 cases）
- 全量 bundle（personal-full）
- 核心 bundle（personal-core）
- 已有用户 migration（保留数据）

#### B5.3 首启一致性（2 cases）
- 向导完成后 module_states 与实际一致
- DA_DATA_DIR 隔离（避免误触发本机首启）

### B6 — DA 前端 ModuleCard + Status Bar

#### B6.1 ModuleCard 共享组件（4 截图）
- ModelsPanel（4 个：主模型、ASR、OCR、Parsing 各一张）
- 状态图标一致
- 操作按钮（install/uninstall/retry）一致
- 错误提示样式一致

#### B6.2 Status bar（3 截图）
- 顶部状态栏汇总
- 颜色编码（healthy=green / unhealthy=red / unknown=gray）
- 点击跳转到对应 panel

#### B6.3 Panel 切换（2 截图）
- Tab 切换动画
- 状态保持 + 切换时数据刷新

### B7 — Vision 验证 DA 关键页面（5 截图）
- `/login` SSO
- `/` 主对话
- `/settings` 9 个 Tab（截屏主 Tab + Sync from Hub Tab）
- `/knowledge` 知识库
- `/wizard` 首启

---

## Module C — Hub↔DA 跨 repo 集成

### C1 — Worker 注册 + 加入（joinToken 流）

#### C1.1 注册全链路（1 case）
- Hub POST /deploy → INSERT workers + generate joinToken → DA boot → DA POST /api/hub/register → 写 worker_id+token → 后续 API 调用带身份

#### C1.2 joinToken 失效（4 cases）
- 已使用 token 重放 → 拒绝
- 过期 token → 拒绝
- 错误 token → 拒绝 + 审计日志
- token 不属于本 worker → 拒绝

#### C1.3 重连识别（2 cases）
- DA 重启后用持久化 token 重新识别身份
- Hub 侧 worker.last_seen_at 更新

#### C1.4 multi-tenant 隔离（3 cases）
- worker A 的请求看不到 worker B 的数据
- org 切换不串
- 跨 org 操作被拒

### C2 — Heartbeat + moduleHealth 上报

#### C2.1 heartbeat 正常（1 case）
- DA 定时 POST /api/hub/workers/self/heartbeat { moduleHealth, daVersion }
- Hub 写 worker_health_history
- 更新 worker.status

#### C2.2 moduleHealth 状态映射（2 cases）
- DA 7 个 probe 状态 → Hub worker.module_states JSON
- 异常态触发 alert

#### C2.3 Hub 不可达 graceful（3 cases）
- DA heartbeat 失败重试
- 指数退避
- 不阻塞主流程

#### C2.4 worker 离线检测（2 cases）
- Hub 设 last_seen_at > 5min → status='offline'
- 重连恢复 'online'

### C3 — Config 下发 + Skill 分发

#### C3.1 Config 下发（1 case）
- Hub POST /api/v1/workers/:id/config → DA 下次 sync 拉取 → 应用 → 持久化

#### C3.2 Skill 分发（3 cases）
- Hub POST /api/v1/worker-skills（assign） → DA GET /api/hub/sync-skills → 拉取 skill 包 → 加载
- 复用 DA 现有 `hub-skillsync.spec.ts` 增强

#### C3.3 Skill 版本升级（2 cases）
- Hub publish skill v2 → DA 自动升级
- 旧版本回滚 + 兼容性检查

#### C3.4 权限传递（2 cases）
- org_admin 在 Hub 撤销 skill → DA 接收 sync → 卸载
- 用户失去访问权限的 skill 不出现在列表

### C4 — Hub 触发 DA 操作（跨 host SSH）

#### C4.1 deployWorkerStack 触发（1 case）
- Hub 调 deployWorkerStack → host 上 3 容器起来 → DA app 用 PG container 而非 host PG

#### C4.2 upgradeWorker 备份（1 case）
- Hub POST /:id/upgrade → executeWorkerBackup SSH 到 host → pg_dump da-pg-<id> → 落 hub disk → 部署新版本

#### C4.3 stopWorker 双名兼容（2 cases）
- B-mode worker da-app-<full> 停止成功（T8 dual-name fix）
- A-mode 遗留 da-<slice12> 也能停

#### C4.4 deleteWorkerStack 清理（1 case）
- 全删 + workers 行归档
- 文件级备份保留
- audit_log 写入

### C5 — 共享上下文 + 跨 repo 视觉一致性

#### C5.1 worker 在 Hub 显示（4 截图）
- Hub /workers 列表显示真实 B-mode worker
- status live（green dot）
- 点击跳详情
- 详情页有 stop/upgrade/delete 按钮

#### C5.2 worker_health_history 可视化（3 截图）
- 详情页 health 曲线
- 状态时间轴
- module_health JSON 渲染

#### C5.3 backup 面板（3 截图）
- Hub 显示远程 worker 的 backup 列表
- 点 manifest 看详情
- status 图标

#### C5.4 双前端权限一致性（1 case，**最后一个跑**）
- 同一 org_admin 在 Hub 看到的 worker 列表 = 该 org 下的所有 worker
- DA 看到的 skill = 该 worker 分发的 skill
- 同时启动 Hub + DA + 真实 worker

---

## Module D — Cross-cutting

### D1 — Deferred Minors 补齐

6 个 Minor 一个综合 commit（按文件分组），每个 Minor 单独加 test 覆盖：

| ID | 文件 | 改动 | 测试 | 状态 (Batch 2) |
|----|------|------|------|----------------|
| **T3-M** | `worker-network.ts:11,29` | `networkExists` / `removeWorkerNetwork` 加 workerId regex | +2 tests | ✅ Resolved `e0e6b2d` (Task 1) — hoist `validateWorkerId` 到全部 3 函数 |
| **T6-M** | `worker-ssh.ts` connectSshForWorker | 去掉 try/catch 重新包装，让 decryptSshKey 自己的 wrap 透传 | 更新现有 test | ✅ Resolved `6db0305` (Task 2) |
| **T7-I1** | `worker-deployment.ts:331-333` | 重排 guard 顺序让 host_server fallback 真正生效 | +1 test 覆盖 fallback 路径 | ✅ Resolved `7138260` (Task 3) — 删除 strict SSH pre-check |
| **T8-M** | `worker-stop-cleanup.test.ts` | 加 stopWorker dual-name 测试（da-app-<full> 优先 / da-<slice12> fallback） | +2 tests | ✅ Resolved `4a0b065` (Task 4) — 含 DI seam |
| **B5** | `worker-backup-manifest.ts:15` | 删 `readdir` import + `FileKey` 类型别名 | tsc clean 即可 | ✅ Resolved `654809f` (Task 5) — no-op，文件已 clean |
| **B6** | `migrate-workers-to-b.ts:256` | 删 stale `// TODO: 其他 DA_* env` | 无需 test | ✅ Resolved `654809f` (Task 5) |

全部 6 个 Minor 已在 Batch 2 落地，回归测试在 `bun test tests/domain/worker-{network,ssh,deployment,stop-cleanup}.test.ts` 全绿。

### D2 — CI Regression 基础设施

#### D2.1 GitHub Actions workflow
文件：`.github/workflows/regression.yml`
- 触发：push（main）、PR、`workflow_dispatch`（手动触发 slow / e2e tier）
- 步骤：checkout → setup bun → cache → install → tsc → bun test（fast tier）→ playwright test（fast e2e tier）
- 服务容器：postgres:16 + pgvector + zhparser

#### D2.2 测试分层标记
- 自定义 `test.slow(...)` / `test.e2e(...)`（替代 Playwright 字符串 tag，避免脆弱匹配）
- 默认 `bun test` 跑 fast tier
- `bun test --slow` 加 slow tier
- `bun test --e2e` 加 e2e tier
- 实现：`tests/helpers/tiers.ts` 提供 `slow` / `e2e` 函数

#### D2.3 PostgreSQL service container
- CI 用 `services: postgres:16` + 自定义 Dockerfile（含 pgvector + zhparser）
- 对齐本地 docker-compose.dev.yml
- 独立 DB `deepanalyze_test`

#### D2.4 截图归档
- Playwright 失败截图 + vision 报告 upload 到 GitHub Actions artifact
- `actions/upload-artifact@v4`
- 保留 14 天

#### D2.5 缓存策略
- `actions/cache@v4` 缓存：
  - `node_modules`（key: lockfile hash）
  - `~/.cache/playwright`
  - `~/.bun`（key: bun.lock hash）

### D3 — Vision 验证基础设施

#### D3.1 vision helper
文件：`tests/e2e/helpers/vision-verify.ts`
- 函数：`verifyScreenshot(page, name, expectations)`
- 输入：base64 截图 + 期望清单
- 调用：GLM-4V API（首选）/ Claude vision（备选）
- 输出：`{ passed: boolean, reasons: string[], rawResponse: string }`

#### D3.2 期望清单格式
```typescript
interface VisionExpectations {
  mustContain?: string[];      // 文本必须出现
  shouldNotContain?: string[]; // 文本必须不出现
  layoutCheck?: "vertical-center" | "horizontal-flow" | "sidebar";
  colorHints?: string[];       // 如 "绿色状态点表示 online"
  altText?: string;            // 给 vision 的描述
}
```

#### D3.3 报告生成
- `vision-reports/<module>/<case>.json` 单个报告
- `vision-reports/index.md` 汇总（按 module 列出 PASS/FAIL 统计）
- 失败时附带截图路径方便人工 review

#### D3.4 阈值策略
- **advisory 不阻塞**（避免 vision 误判阻塞 CI）
- PASS = 接受；FAIL = 写 warning + 报告
- 累积 FAIL > 30% 才报警（人工触发 review）

#### D3.5 Vision API 选择
- 优先 GLM-4V（与项目主模型一致，已有预算）
- 备选 Claude vision（如 GLM 不可用或返回结构化困难）
- 走 BigModel API

### D4 — 测试数据策略

#### D4.1 seed-realistic.ts 扩展
- 加 host_server 行指向本机 SSH（`localhost:22` + `~/.ssh/id_ed25519`）
- slug: `seed-test-host-local`
- 用于 A5 真实部署

#### D4.2 worker_backups fixture
- 文件：`tests/fixtures/seed-backups.sql`
- 插入 5-10 条历史 backup 行（不同状态：verified/failed/deletion_failed/deleting/expired）
- 用于 A1.5 cleanup 测试

#### D4.3 module_states fixture
- 文件：`tests/fixtures/seed-modules.json`
- 模拟 7 个 module 不同状态
- 用于 B3 测试

#### D4.4 cleanup hooks
- `tests/global-teardown.ts` 扩展
- 删除 `seed-*` / `test-*` 前缀数据
- 删除 `da-app-test-*` / `da-pg-test-*` 容器
- 幂等

### D5 — 文档同步

#### D5.1 Plan 2.2 spec/plan 补全
- **推迟到下一轮**：当前 brief 在 `.superpowers/sdd/p22-*`，progress.md 有摘要，不影响测试

#### D5.2 p22-final-review.md 标注
- 标注 M-2 / M-3 已修复（commit `7671bc2`）

#### D5.3 Plan 2.1 spec 加 Post-merge notes
- C-1 修复
- container_name 缺口（推迟）
- 最终测试数 185 pass

#### D5.4 测试文档
- 文件：`docs/superpowers/specs/2026-07-05-comprehensive-test/README.md`
- 索引全部测试用例（按 module → 子组 → case）
- 入口文档

---

## 风险矩阵

| 风险 | 等级 | 缓解 |
|------|------|------|
| 真实 B-mode 部署破坏本机 docker 环境 | 高 | 用唯一前缀 `da-app-test-*` / `da-pg-test-*`；每次 teardown 强制清理；不允许测试 workerId 与生产冲突 |
| vision API 费用累积（50+ 截图 × 多次验证） | 中 | 截图本地缓存，首次 PASS 后 skip re-verify；走 GLM-4V 已有预算 |
| 拉镜像测试极慢（MinerU 6GB+） | 中 | slow tier 单独跑，CI 用 `workflow_dispatch` 手动触发，不阻塞主 push |
| 测试数据污染生产 DB | 高 | 全部测试数据用 `seed-test-*` / `test-*` 前缀；CI 用独立 DB `deepanalyze_test`；本地用 `BEGIN; ... ROLLBACK;` 包裹 |
| 跨 repo 测试同步问题 | 中 | C 模块测试要求两 repo 都在 main 最新；CI 同时 checkout |
| deferred Minors fix 引入回归 | 低 | 每个 Minor 单独 commit + 加 test，per-task review |
| first-run wizard 测试误触发本机首次运行 | 中 | 用独立 `DA_DATA_DIR=/tmp/da-test-data` 隔离 |
| 真实 host SSH 不通 | 中 | 预检查 `ssh localhost` 可达，否则 skip slow tier |
| BigModel API 不可用 | 低 | vision 备选 Claude vision；heartbeat 测试 mock |
| Playwright 截图不稳定（动画/加载） | 中 | `waitForLoadState('networkidle')` + `waitForSelector` 关键元素；截图前 fixed sleep 200ms |

## 执行批次策略

```
Batch 1（基础设施 + 低风险）
  D3 vision helper + D4 seed fixtures + D2.2 测试分层标签
  ↓
Batch 2（deferred Minors + 文档）
  D1 6 个 Minors 综合 commit + D5 文档同步（除 Plan 2.2）
  ↓
Batch 3（Module A hermetic + 集成测试）
  A1.1-A1.5 + A1.7 + A2 + A3 全部 L1+L2 测试
  ↓
Batch 4（Module A Live Smoke）
  A5 真实部署 1 个 worker 全链路（需要本机 docker host_server）
  ↓
Batch 5（Module B hermetic + 集成测试）
  B1 + B2 + B3 + B4（不含 Docker 拉镜像）+ B5
  ↓
Batch 6（Module B 慢 tier）
  B4.3 真实 Docker 容器 lifecycle（MinerU/GLM-OCR 镜像）
  ↓
Batch 7（Hub + DA 前端 vision）
  A4 + B6 + B7 全部 vision 截图
  ↓
Batch 8（Module C 跨 repo）
  C1 + C2 + C3 + C4
  ↓
Batch 9（C5 跨前端权限一致性 + 最终验收）
  C5.4 + 全套 regression run + 验收文档
  ↓
Batch 10（CI 配置 + 上线）
  D2 GitHub Actions workflow + D3.5 报告汇总 + 提交
```

每个 Batch 是独立的 spec → plan → execute 周期。本设计是上层 spec，每个 Batch 在执行时会再写 sub-plan。

## Worktree 策略

- **建议用 worktree**：`/mnt/d/code/deepanalyze/deepanalyze-hub/.worktrees/comprehensive-test`（Hub）+ 同名 worktree（DA）
- 原因：125+ 用例跨多批，主分支保持干净，避免半成品 commit 污染 main
- 完成后合并回 main（fast-forward 或 merge commit）

## 验收标准（企业级）

1. **覆盖率**：核心路径 100%、边界路径 ≥85%、错误路径 ≥75%（用 `bun test --coverage` 测）
2. **测试通过率**：fast tier 100% / slow tier 100%（手动触发）/ e2e tier ≥95%（允许环境 flaky）
3. **Vision 验证**：≥80% PASS（advisory 不阻塞，但 FAIL 项要在 vision-reports 有结构化报告供人审）
4. **CI 集成**：push/PR 自动跑 fast tier；slow / e2e tier 用 `workflow_dispatch`；失败上传 artifact
5. **回归测试**：C-1（envVars 丢失）等 6 个 deferred Minors 都有 regression test
6. **文档完备**：除 Plan 2.2 spec 外（推迟），其他文档同步
7. **0 高/中风险漏洞**：注入、越权、JWT 失效等（用本测试套件覆盖）

## 文件清单

### 新建测试文件

| 文件 | Module | 用途 |
|------|--------|------|
| `tests/integration/port-allocation.test.ts` | A3.3 | 4 端口站点一致性 |
| `tests/domain/validation.test.ts` | A3.4 | 输入校验汇总 |
| `tests/routes/workers-deploy.test.ts` | A2.5 | POST /deploy C-1 回归 |
| `tests/domain/worker-upgrade-backup.test.ts` | A1.4 | upgrade abort 路径 |
| `tests/e2e/live-b-mode-smoke.spec.ts` | A5 | 真实 B-mode 全链路 |
| `tests/e2e/hub-workers-detail.spec.ts` | A4.2 | Hub worker 详情 |
| `tests/e2e/hub-backup-panel.spec.ts` | A4.3 | Hub backup 面板 |
| `tests/e2e/hub-host-servers.spec.ts` | A4.4 | Hub host servers |
| `tests/e2e/hub-settings-sso.spec.ts` | A4.5 | Hub settings + SSO |
| `tests/e2e/da-sso-flow.spec.ts` | B1 | DA SSO 端到端 |
| `tests/e2e/da-config-sync.spec.ts` | B2 | DA config sync |
| `tests/e2e/da-module-lifecycle.spec.ts` | B4 | DA module 生命周期 |
| `tests/e2e/da-first-run-wizard.spec.ts` | B5 | DA 首启向导 |
| `tests/e2e/da-module-card.spec.ts` | B6 | DA ModuleCard |
| `tests/e2e/integration/heartbeat.spec.ts` | C2 | Hub↔DA heartbeat |
| `tests/e2e/integration/skill-distribution.spec.ts` | C3 | skill 分发 |
| `tests/e2e/integration/worker-ops.spec.ts` | C4 | Hub 触发 DA 操作 |
| `tests/e2e/integration/cross-frontend-perms.spec.ts` | C5.4 | 双前端权限一致 |
| `tests/e2e/helpers/vision-verify.ts` | D3.1 | vision helper |
| `tests/helpers/tiers.ts` | D2.2 | test.slow / test.e2e 自定义标签 |
| `tests/fixtures/seed-backups.sql` | D4.2 | 历史 backup fixture |
| `tests/fixtures/seed-modules.json` | D4.3 | module_states fixture |

### 扩展现有测试文件（部分）

- `tests/migrations/039_worker_backups_extend.test.ts`
- `tests/domain/worker-backup-manifest.test.ts`
- `tests/domain/worker-backup-executor.test.ts`
- `tests/domain/backup-cleanup.test.ts`
- `tests/domain/worker-deployment-stack.test.ts`
- `tests/domain/worker-network.test.ts`
- `tests/domain/worker-pg-container.test.ts`
- `tests/domain/worker-pg-credentials.test.ts`
- `tests/domain/worker-ssh.test.ts`
- `tests/domain/worker-stop-cleanup.test.ts`
- `tests/scripts/migrate-workers-to-b.test.ts`
- `tests/routes/worker-backups.test.ts`

### 修改的生产代码（deferred Minors）

- `src/domain/worker-network.ts`（T3-M）
- `src/domain/worker-ssh.ts`（T6-M）
- `src/domain/worker-deployment.ts`（T7-I1）
- `src/domain/worker-backup-manifest.ts`（B5）
- `scripts/migrate-workers-to-b.ts`（B6）

### 新建基础设施文件

- `.github/workflows/regression.yml`（CI workflow）
- `tests/global-teardown.ts`（扩展，含 cleanup hooks）

### 文档同步

- `.superpowers/sdd/p22-final-review.md`（标注 M-2/M-3 已修）
- `docs/superpowers/specs/2026-07-05-plan-2-1-followups-design.md`（加 Post-merge notes）
- `docs/superpowers/specs/2026-07-05-comprehensive-test/README.md`（入口文档）

## 关键设计决策

1. **5 层金字塔**：L1 hermetic → L5 cross-repo e2e。每层独立运行，CI 按层分触发策略
2. **混合 B-mode 测试策略**：L1+L2 全 mock 覆盖分支；L4 真实部署 1 个 worker smoke 验证
3. **Vision advisory 不阻塞**：避免 vision 误判影响 CI；累积 FAIL > 30% 才报警
4. **真实外部服务**：Ollama 真实调用、BigModel 真实调用（用户选择最大保真）
5. **slow tier 自定义标签**：避免 Playwright 字符串 tag 脆弱匹配
6. **A1.6 restore 推迟**：当前未实现 restore 函数，wontfix 本轮，留 Plan 2.3
7. **A5 本机 docker host**：新增 host_server 行指向 localhost:22 SSH
8. **Worktree 隔离**：125+ 用例分批，主分支保持干净
9. **deferred Minors 综合 1 commit**：6 个 Minor 按文件分组，commit message 列全部 ID
10. **Plan 2.2 文档补全推迟**：不影响测试，下一轮处理

## 用例总数估算

| Module | L1 | L2 | L3 | L4 | L5 | 截图 | 小计 |
|--------|----|----|----|----|----|------|------|
| A | 22 | 18 | 18 | 8 | - | 18 | 58 + 18 |
| B | 20 | 14 | 25 | - | 5 | 25 | 50 + 25 |
| C | 5 | 8 | - | 5 | 12 | 10 | 30 + 10 |
| D | 6 | - | - | - | - | - | 6 |
| **合计** | **53** | **40** | **43** | **13** | **17** | **53** | **144 + 53** |

约 144 个测试用例 + 53 张 vision 截图。比初始 80-120 估算大，但匹配企业级覆盖要求。
