# Hub 多服务器管理 + 跨租户跨机部署 + GPU/端点池化

**日期：** 2026-08-12
**作者：** Claude Opus 4.6 + leotangcw
**仓库：** deepanalyze-hub（主）+ deepanalyze（次）
**目标版本：** Hub v1.1.0 / DA v1.0.3

---

## 1. 背景与动机

### 1.1 同事反馈的核心痛点

> 「HUB 部署 worker 的时候，应该先选择本机还是其他机器，其实不应该区分本机还是其他机器，统一都变成选哪个 IP 的机器就行了，因为都是部署节点。」
>
> 「他希望通过 HUB 直接可以给其他租户开独立环境，现在只能开本机的，他希望能开到其他机器上。」

### 1.2 现状（已调研事实）

- `host_servers` 表已存在，**全局资源池**（无 org_id），仅 super_admin 可管理
- `POST /workers/deploy` 后端**已支持**任意 org_id + host_server_id 组合
- `DeployWorkerModal` 用「有 host_server / 没有 host_server」的隐式分支处理本机 vs 远程，UX 不友好
- `WorkerApproval.tsx:296` 硬编码 `orgId=""`，super_admin 生成 Join Token 会 400 报错
- `LocalDockerExecutor` 是 127 行死代码，无任何文件 import
- `host_servers.last_probe_at/ok` 字段已定义但无任何代码写入
- 前端 `HostServerForm` 未暴露 SSH key 输入（后端已支持加密存储）
- 缺「调用者是否属于目标 org」校验，任意 org_admin 能跨 org 部署（潜在越权）

### 1.3 用户场景描述（来自用户原话）

- 企业内一般有很多服务器，Hub 要把这些服务器作为 DA 的承载体
- Hub 给不同的个人分配 DA，每个人的 DA 是独立容器，数据隔离
- 个人 DA 通过自己的用户密码登录，或从 Hub 统一认证登录（SSO 已有设计）
- Hub 与不同服务器有心跳，能管理和在不同服务器上下发 DA
- 通过 IP/用户/密码添加管理不同机器资源
- 能看到 DA 人员的分配情况和机器的负载可分配数量

---

## 2. 设计原则

### 2.1 Hub = 协作中介，不是资源调度器

**核心约束：Hub 不做 GPU 槽位分配，不做模块部署决策，不持有任何「真相状态」。**

所有资源决策（哪张卡能给谁）由 DA 本地自治。Hub 只做：
- **注册/发现**：机器、用户、端点
- **心跳聚合**：健康状态、资源占用、端点暴露
- **部署触发**：执行 SSH + docker run
- **配置注入**：首次部署 env

### 2.2 个人版 DA 与 Hub 版 DA 行为一致

- 个人独立版 DA：本地看资源、本地决策、本地部署，不连 Hub
- Hub 版 DA：本地看资源、本地决策、本地部署，**额外**通过心跳把非敏感信息（占用 + 端点）同步给 Hub，让其他 DA 可复用

### 2.3 GPU 不预分配，按需占用

- 部署 DA 时默认不指定 GPU，DA 启动后用户按需自助选卡
- 模块（embedding/ASR/OCR/MinerU/Docling/VLM）都支持「本地部署 + 远端 API」双模式
- 默认推荐远端 API（多人共享一个端点，省 GPU）
- DA 启动本地模块时优先单卡复用（一张卡跑多个模块），不行再选其他卡
- **不允许抢占非 DA 任务的 GPU**（训练任务等）

---

## 3. 整体架构

```
┌─────────────────────────────────────────────────────────────────┐
│              Hub（信息中介 + 部署执行器 + 心跳聚合器）           │
│                                                                 │
│  数据：                                                         │
│  - host_servers（全局池，无 org_id）                            │
│  - workers（DA 实例，含 host_id 关联）                          │
│  - worker_endpoints（新：端点目录）                             │
│  - host_gpu_status（新：GPU 三态分类快照）                      │
│  - host_probe_snapshots（新：CPU/MEM/磁盘指标）                 │
│  - join_tokens / config_templates（已有，复用）                 │
│                                                                 │
│  服务：                                                         │
│  - Probe Agent（每 60s SSH/spawn 扫描所有主机）                 │
│  - Endpoint Health Checker（每 120s 健康检查端点目录）          │
│  - Loopback Host Auto-Register（启动时注册 Hub 本机为           │
│    hostname='hub-local' 的 host_server，详见 §6.1.1）           │
└─────────────────────────────────────────────────────────────────┘
       ↑↓ SSH + docker run              ↑↓ HTTP（心跳 + 端点查询）
┌──────┴──────────┐                ┌───────┴────────┐
│ host_server (N) │                │   DA 容器 (M)   │
│ + 物理资源      │ ← docker run → │  - 本地 GPU 决策│
│ + 其他任务      │                │  - 模块部署     │
│ (训练等)        │                │  - 心跳上报     │
└─────────────────┘                │  - 端点暴露     │
                                   └─────────────────┘
```

---

## 4. 数据模型变更

### 4.1 `worker_endpoints` 表（migration 041）

```sql
CREATE TABLE worker_endpoints (
  id              TEXT PRIMARY KEY,
  worker_id       TEXT NOT NULL REFERENCES workers(id) ON DELETE CASCADE,
  host_id         TEXT REFERENCES host_servers(id) ON DELETE SET NULL,
  module          TEXT NOT NULL CHECK (module IN ('embedding','asr','ocr','mineru','docling','vlm','other')),
  endpoint_url    TEXT NOT NULL,
  health_url      TEXT,
  is_local_gpu    BOOLEAN NOT NULL DEFAULT false,
  memory_used_mb  INT,
  device_id       INT,
  model_name      TEXT,
  remote_fallback TEXT,
  health_status   TEXT NOT NULL DEFAULT 'unknown'
                  CHECK (health_status IN ('healthy','unhealthy','unknown')),
  last_checked    TIMESTAMPTZ,
  last_heartbeat  TIMESTAMPTZ NOT NULL DEFAULT now(),
  created_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX idx_worker_endpoints_worker_module ON worker_endpoints(worker_id, module);
CREATE INDEX idx_worker_endpoints_module ON worker_endpoints(module);
CREATE INDEX idx_worker_endpoints_host ON worker_endpoints(host_id) WHERE host_id IS NOT NULL;
```

### 4.2 `host_gpu_status` 表（migration 042）

```sql
CREATE TABLE host_gpu_status (
  host_id           TEXT NOT NULL REFERENCES host_servers(id) ON DELETE CASCADE,
  device_id         INT NOT NULL,
  gpu_uuid          TEXT,
  model             TEXT,
  total_memory_mb   INT,
  used_memory_mb    INT,
  classified_as     TEXT NOT NULL CHECK (classified_as IN ('free','da','external')),
  da_worker_id      TEXT REFERENCES workers(id) ON DELETE SET NULL,
  da_module         TEXT,
  processes         JSONB NOT NULL DEFAULT '[]',
  last_seen         TIMESTAMPTZ NOT NULL DEFAULT now(),
  PRIMARY KEY (host_id, device_id)
);
CREATE INDEX idx_host_gpu_status_classified ON host_gpu_status(classified_as);
```

### 4.3 `host_probe_snapshots` 表（migration 043）

```sql
CREATE TABLE host_probe_snapshots (
  id          BIGSERIAL PRIMARY KEY,
  host_id     TEXT NOT NULL REFERENCES host_servers(id) ON DELETE CASCADE,
  probed_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
  ok          BOOLEAN NOT NULL,
  payload     JSONB NOT NULL,
  cpu_cores   INT,
  mem_total_mb INT,
  mem_used_mb INT,
  disk_total_gb INT,
  disk_used_gb INT
);
CREATE INDEX idx_host_probe_snapshots_host_time ON host_probe_snapshots(host_id, probed_at DESC);
```

### 4.4 权限扩展（migration 044）

新增 `endpoint:read` 权限，授予 super_admin / org_admin / user 三角色。

### 4.5 复用现有资源（不修改）

- `host_servers` 表保持原 schema，只填充 `last_probe_at/ok`
- `workers` 表保持原 schema，`gpu_device` 字段语义不变（主要 GPU 设备号，可空）
- `config_templates` 表的 `env_overrides` JSONB 字段直接复用为「首次部署注入的配置包」
- `join_tokens` 表无修改
- `sso_tickets` 表无修改

---

## 5. GPU 三态分类 + DA 选卡启发式

### 5.1 三态定义

| 状态 | 含义 | DA 可见性 |
|---|---|---|
| **free** | 当前无任何 GPU 进程 | ✅ 可选用 |
| **da-occupied** | 有 DA 容器声明占用（docker label `da-managed=true`） | ✅ 自己占的可复用；别人占的不可选 |
| **external-occupied** | 有非 DA 进程占用（训练任务等） | ❌ 不可见，不可抢 |

### 5.2 分类算法（Probe Agent 在每台 host_server 上执行）

```
1. nvidia-smi --query-compute-apps=pid,gpu_uuid,used_memory --format=csv
   → 得到「每张卡上所有 GPU 进程」
2. docker ps --filter label=da-managed=true --format '{{.ID}}'
   + docker inspect <id> --format '{{.State.Pid}} {{.HostConfig.DeviceRequests}}'
   → 得到「DA 容器 PID 列表 + 声明的 GPU 设备」
3. 三态判定：
   - 卡上有进程 + 进程 PID 属于某 DA 容器 → da-occupied（da_worker_id 从容器 label 取）
   - 卡上有进程 + 不属于任何 DA 容器 → external-occupied
   - 卡上无进程 → free
```

### 5.3 DA 侧选卡启发式（DA 仓库内，独立模块）

```
DA 启动本地模块时：
  1. GET /api/v1/host-servers/:my_host_id/gpu-status?classify=for-me
     → 返回 [{device_id, status: 'free'|'mine', used_mem, total_mem, my_modules: [...]}]
  2. 启发式排序（优先单卡复用）：
     a. 优先「mine」卡（自己已占的），按「叠加该模型后总显存」升序
     b. 然后「free」卡，按可用显存降序
     c. 排除「external」卡
  3. 评估显存可行性：
     - 模型显存估算默认值（可通过 config 覆盖）：embedding≈2GB, asr≈4GB, ocr≈4GB, mineru≈8GB, docling≈6GB, vlm≈16GB
     - 已部署模块显存之和 + 新模块 ≤ 单卡显存 × 0.85（留 15% 余量）→ 可单卡复用
  4. 没有可行卡 → 提示「无可用 GPU，请使用远端 API 端点」
```

**关键约束：** 这部分逻辑完全在 DA 仓库内，Hub 不参与决策。Hub 只暴露「自己已占 + 空闲」给 DA。

### 5.4 容器 label 约定

所有 DA 容器启动时必须加 label，Probe Agent 据此过滤：

```bash
docker run -d \
  --label da-managed=true \
  --label da-worker-id=wkr_xxx \
  --label da-org-id=org_xxx \
  ...
```

---

## 6. 分阶段实施（四阶段递进）

### 6.1 P1：基础设施

**目标：** 让 Hub 真正成为「多机管理器」。

#### 6.1.1 Hub 本机 loopback 自动注册

- Hub 启动时（`app.ts` 的 `listen()` 成功回调内）后台异步任务
- 幂等：先查 `hostname='hub-local' OR ssh_target_host IN ('127.0.0.1','localhost')`，存在则跳过
- 不存在则 INSERT：
  - `hostname='hub-local'`
  - `ssh_target_host='127.0.0.1'`
  - `ssh_target_port=process.env.HUB_LOCAL_SSH_PORT ?? 22`
  - `ssh_user=process.env.HUB_LOCAL_SSH_USER ?? 'root'`
  - `ssh_key_encrypted=NULL`（特殊处理，probe 时不走 SSH 直接 spawn）
  - `labels={"auto_registered": true, "loopback": true}`

#### 6.1.2 LocalSpawnExecutor（新建）

新建 `src/domain/local-spawn-executor.ts`，实现 `SshExecutor` 接口，用 `child_process.spawn` 直接执行命令。

```typescript
export class LocalSpawnExecutor implements SshExecutor {
  async exec(cmd: string, opts?: { timeoutMs?: number }): Promise<ExecResult>;
  async putFile(path: string, content: string): Promise<void>;
  async getFile(path: string): Promise<string>;
}
```

扩展 `worker-ssh.ts` 的 `connectSshForWorker`：若 `host_server.labels.loopback === true` → 返回 `LocalSpawnExecutor`，否则 `connectRealSsh`。

#### 6.1.3 删除 LocalDockerExecutor

整文件删除 `src/domain/local-docker-executor.ts`（127 行死代码）。

#### 6.1.4 HostServerForm 补 SSH key 字段

`HostServerForm.tsx:418` 注释「SSH key 字段暂未实现」的占位补全：

- 新增 `<textarea>`：粘贴 PEM 格式私钥
- 后端 `POST/PATCH /host-servers` 新增可选字段 `ssh_private_key_pem`，调 `encryptString()` 存到 `ssh_key_encrypted`
- GET 响应不返回明文，只返回 `has_ssh_key: boolean`

#### 6.1.5 后台 Probe Agent

新建 `src/services/host-probe.ts`。

- 触发：Hub 启动后 `setInterval`（默认 60s，可配 `HOST_PROBE_INTERVAL_SEC`）
- 单次扫描：每台 `active` host_server 并发执行
- executor 选择：`labels.loopback === true` → `LocalSpawnExecutor`，否则 `connectRealSsh`
- 命令清单（每条 timeout 5s）：
  1. `echo ok`（SSH 通断）
  2. `nvidia-smi --query-gpu=index,uuid,name,memory.total,memory.used --format=csv`
  3. `nvidia-smi --query-compute-apps=pid,gpu_uuid,used_memory --format=csv`
  4. `docker ps --filter label=da-managed=true --format '{{.ID}}'`
  5. `docker inspect <id1> <id2> ... --format '{{.Id}}|{{.State.Pid}}|{{.HostConfig.DeviceRequests}}'`（一次 inspect 多容器，解析多行输出）
  6. `free -m | awk '/Mem:/ {print $2,$3,$4}'`
  7. `df -BG / | awk 'NR==2 {print $2,$3,$4,$5}'`
  8. `nproc`
- 聚合 + 三态分类（§5.2 的算法）
- 写库（事务）：
  - DELETE FROM `host_gpu_status` WHERE host_id=$1; 然后批量 INSERT 当前结果（短事务内全量刷新）
  - INSERT `host_probe_snapshots`（payload JSONB）
  - UPDATE `host_servers SET last_probe_at=now(), last_probe_ok=true/false`
- 失败处理：SSH 不通 → `last_probe_ok=false` + `host_gpu_status` 该机所有行 DELETE；部分命令失败 → 该字段 null

#### 6.1.6 P1 测试

| 测试目标 | 方法 |
|---|---|
| Hub 本机 loopback 自动注册 | 单测：mock DB，第一次启动 INSERT，第二次幂等跳过 |
| LocalSpawnExecutor.exec | 单测：`echo hello` / `exit 1` 验证 stdout/stderr/exit |
| 三态分类算法 | 单测：fixture nvidia-smi + docker inspect 输出，断言分类 |
| Probe Agent 单机扫描 | 集成测试：mock SshExecutor.exec 返回 fixture，断言写库 |
| Probe Agent 失败处理 | 集成测试：mock exec reject，断言 `last_probe_ok=false` + gpu_status 清空 |
| HostServerForm SSH key 加密 | 集成测试：POST 带 `ssh_private_key_pem`，断言 DB 加密 + GET 不返回明文 |

---

### 6.2 P2：部署链路

**目标：** 让任意 super_admin/org_admin 在 DeployWorkerModal 上选「组织中的用户 + 机器」一键部署，小白用户拿到 DA 后开箱即用。

#### 6.2.1 DeployWorkerModal 重构

**新布局（4 个 section）：**

```
① 部署目标（搜索式用户选择器）
   - 输入框搜索用户名/部门
   - 每个选项展示「用户名 (组织路径)」
   - 选中后 organization_id 自动从用户记录取

② 目标机器（总是显示，含 hub-local）
   - 下拉每项带「GPU 余量」标签
   - 来自 host_gpu_status 聚合

③ 镜像与资源
   - image_tag 下拉
   - GPU 设备默认「不指定」（DA 内自助选）

④ 配置注入
   - 「首次启动注入基础配置」开关（默认开）
   - 配置模板下拉（来自 config_templates 表）
```

#### 6.2.2 新增 API

```typescript
// HUB 仓库 frontend/src/api/client.ts
searchUsersForDeploy: (query: string) =>
  request<{ users: Array<{ id, display_name, username, org_path, org_id }> }>(
    "GET", `/users/deploy-search?q=${encodeURIComponent(query)}`),

getHostServerGpuSummary: (id: string) =>
  request<{ total: number, free: number, da_used: number, external_used: number }>(
    "GET", `/host-servers/${id}/gpu-summary`),
```

RBAC 范围：super_admin 见全部用户/机器；org_admin 见本 org 子树。

#### 6.2.3 requireOrgMember 中间件（新建）

新建 `src/server/middleware/require-org-member.ts`：

- super_admin 绕过
- 否则取目标 org（路径参数 / body / query），与调用者的 `organization_id` 比对
- 同树校验：`getOrgPath(targetOrgId).startsWith(getOrgPath(userOrgId))`
- 失败返回 403「跨组织操作被拒」

应用范围（在 `jwtAuth + requirePermission` 之后）：
- `POST /workers/deploy`
- `POST /workers/join-tokens`
- `POST /workers/:id/approve|reject`
- `POST /workers/:id/upgrade|stop|restart|rollback`
- `POST /orgs/:orgId/children` 等组织写操作

#### 6.2.4 修复 WorkerApproval orgId bug

`WorkerApproval.tsx:294-311` 的 `orgId = ""` 修复：

- 调 `api.me()` 取当前用户
- 若 `is_super_admin === true` → 弹出 `<OrgPickerModal>`（新建，树形选择，复用 OrgTree 数据）
- 若 `organization_id` 有值 → 直接用
- 否则 → 报错「你的账号未绑定组织，无法生成 Join Token」

#### 6.2.5 首次部署 env 注入

**数据流：**
```
DeployWorkerModal 选「企业默认模板」
  → POST /workers/deploy body 多带 config_template_id
  → 后端部署时取 config_templates.env_overrides (JSONB) 转成 KEY=VALUE
  → deployWorkerStack({ envVars: { ...defaultHubVars, ...templateEnvs, ...perUserVars } })
  → DA 启动时优先读 env，env 有值就跳过 onboarding
```

**默认注入的 env 变量：**

| env key | 来源 | 用途 |
|---|---|---|
| `DA_SERVER_URL` | hubBaseUrl | DA 找 Hub 上报心跳 |
| `DA_WORKER_TOKEN` | join_token | 心跳认证 |
| `DA_ORG_ID` | body.organization_id | RBAC |
| `DA_AUTH_MODE` | "hub" | 启用 Hub SSO 跳转 |
| `DA_SSO_TICKET` | sso_tickets 表 | 首次 SSO 票据 |
| `DA_DEFAULT_USER_ID` | assigned_user_id | 自动登录目标用户 |
| `EMBEDDING_API_URL` | config_template | 模块端点 |
| `ASR_API_URL` | config_template | 模块端点 |
| `LLM_API_URL` + `LLM_API_KEY` | config_template | LLM 配置 |
| `DA_PRECONFIGURED` | "1" | 标记「已预配置」，DA 跳过引导 |

#### 6.2.6 DA 容器加 label

`worker-deployment.ts` 的 `docker run` 命令统一加：
- `--label da-managed=true`
- `--label da-worker-id=${workerId}`
- `--label da-org-id=${orgId}`

#### 6.2.7 P2 测试

| 测试目标 | 方法 |
|---|---|
| requireOrgMember 中间件 | 单测：mock isSuperAdmin/userOrgId/参数，断言通过/拒绝 |
| 同树校验 path.startsWith | 单测：fixture 几组 path 关系 |
| WorkerApproval super_admin 分支 | 集成测试：mock api.me 返回 super_admin，断言弹出 OrgPicker |
| WorkerApproval org_admin 分支 | 集成测试：mock api.me 返回 org_admin with org_id，断言直接调 API |
| env 注入基础配置 | 集成测试：POST /deploy 带 config_template_id，断言 deployWorkerStack 收到展开后 envVars |
| da-managed label | 集成测试：mock SshExecutor，断言 docker run 命令含 label |
| 用户搜索 API RBAC 范围 | 集成测试：super_admin 见全部，org_admin 只见本树 |

---

### 6.3 P3：心跳契约升级

**目标：** DA 心跳上报「我占了哪些卡 + 暴露了哪些端点」，Hub 聚合成端点目录供其他 DA 查询。

#### 6.3.1 心跳协议扩展

新增 2 个数组字段（向后兼容，老 DA 不送则 `?? []`）：

```typescript
{
  ...原有字段...,

  gpu_usage: [
    {
      device_id: 0,
      module: "embedding",           // embedding/asr/ocr/mineru/docling/vlm
      endpoint_url: "http://10.0.1.5:21010",
      memory_used_mb: 2048,
      model_name: "bge-m3",
      started_at: "2026-08-12T10:00:00Z"
    }
  ],

  local_endpoints: [
    {
      module: "embedding",
      endpoint_url: "http://10.0.1.5:21010",
      health_url: "http://10.0.1.5:21010/health",
      is_local_gpu: true,
      remote_api_fallback: "https://api.openai.com/v1/embeddings"
    }
  ]
}
```

上报频率：
- 心跳主循环不变（30s）
- `gpu_usage` / `local_endpoints` 在模块启动/停止时立即推送一次

#### 6.3.2 心跳写入逻辑

```typescript
async function syncWorkerEndpoints(workerId: string, gpu_usage: GpuUsage[], local_endpoints: LocalEndpoint[]) {
  const hostId = await getWorkerHostId(workerId);

  for (const ep of local_endpoints) {
    const gpuMatch = gpu_usage.find(g => g.module === ep.module);
    await query(`INSERT INTO worker_endpoints ... ON CONFLICT (worker_id, module) DO UPDATE SET ...`, [...]);
  }

  const reportedModules = local_endpoints.map(e => e.module);
  await query(
    `DELETE FROM worker_endpoints WHERE worker_id=$1 AND NOT (module = ANY($2::text[]))`,
    [workerId, reportedModules]
  );
}
```

#### 6.3.3 端点目录 API

**`GET /api/v1/endpoints`**（受 `endpoint:read` 权限保护）

```typescript
type EndpointQuery = {
  module?: 'embedding' | 'asr' | 'ocr' | 'mineru' | 'docling' | 'vlm';
  host_id?: string;
  exclude_worker_id?: string;
  health?: 'healthy' | 'unhealthy' | 'unknown' | 'any';
  limit?: number;  // 默认 50
};
```

#### 6.3.4 Endpoint Health Checker（新建）

新建 `src/services/endpoint-health-checker.ts`：

- 触发：Hub 启动后 `setInterval`（默认 120s，可配 `ENDPOINT_HEALTH_CHECK_INTERVAL_SEC`）
- 单次扫描：`SELECT * FROM worker_endpoints WHERE health_status != 'healthy' OR last_checked < now() - 5min`
- 每条记录 `fetch(health_url, { signal: AbortSignal.timeout(3000) })`，并发上限 20
- 200 → healthy；否则 → unhealthy；连续 5 次失败保留记录但状态 unhealthy
- `last_heartbeat` 超 1 小时未刷新 → 整行 DELETE

#### 6.3.5 host_gpu_status 双源融合

| 源 | 触发 | 写什么 |
|---|---|---|
| Probe Agent | 每 60s 主动扫 | 完整三态分类（free/da/external），含 processes[] |
| DA 心跳 | 每 30s 上报 | da-occupied 状态的精细化（worker_id + module 映射） |

**策略：** Probe Agent 是主源（全量刷新）；DA 心跳是补强（增量更新 da_worker_id/da_module 字段）。冲突时以 Probe 为准（DA 上报 device 但 Probe 说是 external → 心跳忽略 + 日志告警）。

#### 6.3.6 DA 侧改动

| 模块 | 改动 |
|---|---|
| `src/services/hub-client.ts` | 心跳 payload 增加 `gpu_usage[]` + `local_endpoints[]` |
| `src/services/modules/` | 各模块启动时向 hub-client 注册 endpoint 信息 |
| `src/services/modules/ui/` | 「模块部署」面板接入「查端点目录」+「选卡启发式」 |
| `src/server/routes/` | 代理 `GET /api/v1/endpoints` 转发到 Hub |

**DA 模块部署新流程：**
```
用户点「本地部署 embedding」：
  1. GET /api/hub-proxy/endpoints?module=embedding&host_id=myhost&exclude_worker_id=me
  2. 显示「可复用端点」列表（如果有 healthy 的）
     - 选「用张三的 embedding 端点」 → 保存到 DA 配置，跳过本地部署
     - 选「自己部署」 → 进入下一步
  3. GET /api/hub-proxy/host-servers/myhost/gpu-status?classify=for-me
  4. 单卡复用启发式（§5.3）
  5. 启动容器 → hub-client.heartbeat() 立即推送 → Hub 写入 worker_endpoints + host_gpu_status
```

#### 6.3.7 P3 测试

| 测试目标 | 方法 |
|---|---|
| 心跳 payload 解析（新字段可选） | 单测：fixture 老/新格式 |
| syncWorkerEndpoints UPSERT | 集成测试：心跳两次（第二次少一个模块），断言 DELETE 生效 |
| `GET /endpoints` 过滤 | 集成测试：seed 多条，验证 module/host/exclude/health 过滤 |
| 健康检查任务 | 集成测试：mock fetch 200/500/timeout |
| 自动清理过期端点 | 集成测试：fixture 1 小时前 last_heartbeat，断言 DELETE |
| GPU 三态融合 | 集成测试：先 Probe 写入，再 DA 心跳更新，断言一致性 |
| Probe 与心跳冲突告警 | 集成测试：DA 上报 device 0 但 Probe 说是 external，断言忽略 + 日志 |

---

### 6.4 P4：视图与运营

**目标：** 把 P1-P3 收集的数据可视化，回答「机器还有多少余量」「DA 都分配给了谁」。

#### 6.4.1 Dashboard 全局资源总览

页面顶部新增「资源总览」面板：
- 主机数（Active/Maintenance/Down）
- GPU 总量（空闲 / DA 占用 / 外部占用 — 三态独立显示）
- DA 实例数
- 已分配用户数 / 总用户数

API：`GET /host-servers?include=stats` + `GET /workers?summary=true`

**关键设计：** 「外部占用」明确展示，让管理员知道实际可分配余量。

#### 6.4.2 HostServerDetail 升级

新增三个 section：
- **GPU 卡级占用可视化**：每张卡一行，含 da-occupied/free/external 三态 + 同卡多模块展开 + processes 详情
- **已部署 DA 列表**：该机所有 worker，含用户/组织/镜像/状态
- **本机暴露的端点**：从 `worker_endpoints WHERE host_id=$1`

#### 6.4.3 端点目录页 `/endpoints`（新）

全局视图（跨所有主机），支持 module/host/health 过滤。

#### 6.4.4 用户-DA 分配视图 `/allocations`（新）

回答用户原话「DA 人员的分配情况」：
- 视图切换：按用户 / 按组织 / 按机器
- 「按用户」：每用户展开其名下的 DA 列表（含 host/GPU/状态）
- 显示「未分配 DA 的用户」（联 users 表 LEFT JOIN workers）

API：`GET /workers/allocations?group_by=user|org|host`

#### 6.4.5 P4 测试

| 测试目标 | 方法 |
|---|---|
| Dashboard 资源聚合 API | 集成测试：seed 4 主机 + 12 worker + 多种 GPU 状态 |
| 外部占用统计 | 集成测试：fixture external-occupied 卡，断言独立计数 |
| GPU 卡级可视化组件 | 单测：fixture host_gpu_status 数据 |
| 端点目录过滤 | 集成测试：seed 多端点，断言过滤 |
| 分配视图 LEFT JOIN | 集成测试：fixture 部分用户无 worker，断言显示「未分配」 |

---

## 7. 错误处理与降级

| 故障 | 降级行为 |
|---|---|
| Probe Agent SSH 不通 | `last_probe_ok=false`，`host_gpu_status` 该机所有行 DELETE；Dashboard 标「⚠」；部署时该机从下拉排除 |
| Probe Agent nvidia-smi 失败 | 该字段 null；不影响 SSH 通断判定 |
| DA 心跳上报端点失败 | 心跳主循环下次重试；端点目录该记录 `last_heartbeat` 超时后 DELETE |
| 健康检查 fetch 超时 | 单端点不影响其他；连续 5 次失败标 `unhealthy` |
| 配置模板不存在 | 部署回退到默认 env 包（仅注入 DA_SERVER_URL/TOKEN/ORG/SSO） |
| `requireOrgMember` 拒绝 | 返回 403 + 明确错误信息「跨组织操作被拒」 |
| Loopback 主机注册失败 | 日志告警但不阻塞 Hub 启动 |
| LocalSpawnExecutor 执行失败 | 与 SSH 失败同处理（`last_probe_ok=false`） |

---

## 8. Migration 清单

### 8.1 Hub 仓库（4 个 migration）

| # | 文件 | 内容 |
|---|---|---|
| 041 | `041_worker_endpoints.ts` | `worker_endpoints` 表 |
| 042 | `042_host_gpu_status.ts` | `host_gpu_status` 表 |
| 043 | `043_host_probe_snapshots.ts` | `host_probe_snapshots` 表 |
| 044 | `044_endpoint_read_perm.ts` | `endpoint:read` 权限 + 授 3 角色 |

所有 migration 用 `CREATE TABLE IF NOT EXISTS`，可 `DROP TABLE` 回滚。不修改现有列定义。

### 8.2 DA 仓库

无 migration。DA 不持久化端点目录，每次启动查 Hub。

---

## 9. 跨仓库改动汇总

| 仓库 | 阶段 | 改动文件数 | 关键文件 |
|---|---|---|---|
| **deepanalyze-hub** | P1 | ~8 | `host-probe.ts`(新) + `HostServerForm.tsx` + `HostServerRepo` + `worker-ssh.ts` + `local-spawn-executor.ts`(新) + `local-docker-executor.ts`(删) + `app.ts` + migration 042/043 |
| | P2 | ~6 | `DeployWorkerModal.tsx`(重构) + `require-org-member.ts`(新) + `WorkerApproval.tsx` + `worker-deployment.ts` + `users.ts`(deploy-search) + `OrgPickerModal.tsx`(新) |
| | P3 | ~5 | `worker_endpoints` migration 041 + `endpoints.ts`(新 route) + `endpoint-health-checker.ts`(新) + `workers.ts`(心跳扩展) + permission 044 |
| | P4 | ~5 | `Dashboard.tsx` + `HostServerDetail.tsx` + `EndpointDirectoryPage.tsx`(新) + `AllocationsPage.tsx`(新) + `App.tsx` |
| **deepanalyze**（DA） | P3 | ~4 | `hub-client.ts`(心跳扩展) + 模块 endpoint 注册 + 模块部署 UI + 路由代理 |

---

## 10. 回滚策略

| 阶段 | 回滚方式 |
|---|---|
| P1 | `host_gpu_status`/`host_probe_snapshots` 表保留无副作用（前端不读）；`loopback` 主机可手动 DELETE；`LocalDockerExecutor` 删除前 git tag 备份 |
| P2 | `requireOrgMember` 可单独 revert；WorkerApproval 修复可单独 revert；DeployWorkerModal 重构是大改，保留旧组件备份 |
| P3 | 心跳新字段向后兼容；`worker_endpoints` 可空跑；可单独 disable 健康检查器 |
| P4 | 前端独立，可单独 revert 不影响后端 |

**关键点：** 每个 migration 都可 `DROP TABLE` 回滚；不修改现有列定义，全部加新列/新表。

---

## 11. 不在本期的内容（未来扩展）

- **GPU 时间片共享**：一张卡多个 DA 容器时分复用（需 NVIDIA MIG 预配置）
- **跨机端点负载均衡**：Hub 自动选最近的 healthy 端点（目前 DA 手动选）
- **资源配额**：给每个 org 设「最多用 N 张 GPU」（目前无配额，先到先得）
- **告警系统**：GPU 余量低于阈值 / 端点不健康时的 webhook / 邮件通知
- **历史指标存储**：长期保留 probe_snapshot 用于趋势分析（目前只查最新）
- **DA 自动扩缩容**：根据 DA 内部负载自动启停模块（目前完全用户驱动）

---

## 12. 升级注意（写给运维）

- **DB schema 自动迁移**：v1.1.0 含 4 个新 migration，无需手动操作
- **配置变量**：新增 `HOST_PROBE_INTERVAL_SEC` / `ENDPOINT_HEALTH_CHECK_INTERVAL_SEC` / `HUB_LOCAL_SSH_PORT` / `HUB_LOCAL_SSH_USER`，都有合理默认值
- **本机 loopback 主机**：Hub 首次启动会自动注册 `hostname='hub-local'` 的 host_server，无需手动操作；如不希望注册可在启动后手动 DELETE
- **SSH key 加密**：AES-256-GCM，主密钥来自 `HUB_DATA_KEY` env（已有），缺失时 fallback 到 JWT secret（不推荐）
- **DA 容器 label**：升级到 v1.0.3 后 DA 部署的容器自动加 `da-managed=true` label；老版本 DA 部署的容器 Probe Agent 会判定为「external-occupied」（误判但不影响业务，重启 DA 后修复）
- **GPU 三态分类**：首次扫描前 `host_gpu_status` 表为空，Dashboard GPU 数字会显示 0；60s 后第一次 probe 完成后正常显示

---

**End of Spec**
