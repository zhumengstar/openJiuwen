# Plan 2.1 Follow-ups 设计

## 上下文

Plan 2.1（worker 容器化部署）已完成并推送（commits `39e5179..66d51aa`，44 个 commits），final review 通过。但 review 识别了 **11 个 deferred Minors**（无阻断），其中 3 个是实质性架构改动（#9 端口、#10 SSH helper、#11 deployWorkerStack 切换），8 个是小清理（#1-#8）。

`deployWorkerStack` 和 `deleteWorkerStack` 当前**没有生产 caller**（仅测试），意味着 Plan 2.1 建好的 B-mode 机器完全闲置。本设计收尾这部分技术债。

## 目标

处理全部 11 个 follow-up：
- 8 个小清理：测试加固 + defense-in-depth 校验
- 3 个实质改动：#9 端口分配 + #10 SSH helper 提取 + #11 切 `POST /deploy` 到 `deployWorkerStack`

## 范围

**全部针对 Hub repo**（`/mnt/d/code/deepanalyze/deepanalyze-hub`）。不涉及 DA repo 代码。

**Out of scope**：
- `upgradeWorker` 内部从 `deployWorker` 切到 `deployWorkerStack`（保守保留 A-mode 升级路径）
- Plan 2.1 wontfix items（10 个 cosmetic / 风格 / 测试方法学选择）
- `POST /:id/upgrade` 路径（保留现有 `upgradeWorker → deployWorker` 调用链）

## Section 1: #11 deployWorkerStack 切换（保守版）

### 当前状态

- `routes/workers.ts:349` `POST /deploy`：解析 body → INSERT workers 行 → fire-and-forget 调用 `deployWorker({...containerPort: 21000, ...})`
- `routes/workers.ts:581` `POST /:id/upgrade`：调用 `upgradeWorker`，后者内部调 `deployWorker`
- `deployWorkerStack` 和 `deleteWorkerStack` 仅测试调用

### 修改

**唯一改动**：`routes/workers.ts:447-469`（`POST /deploy` 内的 fire-and-forget 块）

把 `deployWorker({workerId, sshHost, sshPort, sshUser, sshPrivateKeyPem, imageTag, source, hubBaseUrl, containerName, containerPort: 21000, envVars, volumeMounts, initiatedBy, healthTimeout})` 替换为 `deployWorkerStack({workerId, imageTag, initiatedBy, hostServerId?})`。

`deployWorkerStack` 内部负责：
- 从 workers 表 + host_servers fallback 解析 SSH 凭据
- 解密私钥 + 建立 SSH 会话
- `ensureWorkerNetwork` → `ensurePgCredentials` → `ensurePgContainer`
- 调 `deployWorker` 拉容器
- 关闭 SSH

### 保留

- `routes/workers.ts:374` `allocatePortBlock` 调用不变（仍写 `workers.host_port`）
- `routes/workers.ts:434` pre-create INSERT 不变（虽然硬编码 21000 → 见 Section 3.2 修复）
- `routes/workers.ts:440` 写入 `workers.host_port` 不变
- `upgradeWorker` 内部仍调 `deployWorker`（A-mode 升级路径保留）
- `migrateWorker` 脚本不变

### 风险

- `deployWorkerStack` 之前只在测试里跑过，第一次生产调用可能暴露问题
- 缓解：手动 e2e 验证（部署一个 test worker 全流程）

## Section 2: #10 SSH helper 提取（宽提取）

### 当前状态

5 个站点各自实现 SSH 凭据解析 + 解密 + 连接：

| 站点 | 文件:行 | 当前 API | host_server fallback |
|------|---------|----------|---------------------|
| `upgradeWorker` | worker-deployment.ts:305-442 | 新 `connectRealSsh` + `SshExecutor` | ❌ 只读 workers 行 |
| `deployWorkerStack` | worker-deployment.ts:711-828 | 新 `connectRealSsh` + `SshExecutor` | ✅ 自带 |
| `deleteWorkerStack` | worker-deployment.ts:852-933+ | 新 `connectRealSsh` + `SshExecutor` | ✅ 自带 |
| `stopWorker` | worker-deployment.ts:444-... | **老** `connectSsh` + `ssh2.Client` | ❌ 只读 workers 行 |
| `migrateWorker` | scripts/migrate-workers-to-b.ts:125-182 | 新 `connectRealSsh` + `decryptString` 直调 | ✅ 自带 |

推测 `restartWorker`/`rollbackWorker` 同 `stopWorker` 模式（待实施时确认）。

### 新文件 `src/domain/worker-ssh.ts`

```typescript
// 1) 凭据解析（pure lookup，不 decrypt）
export interface ResolvedSshCreds {
  host: string;
  port: number;
  user: string;
  encryptedKey: string;
  source: "worker" | "host_server";
}

export interface ResolveSshCredsOpts {
  hostServerId?: string;  // 显式指定，否则读 workers.host_id
}

export interface ResolveSshCredsDeps {
  query?: <T = Record<string, unknown>>(text: string, params?: unknown[]) => Promise<{ rows: T[] }>;
}

export async function resolveSshCredentials(
  workerId: string,
  opts?: ResolveSshCredsOpts,
  deps?: ResolveSshCredsDeps,
): Promise<ResolvedSshCreds>

// 2) 一站式连接（resolve + decrypt + connect）
export interface ConnectResult {
  ssh: SshExecutor;
  ownsSsh: boolean;  // true 表示调用者负责 close
}

export interface ConnectSshForWorkerDeps {
  query?: ...;
  decryptSshKey?: (encrypted: string) => Promise<string>;
  connectRealSsh?: (opts: ConnectOpts) => Promise<SshExecutor>;
}

export async function connectSshForWorker(
  workerId: string,
  opts?: ResolveSshCredsOpts,
  deps?: ConnectSshForWorkerDeps,
): Promise<ConnectResult>
```

### resolve 算法

1. SELECT `ssh_target_host, ssh_target_port, ssh_user, ssh_key_encrypted, host_id` FROM workers WHERE id=$1
2. 若 workers 行 4 个 SSH 字段任一为 null AND (`opts.hostServerId` 或 `workers.host_id` 存在) → fallback SELECT host_servers 行
3. 用 host_servers 字段覆盖 workers 中的 null 字段（workers 显式值优先）
4. 若结果仍任一为 null → throw `no SSH credentials for worker ${workerId}`
5. 返回 `{host, port, user, encryptedKey, source}`，source 标识最终用的来源

### decrypt + connect

- `decryptSshKey` 包装（已存在于 worker-deployment.ts:555-561）— 提取到 worker-ssh.ts，让 worker-deployment.ts 从 worker-ssh.ts re-export 以保持现有 caller 兼容
- `connectRealSsh` 使用现有 SshExecutor 实现
- DI 完整：query / decryptSshKey / connectRealSsh 全部可注入

### 站点迁移

| 站点 | 动作 |
|------|------|
| `upgradeWorker` | 删除 L351-363 的 decrypt + connect 块，改为 `const { ssh } = await connectSshForWorker(workerId, {}, deps)`；保留现有 deps DI 兼容 |
| `deployWorkerStack` | 删除 L742-782 的 host_server fallback + decrypt + connect 块，改为调 `connectSshForWorker`；保留 `deps.ssh` 优先级（pre-connected 注入） |
| `deleteWorkerStack` | 同上 |
| `migrateWorker` | 删除 L152-182 的 host_server fallback + decrypt + connect 块，改为 `connectSshForWorker(workerId, {}, deps)`；统一用 `decryptSshKey` 包装 |
| `stopWorker` | **API breaking**：把 `connectSsh` + `ssh2.Client` 改为 `connectSshForWorker` + `SshExecutor.exec`；命令字符串不变 |
| `restartWorker` / `rollbackWorker` | 同 stopWorker |

### stopWorker 老 API 迁移细节

当前模式（worker-deployment.ts:444-...）：
```typescript
const conn = new Client();
try {
  const privateKey = await decryptSshKey(w.rows[0].ssh_key_encrypted!);
  await connectSsh(conn, {host, port, username, privateKey});
  // ... conn.exec(cmd, (err, stream) => { stream.on('data', ...) })
} finally {
  conn.end();
}
```

迁移后：
```typescript
const { ssh, ownsSsh } = await connectSshForWorker(workerId);
try {
  const r = await ssh.exec("docker stop da-app-...");
  if (r.exitCode !== 0) throw new Error(r.stderr);
} finally {
  if (ownsSsh) await ssh.close();
}
```

行为等价，命令字符串保持原样（`docker stop`、`docker start`、`docker rm -f` 等）。

### 新测试 `tests/domain/worker-ssh.test.ts`

1. resolveSshCredentials: workers 行齐全 → source="worker"
2. resolveSshCredentials: workers 行部分 null + host_server fallback 成功 → source="host_server"
3. resolveSshCredentials: opts.hostServerId 显式覆盖 workers.host_id
4. resolveSshCredentials: 全部 null → throw
5. resolveSshCredentials: workerId 不存在 → throw
6. connectSshForWorker: happy path（DI mock decrypt + connect）
7. connectSshForWorker: decrypt 失败 → throw
8. connectSshForWorker: connect 失败 → throw
9. connectSshForWorker: deps.ssh 注入 → ownsSsh=false

## Section 3: #9 端口分配

### 当前状态

6 处硬编码 `21000`：
- worker-deployment.ts:97, 141, 155, 412, 817
- routes/workers.ts:434, 457
- scripts/migrate-workers-to-b.ts:272, 291

`workers.host_port` 字段已存在（migration 027），`allocatePortBlock()` 已存在（port-allocation.ts:12）。`POST /deploy` L374 已调用 `allocatePortBlock` 并写入 `workers.host_port`（L440），但**没传给 deployWorker**。

### 修改

#### 3.1 `deployWorkerStack` 内部读 workers.host_port

worker-deployment.ts:817 附近，加：
```typescript
const portRow = await q<{ host_port: number | null; port_range_start: number | null }>(
  `SELECT w.host_port, hs.port_range_start
   FROM workers w
   LEFT JOIN host_servers hs ON hs.id = w.host_id
   WHERE w.id = $1`,
  [opts.workerId],
);
const containerPort = portRow.rows[0]?.host_port
  ?? portRow.rows[0]?.port_range_start
  ?? 21000;
```

`deployWorker` 内部 L155 的 `da_url` UPDATE 已经用 `opts.containerPort ?? 21000`，跟着对。

#### 3.2 `routes/workers.ts:434` pre-create INSERT

```typescript
// 当前：
`http://${sshHost}:21000`,
// 改为：
`http://${sshHost}:${hostPort}`,
```

`hostPort` 已在 L374 由 `allocatePortBlock` 返回、L440 已写入 workers.host_port，复用变量即可。

#### 3.3 `routes/workers.ts:457` POST /deploy

切到 `deployWorkerStack` 之后（Section 1），这一行整个被替换，不再需要传 `containerPort`。

#### 3.4 `migrateWorker` 脚本（scripts/migrate-workers-to-b.ts:272）

```typescript
// 当前：
const portFlag = `-p 21000:21000`;  // TODO: 从老容器读 port mapping
// 改为：
const inspectR = await ssh.exec(
  `docker inspect ${oldName} --format '{{range .NetworkSettings.Ports}}${(index . 0).HostPort}${end}}' 2>/dev/null || echo 21000`,
);
const oldPort = parseInt(inspectR.stdout.trim(), 10) || 21000;
const portFlag = `-p ${oldPort}:${oldPort}`;
// 同时：UPDATE workers SET host_port = $2 WHERE id = $1（保留端口）
```

#### 3.5 `upgradeWorker` 内部调用（worker-deployment.ts:412）

```typescript
// 当前：
containerPort: 21000,
// 改为（A-mode 升级也读 host_port）：
containerPort: row.host_port ?? 21000,
```

`row` 是 `upgradeWorker` 上游已 SELECT 的 workers 行，加 `host_port` 到 SELECT 字段。

## Section 4: Batch A 小清理（#1-#8）

### #1 T1 idempotency test 调 migration module

**文件**：`tests/migrations/worker-pg-credentials.test.ts`

当前 idempotency test（L47-57）用硬编码 SQL ALTER 验证可重入。改为：`import { up } from "../../../src/store/migrations/038_worker_pg_credentials.ts"`，调 `await up(query)` 二次，验证不抛错。

### #2 T1 data_type assertion gap

**文件**：同上

当前测试只查 column 存在（无 data_type 断言）。加严格 `data_type` 断言：
- `pg_database` → text
- `pg_username` → text
- `pg_password_encrypted` → text

### #3 T2 pullFile/pushFile coverage

**Wontfix（继续 defer）**。Plan 2.2 已覆盖 `pullFile`（backup executor 测试）；`pushFile` 等到 Plan 2.3 备份恢复时一并覆盖。

### #4 generatePgCredentials async-without-await

**文件**：`src/domain/worker-pg-credentials.ts:20`

```typescript
// 当前：
export async function generatePgCredentials(): Promise<PgCredentials> {
  const password = randomBytes(32).toString("base64");
  return { database: DEFAULT_DATABASE, username: DEFAULT_USERNAME, password };
}
// 改为（去掉 async，因为无 await）：
export function generatePgCredentials(): PgCredentials {
  const password = randomBytes(32).toString("base64");
  return { database: DEFAULT_DATABASE, username: DEFAULT_USERNAME, password };
}
```

调用点（`ensurePgCredentials` L73）去掉 `await`。

### #5 loadPgCredentials 非空校验

**文件**：同上 L45-62

加：
```typescript
if (!row.pg_database || !row.pg_username) {
  throw new Error(
    `worker ${workerId} has incomplete pg credentials (database=${row.pg_database}, username=${row.pg_username})`,
  );
}
```

加 1 个 test 覆盖。

### #6 worker-network.ts workerId regex

**文件**：`src/domain/worker-network.ts`

`ensureWorkerNetwork(workerId, ...)` 函数入口加：
```typescript
if (!/^[a-zA-Z0-9_-]+$/.test(workerId)) {
  throw new Error(`invalid workerId: ${workerId}`);
}
```

加 1 个 test。

### #7 ensureWorkerNetwork error path test

**文件**：`tests/domain/worker-network.test.ts`（已存在）

加测试：mock `ssh.exec("docker network create")` 返回 exitCode != 0，验证 throw。

### #8 ensurePgContainer orgId regex

**文件**：`src/domain/worker-pg-container.ts:31`

加：
```typescript
if (orgId && !/^[a-zA-Z0-9_-]+$/.test(orgId)) {
  throw new Error(`invalid orgId: ${orgId}`);
}
```

workerId / database / username / password 已校验（L38-50）。加 1 个 test。

## Section 5: 风险、依赖、执行策略

### 风险

| 风险 | 等级 | 缓解 |
|------|------|------|
| #11 切换后 `POST /deploy` 在生产 fail | 高 | e2e 手动验证（部署一个 test worker 全流程） |
| #10 stopWorker 迁移到 SshExecutor 引入回归 | 中 | 每个 worker-action 函数（stop/restart/rollback）hermetic 测试覆盖；命令字符串保持原样 |
| #9 migrateWorker 从 docker inspect 读端口 fail（旧容器已删） | 低 | fallback 到 21000；migrate 脚本本身 idempotent + 可重试 |
| #10 与 Plan 2.2 backup executor 集成 | 低 | backup executor 已接受 pre-connected SshExecutor，#10 改的是上游 SSH 获取，下游契约不变 |

### 依赖与执行顺序

```
#10 helper ─┐
            ├─→ #11 switch (POST /deploy 用 deployWorkerStack，stack 内部用 helper)
#9 port ────┘

#1-#8 小清理：完全独立，任何时候都能做
```

### 分批策略（一个 spec，一个 plan，分批 commit）

- **Task 1-8**：Batch A 小清理（每个独立 commit）
- **Task 9**：#9 端口（独立 commit）
- **Task 10**：#10 SSH helper（新文件 + 测试，单独 commit）
- **Task 11**：#10 站点迁移（5+ 站点，按合理粒度拆 2-3 个 commit）
- **Task 12**：#11 deployWorkerStack 切换（routes/workers.ts POST /deploy，单独 commit）
- **Final review** + e2e 验证

## 验收标准

1. 全套测试 pass（基线 169 pass / 1 skip / 8 pre-existing fail）
2. `bunx tsc --noEmit` clean
3. 手动 e2e：`POST /api/v1/workers/deploy` 创建一个 test worker，验证：
   - workers 行写入（含 host_port）
   - host 上 `da-net-<id>` 网络创建
   - host 上 `da-pg-<id>` PG 容器拉起 + healthy
   - host 上 `da-app-<id>` 应用容器拉起 + `/api/health` 200
   - workers.da_url 端口与 host_port 一致
4. `upgradeWorker`、`stopWorker`、`restartWorker` 不引入回归（A-mode worker 仍能正常操作）
5. `migrateWorker` 脚本对现有 A-mode worker 仍可迁移

## 文件清单

| 文件 | 操作 |
|------|------|
| `src/domain/worker-ssh.ts` | 新建 |
| `tests/domain/worker-ssh.test.ts` | 新建 |
| `src/domain/worker-deployment.ts` | 修改（5 站点迁移 + #9 端口 + #11 间接） |
| `src/domain/worker-pg-credentials.ts` | 修改（#4 + #5） |
| `src/domain/worker-network.ts` | 修改（#6） |
| `src/domain/worker-pg-container.ts` | 修改（#8） |
| `src/server/routes/workers.ts` | 修改（#11 + #9 3.2/3.3） |
| `scripts/migrate-workers-to-b.ts` | 修改（#9 3.4 + #10 站点 5） |
| `tests/migrations/workers-extend.test.ts` | 修改（#1 + #2） |
| `tests/domain/worker-pg-credentials.test.ts` | 修改（#5） |
| `tests/domain/worker-network.test.ts` | 新建或修改（#6 + #7） |
| `tests/domain/worker-pg-container.test.ts` | 修改（#8） |

## 关键设计决策

1. **保守切换 #11**：只切 `POST /deploy`，保留 `upgradeWorker` 现有行为。A-mode worker 升级时不强制转 B-mode（避免数据迁移风险）。新部署默认 B-mode。
2. **宽提取 #10**：提取 `resolveSshCredentials` + `connectSshForWorker`，顺手迁移 `stopWorker`/`restart`/`rollback` 从老 `connectSsh` + `ssh2.Client` 到新 `SshExecutor`。统一所有 SSH 路径。
3. **#9 内部读**：`deployWorkerStack` 内部读 `workers.host_port`，不要求 caller 传。简化调用方。
4. **一个 spec 一个 plan 分批 commit**：所有变更属于"Plan 2.1 follow-ups"主题，但耦合度低，按 task 边界 commit 控制粒度。
5. **#3 wontfix**：pushFile 等到 Plan 2.3 备份恢复时一并覆盖，避免过早优化。
