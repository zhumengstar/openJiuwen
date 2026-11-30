# Hub P1 基础设施实施计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 让 Hub 能注册/管理任意 IP 的物理机、定时探测健康、为本机自动建一条 loopback 记录，并实现 GPU 三态分类算法。

**Architecture:** 在现有 `SshExecutor` 抽象上新增 `LocalSpawnExecutor` 实现（loopback 用），扩展 `connectSshForWorker` 加入 loopback 分支。后台 `ProbeAgent` 用 `setInterval` 模式（与 `backup-cleanup` 一致）扫描所有 `active` 主机，写入 `host_gpu_status` + `host_probe_snapshots` 表。`HostServerForm` 补 SSH key `<textarea>`，后端 `HostServerRepo` 已有 `encryptString` 调用，前端只需传明文 PEM。

**Tech Stack:** Hono + bun:test + ssh2 + child_process.spawn + AES-256-GCM（已有）

## Global Constraints

- 测试框架：`bun:test`（**不是** vitest/jest），import 自 `"bun:test"`：`import { describe, test, expect } from "bun:test";`
- mock 模式：DI（依赖注入），**不** 用 `vi.mock`/`jest.mock`。函数接受 `deps` 参数，测试传 mock，生产用 `??` 兜底
- TypeScript 严格模式，所有新文件 `import` 用 `.js` 扩展名（编译目标 ESM）
- env 读取：`process.env.X ?? "default"`（保持与现有代码一致，注意短路顺序）
- Migration 文件命名：`src/store/migrations/0NN_name.ts`，必须导出 `export async function up(): Promise<void>`
- 加密：`encryptString(plaintext)` 返回 base64，已定义在 `src/core/crypto.ts`
- 所有 commit 信息英文 + Co-Authored-By trailer
- Spec 出处：`docs/superpowers/specs/2026-08-12-hub-multi-server-management-design.md` §6.1

---

## File Structure

| 文件 | 职责 | 新建/修改 |
|---|---|---|
| `src/store/migrations/042_host_gpu_status.ts` | 创建 `host_gpu_status` 表 | 新建 |
| `src/store/migrations/043_host_probe_snapshots.ts` | 创建 `host_probe_snapshots` 表 | 新建 |
| `src/domain/local-spawn-executor.ts` | 本地 spawn 实现 `SshExecutor` 接口 | 新建 |
| `src/services/host-probe.ts` | ProbeAgent + GPU 三态分类算法 | 新建 |
| `src/services/loopback-register.ts` | Hub 启动时自注册 loopback host_server | 新建 |
| `src/domain/ssh-executor.ts` | 扩展导出（不变接口本身） | 修改 |
| `src/domain/worker-ssh.ts` | `connectSshForWorker` 加 loopback 分支 | 修改 |
| `src/main.ts` | 启动后注册 loopback + ProbeAgent | 修改 |
| `src/core/config.ts` | 加 `probe: { intervalSec, timeoutMs, cmdTimeoutMs }` 配置 | 修改 |
| `src/domain/local-docker-executor.ts` | 整文件删除 | 删除 |
| `frontend/src/pages/HostServerForm.tsx` | 补 SSH key textarea 字段 | 修改 |
| `frontend/src/api/client.ts` | `CreateHostServerInput` 加 `ssh_private_key_pem`（前端到后端传明文） | 修改 |
| `src/server/routes/host-servers.ts` | POST/PATCH 路由接受 `ssh_private_key_pem` 并转写为 `ssh_key_encrypted` | 修改 |
| `tests/domain/local-spawn-executor.test.ts` | 单测 | 新建 |
| `tests/domain/classify-gpu.test.ts` | GPU 三态分类算法单测 | 新建 |
| `tests/services/host-probe.test.ts` | ProbeAgent 集成测试 | 新建 |
| `tests/services/loopback-register.test.ts` | loopback 自注册单测 | 新建 |
| `tests/migrations/042_host_gpu_status.test.ts` | migration 测试 | 新建 |
| `tests/migrations/043_host_probe_snapshots.test.ts` | migration 测试 | 新建 |
| `tests/routes/host-servers-ssh-key.test.ts` | SSH key 加密写入 + GET 不返回明文 | 新建 |

---

## Task 1: Migration 042 — host_gpu_status 表

**Files:**
- Create: `src/store/migrations/042_host_gpu_status.ts`
- Test: `tests/migrations/042_host_gpu_status.test.ts`

**Interfaces:**
- Produces: 数据库表 `host_gpu_status`，主键 `(host_id, device_id)`，索引 `idx_host_gpu_status_classified ON classified_as`

- [ ] **Step 1: 写失败的 migration 测试**

```typescript
// tests/migrations/042_host_gpu_status.test.ts
import { describe, test, expect } from "bun:test";
import { up } from "../../src/store/migrations/042_host_gpu_status";
import { getPool } from "../../src/store/pg";

describe("migration 042 host_gpu_status", () => {
  test("创建表并支持 UPSERT", async () => {
    await up();
    const pool = getPool();
    // INSERT 一行验证 schema 接受所有字段
    await pool.query(`
      INSERT INTO host_gpu_status (
        host_id, device_id, gpu_uuid, model,
        total_memory_mb, used_memory_mb, classified_as,
        da_worker_id, da_module, processes
      ) VALUES ($1, $2, $3, $4, $5, $6, $7, NULL, NULL, '[]'::jsonb)
    `, ["hs_test1", 0, "GPU-uuid-1", "A100", 40960, 0, "free"]);

    const { rows } = await pool.query(
      "SELECT classified_as FROM host_gpu_status WHERE host_id=$1 AND device_id=$2",
      ["hs_test1", 0],
    );
    expect(rows[0].classified_as).toBe("free");

    // CHECK 约束验证：非法 classified_as 应该报错
    await expect(
      pool.query("INSERT INTO host_gpu_status (host_id, device_id, classified_as) VALUES ($1, $2, $3)",
        ["hs_test1", 1, "invalid"]),
    ).rejects.toThrow();
  });
});
```

- [ ] **Step 2: 跑测试验证失败**

Run: `bun test tests/migrations/042_host_gpu_status.test.ts`
Expected: FAIL with `relation "host_gpu_status" does not exist`

- [ ] **Step 3: 写 migration**

```typescript
// src/store/migrations/042_host_gpu_status.ts
import { getPool } from "../pg";

export async function up(): Promise<void> {
  const pool = getPool();
  await pool.query(`
    CREATE TABLE IF NOT EXISTS host_gpu_status (
      host_id           TEXT NOT NULL REFERENCES host_servers(id) ON DELETE CASCADE,
      device_id         INT NOT NULL,
      gpu_uuid          TEXT,
      model             TEXT,
      total_memory_mb   INT,
      used_memory_mb    INT,
      classified_as     TEXT NOT NULL CHECK (classified_as IN ('free','da','external')),
      da_worker_id      TEXT REFERENCES workers(id) ON DELETE SET NULL,
      da_module         TEXT,
      processes         JSONB NOT NULL DEFAULT '[]'::jsonb,
      last_seen         TIMESTAMPTZ NOT NULL DEFAULT now(),
      PRIMARY KEY (host_id, device_id)
    );
    CREATE INDEX IF NOT EXISTS idx_host_gpu_status_classified ON host_gpu_status(classified_as);
  `);
}
```

- [ ] **Step 4: 跑测试验证通过**

Run: `bun test tests/migrations/042_host_gpu_status.test.ts`
Expected: PASS

- [ ] **Step 5: Commit**

```bash
git add src/store/migrations/042_host_gpu_status.ts tests/migrations/042_host_gpu_status.test.ts
git commit -m "$(cat <<'EOF'
feat(migration): 042 host_gpu_status table for GPU 三态分类

为 ProbeAgent 写入 GPU 卡级状态分类（free/da/external）提供存储。
主键 (host_id, device_id) 一行一张卡，含 da_worker_id 关联。

Co-Authored-By: Claude Opus 4.6 <noreply@anthropic.com>
EOF
)"
```

---

## Task 2: Migration 043 — host_probe_snapshots 表

**Files:**
- Create: `src/store/migrations/043_host_probe_snapshots.ts`
- Test: `tests/migrations/043_host_probe_snapshots.test.ts`

**Interfaces:**
- Produces: 表 `host_probe_snapshots`，BIGSERIAL 主键，索引 `(host_id, probed_at DESC)`

- [ ] **Step 1: 写失败的测试**

```typescript
// tests/migrations/043_host_probe_snapshots.test.ts
import { describe, test, expect } from "bun:test";
import { up } from "../../src/store/migrations/043_host_probe_snapshots";
import { getPool } from "../../src/store/pg";

describe("migration 043 host_probe_snapshots", () => {
  test("创建表并接受 payload JSONB", async () => {
    await up();
    const pool = getPool();
    const { rows } = await pool.query(`
      INSERT INTO host_probe_snapshots (host_id, ok, payload, cpu_cores, mem_total_mb, mem_used_mb, disk_total_gb, disk_used_gb)
      VALUES ($1, $2, $3::jsonb, $4, $5, $6, $7, $8) RETURNING id
    `, ["hs_test1", true, JSON.stringify({ gpus: 4 }), 64, 256000, 10240, 2000, 800]);
    expect(rows[0].id).toBeGreaterThan(0);
  });
});
```

- [ ] **Step 2: 跑测试验证失败**

Run: `bun test tests/migrations/043_host_probe_snapshots.test.ts`
Expected: FAIL `relation "host_probe_snapshots" does not exist`

- [ ] **Step 3: 写 migration**

```typescript
// src/store/migrations/043_host_probe_snapshots.ts
import { getPool } from "../pg";

export async function up(): Promise<void> {
  const pool = getPool();
  await pool.query(`
    CREATE TABLE IF NOT EXISTS host_probe_snapshots (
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
    CREATE INDEX IF NOT EXISTS idx_host_probe_snapshots_host_time
      ON host_probe_snapshots(host_id, probed_at DESC);
  `);
}
```

- [ ] **Step 4: 跑测试验证通过**

Run: `bun test tests/migrations/043_host_probe_snapshots.test.ts`
Expected: PASS

- [ ] **Step 5: Commit**

```bash
git add src/store/migrations/043_host_probe_snapshots.ts tests/migrations/043_host_probe_snapshots.test.ts
git commit -m "$(cat <<'EOF'
feat(migration): 043 host_probe_snapshots for CPU/MEM/disk metrics

ProbeAgent 每次扫描存一行，便于 P4 Dashboard 查询历史趋势。

Co-Authored-By: Claude Opus 4.6 <noreply@anthropic.com>
EOF
)"
```

---

## Task 3: LocalSpawnExecutor（实现 SshExecutor 接口）

**Files:**
- Create: `src/domain/local-spawn-executor.ts`
- Test: `tests/domain/local-spawn-executor.test.ts`

**Interfaces:**
- Consumes: `SshExecutor` interface, `SshExecResult` type from `./ssh-executor.js`
- Produces: `export class LocalSpawnExecutor implements SshExecutor`，构造无参；方法 `exec(cmd)`、`pullFile(remotePath, localStream)`、`pushFile(localStream, remotePath)`、`close()`

- [ ] **Step 1: 写失败的测试**

```typescript
// tests/domain/local-spawn-executor.test.ts
import { describe, test, expect } from "bun:test";
import { LocalSpawnExecutor } from "../../src/domain/local-spawn-executor";
import type { SshExecutor, SshExecResult } from "../../src/domain/ssh-executor";

describe("LocalSpawnExecutor", () => {
  test("实现 SshExecutor 接口", () => {
    const e: SshExecutor = new LocalSpawnExecutor();
    expect(typeof e.exec).toBe("function");
    expect(typeof e.pullFile).toBe("function");
    expect(typeof e.pushFile).toBe("function");
    expect(typeof e.close).toBe("function");
  });

  test("exec 返回 stdout/stderr/exitCode", async () => {
    const e = new LocalSpawnExecutor();
    const r: SshExecResult = await e.exec("echo hello");
    expect(r.exitCode).toBe(0);
    expect(r.stdout.trim()).toBe("hello");
    expect(r.stderr).toBe("");
  });

  test("exec 捕获非零退出码 + stderr", async () => {
    const e = new LocalSpawnExecutor();
    const r = await e.exec("echo err >&2; exit 7");
    expect(r.exitCode).toBe(7);
    expect(r.stderr.trim()).toBe("err");
  });

  test("exec 尊重 timeoutMs（默认 30000）", async () => {
    const e = new LocalSpawnExecutor();
    // 自定义 opts：在 exec 内部支持 { timeoutMs }
    await expect(e.exec("sleep 5", { timeoutMs: 100 } as any)).rejects.toThrow();
  });

  test("pullFile 写入本地 stream", async () => {
    const e = new LocalSpawnExecutor();
    // 写一个 tmp 文件，然后读出来
    const tmpPath = `/tmp/lse-test-${Date.now()}.txt`;
    await Bun.write(tmpPath, "hello-from-file");
    const { Writable } = await import("stream");
    const chunks: Buffer[] = [];
    const sink = new Writable({
      write(chunk: Buffer, _enc: string, cb: () => void) { chunks.push(chunk); cb(); },
    });
    await e.pullFile(tmpPath, sink);
    expect(Buffer.concat(chunks).toString()).toBe("hello-from-file");
    const fs = await import("fs/promises");
    await fs.unlink(tmpPath);
  });

  test("pushFile 从 stream 写入本地文件", async () => {
    const e = new LocalSpawnExecutor();
    const tmpPath = `/tmp/lse-push-${Date.now()}.txt`;
    const { Readable } = await import("stream");
    const src = Readable.from(Buffer.from("pushed-content"));
    await e.pushFile(src, tmpPath);
    const content = await Bun.file(tmpPath).text();
    expect(content).toBe("pushed-content");
    const fs = await import("fs/promises");
    await fs.unlink(tmpPath);
  });

  test("close 是 no-op，不抛错", () => {
    const e = new LocalSpawnExecutor();
    expect(() => e.close()).not.toThrow();
  });
});
```

**注意：** 测试用 `e.exec(cmd, { timeoutMs })` 形式，但 `SshExecutor.exec(cmd)` 签名只接受一个参数。需要在 `LocalSpawnExecutor.exec` 内部多接受一个 `opts?` 参数（TypeScript 允许实现签名比接口签名更宽）。

- [ ] **Step 2: 跑测试验证失败**

Run: `bun test tests/domain/local-spawn-executor.test.ts`
Expected: FAIL `Cannot find module '../../src/domain/local-spawn-executor'`

- [ ] **Step 3: 写 LocalSpawnExecutor**

```typescript
// src/domain/local-spawn-executor.ts
import { spawn } from "child_process";
import { createReadStream, createWriteStream } from "fs";
import { Readable, Writable } from "stream";
import type { SshExecutor, SshExecResult } from "./ssh-executor.js";

export interface ExecOpts {
  timeoutMs?: number;
}

/**
 * 在 Hub 本机直接 spawn 命令的 SshExecutor 实现。
 * 用于 loopback host_server（hostname='hub-local'），避免 Hub SSH 到自己。
 *
 * 注意：与已删除的 LocalDockerExecutor 不同，本类不耦合 docker，
 * 是通用的本地命令执行器。
 */
export class LocalSpawnExecutor implements SshExecutor {
  async exec(cmd: string, opts?: ExecOpts): Promise<SshExecResult> {
    return new Promise((resolve, reject) => {
      const child = spawn("bash", ["-c", cmd], {
        timeout: opts?.timeoutMs ?? 30_000,
      });
      let stdout = "";
      let stderr = "";
      child.stdout.on("data", (b: Buffer) => { stdout += b.toString(); });
      child.stderr.on("data", (b: Buffer) => { stderr += b.toString(); });
      child.on("error", reject);
      child.on("close", (code: number | null) => {
        resolve({ stdout, stderr, exitCode: typeof code === "number" ? code : -1 });
      });
    });
  }

  async pullFile(remotePath: string, localStream: Writable): Promise<void> {
    return new Promise((resolve, reject) => {
      const rs = createReadStream(remotePath);
      rs.on("error", reject);
      localStream.on("error", reject);
      localStream.on("finish", resolve);
      rs.pipe(localStream);
    });
  }

  async pushFile(localStream: Readable, remotePath: string): Promise<void> {
    return new Promise((resolve, reject) => {
      const ws = createWriteStream(remotePath);
      ws.on("error", reject);
      ws.on("close", resolve);
      localStream.on("error", reject).pipe(ws);
    });
  }

  close(): void {
    // no-op — 没有持久连接
  }
}
```

- [ ] **Step 4: 跑测试验证通过**

Run: `bun test tests/domain/local-spawn-executor.test.ts`
Expected: PASS（所有 7 个测试）

- [ ] **Step 5: Commit**

```bash
git add src/domain/local-spawn-executor.ts tests/domain/local-spawn-executor.test.ts
git commit -m "$(cat <<'EOF'
feat(domain): LocalSpawnExecutor — loopback host 用本地 spawn

实现 SshExecutor 接口的本地版本。Hub 本机的 host_server 用此 executor
避免 SSH 到自己。exec/pullFile/pushFile 完整实现，支持 timeoutMs。

替换死代码 LocalDockerExecutor（不耦合 docker，更通用）。

Co-Authored-By: Claude Opus 4.6 <noreply@anthropic.com>
EOF
)"
```

---

## Task 4: connectSshForWorker 加 loopback 分支

**Files:**
- Modify: `src/domain/worker-ssh.ts`
- Test: `tests/domain/worker-ssh.test.ts`（扩展已有文件）

**Interfaces:**
- Consumes: `LocalSpawnExecutor` from `./local-spawn-executor.js`, `resolveSshCredentials` from current file
- Produces: `connectSshForWorker` 在 `host.labels.loopback === true` 时返回 `LocalSpawnExecutor` 实例

- [ ] **Step 1: 写失败的测试（追加到已有 worker-ssh.test.ts）**

```typescript
// tests/domain/worker-ssh.test.ts 追加
import { LocalSpawnExecutor } from "../../src/domain/local-spawn-executor";

describe("connectSshForWorker loopback 分支", () => {
  test("host_server.labels.loopback=true 时返回 LocalSpawnExecutor", async () => {
    const mockQuery = async (text: string, params?: unknown[]) => {
      if (text.includes("FROM workers")) {
        return { rows: [{
          ssh_target_host: null, ssh_target_port: null,
          ssh_user: null, ssh_key_encrypted: null, host_id: "hs_loopback",
        }] };
      }
      if (text.includes("FROM host_servers")) {
        return { rows: [{
          ssh_target_host: "127.0.0.1", ssh_target_port: 22, ssh_user: "root",
          ssh_key_encrypted: null, labels: { loopback: true },
        }] };
      }
      return { rows: [] };
    };

    const { ssh, ownsSsh } = await connectSshForWorker("w1", {}, {
      query: mockQuery as any,
    });
    expect(ssh).toBeInstanceOf(LocalSpawnExecutor);
    expect(ownsSsh).toBe(true);
  });

  test("loopback=false 时仍走 connectRealSsh", async () => {
    const mockQuery = async (text: string) => {
      if (text.includes("FROM workers")) {
        return { rows: [{
          ssh_target_host: "10.0.1.5", ssh_target_port: 22,
          ssh_user: "root", ssh_key_encrypted: "enc-key", host_id: "hs_remote",
        }] };
      }
      if (text.includes("FROM host_servers")) {
        return { rows: [{
          ssh_target_host: "10.0.1.5", ssh_target_port: 22, ssh_user: "root",
          ssh_key_encrypted: "enc-key", labels: {},
        }] };
      }
      return { rows: [] };
    };
    const mockDecrypt = async (s: string) => `decrypted(${s})`;
    const sshMock = { exec: async () => ({ stdout: "", stderr: "", exitCode: 0 }) } as any;
    let connectCalled = false;
    const mockConnect = async (opts: any) => {
      connectCalled = true;
      expect(opts.host).toBe("10.0.1.5");
      return sshMock;
    };
    const { ssh } = await connectSshForWorker("w1", {}, {
      query: mockQuery as any,
      decryptSshKey: mockDecrypt,
      connectRealSsh: mockConnect as any,
    });
    expect(connectCalled).toBe(true);
    expect(ssh).toBe(sshMock);
  });
});
```

- [ ] **Step 2: 跑测试验证失败**

Run: `bun test tests/domain/worker-ssh.test.ts`
Expected: FAIL — `connectSshForWorker` 当前对 labels.loopback=true 没有特殊处理，会尝试 `decryptSshKey(null)` 报错

- [ ] **Step 3: 修改 connectSshForWorker 加 loopback 分支**

在 `src/domain/worker-ssh.ts` 顶部加 import，然后修改 `connectSshForWorker` 函数。**关键：要在 `resolveSshCredentials` 调用之前判断 labels.loopback**，因为 loopback 不需要 SSH 凭据。

```typescript
// src/domain/worker-ssh.ts 顶部 imports（追加）
import { LocalSpawnExecutor } from "./local-spawn-executor.js";

// 修改 resolveSshCredentials 的返回类型（增加可选 labels 字段）
// 或者在 connectSshForWorker 内单独查 labels
// 推荐：connectSshForWorker 在 creds 解析前先查一次 host_server.labels

// 修改 connectSshForWorker（替换 134-153 行的实现）
export async function connectSshForWorker(
  workerId: string,
  opts: ResolveSshCredsOpts = {},
  deps: ConnectSshForWorkerDeps = {},
): Promise<ConnectResult> {
  const q = deps.query ?? realQuery;

  // 检查是否 loopback host（在解析 SSH 凭据之前）
  const hsIdRow = await q<{ host_id: string | null; labels: Record<string, unknown> | null }>(
    `SELECT w.host_id, hs.labels
     FROM workers w LEFT JOIN host_servers hs ON w.host_id = hs.id
     WHERE w.id = $1`,
    [workerId],
  );
  const labels = hsIdRow.rows[0]?.labels ?? null;
  const isLoopback = labels?.loopback === true;

  if (isLoopback) {
    return { ssh: new LocalSpawnExecutor(), ownsSsh: true };
  }

  // 非 loopback：走原有 SSH 流程
  const creds = await resolveSshCredentials(workerId, opts, deps);
  const decrypt = deps.decryptSshKey ?? decryptSshKey;
  const connect = deps.connectRealSsh ?? connectRealSsh;
  const privateKey = await decrypt(creds.encryptedKey);
  const ssh = await connect({
    host: creds.host,
    port: creds.port,
    username: creds.user,
    privateKey,
  });
  return { ssh, ownsSsh: true };
}
```

- [ ] **Step 4: 跑全部 worker-ssh 测试验证通过**

Run: `bun test tests/domain/worker-ssh.test.ts`
Expected: PASS（新测试 + 旧测试全过）

- [ ] **Step 5: Commit**

```bash
git add src/domain/worker-ssh.ts tests/domain/worker-ssh.test.ts
git commit -m "$(cat <<'EOF'
feat(worker-ssh): connectSshForWorker 加 loopback 分支

host_server.labels.loopback=true 时跳过 SSH 凭据解析，直接返回
LocalSpawnExecutor 实例。Hub 本机的部署/probe 不再需要自己 SSH 自己。

非 loopback 路径保持不变。

Co-Authored-By: Claude Opus 4.6 <noreply@anthropic.com>
EOF
)"
```

---

## Task 5: Hub 启动时自注册 loopback host_server

**Files:**
- Create: `src/services/loopback-register.ts`
- Modify: `src/main.ts`
- Test: `tests/services/loopback-register.test.ts`

**Interfaces:**
- Consumes: `HostServerRepo` from `../domain/host-server.js`, `HUB_CONFIG` from `../core/config.js`
- Produces: `export async function ensureLoopbackHost(deps?: { repo?: HostServerRepo }): Promise<void>`，幂等

- [ ] **Step 1: 写失败的测试**

```typescript
// tests/services/loopback-register.test.ts
import { describe, test, expect, mock } from "bun:test";
import { ensureLoopbackHost } from "../../src/services/loopback-register";

describe("ensureLoopbackHost", () => {
  test("首次调用 INSERT 一行 hostname='hub-local'", async () => {
    const listCalls: string[] = [];
    const created: any[] = [];
    const mockRepo = {
      async list() { listCalls.push("list"); return []; },
      async create(input: any) { created.push(input); return { id: "hs_loopback_1", ...input }; },
    };
    await ensureLoopbackHost({ repo: mockRepo as any });
    expect(listCalls).toEqual(["list"]);
    expect(created).toHaveLength(1);
    expect(created[0].hostname).toBe("hub-local");
    expect(created[0].ssh_target_host).toBe("127.0.0.1");
    expect(created[0].labels).toEqual({ auto_registered: true, loopback: true });
  });

  test("已存在时幂等跳过（hostname='hub-local' 已存在）", async () => {
    const mockRepo = {
      async list() { return [{ hostname: "hub-local", id: "hs_old" }]; },
      async create() { throw new Error("should not be called"); },
    };
    await ensureLoopbackHost({ repo: mockRepo as any });
    // 不抛错即成功
  });

  test("config 覆盖 SSH 端口与用户", async () => {
    const created: any[] = [];
    const mockRepo = {
      async list() { return []; },
      async create(input: any) { created.push(input); return input; },
    };
    process.env.HUB_LOCAL_SSH_PORT = "2222";
    process.env.HUB_LOCAL_SSH_USER = "hubuser";
    try {
      await ensureLoopbackHost({ repo: mockRepo as any });
      expect(created[0].ssh_target_port).toBe(2222);
      expect(created[0].ssh_user).toBe("hubuser");
    } finally {
      delete process.env.HUB_LOCAL_SSH_PORT;
      delete process.env.HUB_LOCAL_SSH_USER;
    }
  });

  test("create 失败不抛错（避免阻塞 Hub 启动）", async () => {
    const mockRepo = {
      async list() { return []; },
      async create() { throw new Error("DB down"); },
    };
    // 应该 log + 静默返回
    await expect(ensureLoopbackHost({ repo: mockRepo as any })).resolves.toBeUndefined();
  });
});
```

- [ ] **Step 2: 跑测试验证失败**

Run: `bun test tests/services/loopback-register.test.ts`
Expected: FAIL `Cannot find module '../../src/services/loopback-register'`

- [ ] **Step 3: 写 ensureLoopbackHost**

```typescript
// src/services/loopback-register.ts
import { HostServerRepo } from "../domain/host-server.js";
import { getPool } from "../store/pg.js";

export interface LoopbackDeps {
  repo?: HostServerRepo;
}

const LOOPBACK_HOSTNAME = "hub-local";

export async function ensureLoopbackHost(deps: LoopbackDeps = {}): Promise<void> {
  const repo = deps.repo ?? new HostServerRepo(() => getPool());

  try {
    const existing = await repo.list();
    if (existing.some((h) => h.hostname === LOOPBACK_HOSTNAME)) {
      return; // 幂等
    }

    await repo.create({
      hostname: LOOPBACK_HOSTNAME,
      ssh_target_host: "127.0.0.1",
      ssh_target_port: parseInt(process.env.HUB_LOCAL_SSH_PORT ?? "22", 10),
      ssh_user: process.env.HUB_LOCAL_SSH_USER ?? "root",
      // ssh_key_encrypted 留空 — loopback 不走 SSH
      labels: { auto_registered: true, loopback: true },
      notes: "Hub 本机自动注册，部署/probe 走 LocalSpawnExecutor",
      status: "active",
    } as any);

    console.log(`[loopback] auto-registered host_server '${LOOPBACK_HOSTNAME}'`);
  } catch (err) {
    // 不阻塞 Hub 启动
    console.error("[loopback] failed to auto-register:", err);
  }
}
```

- [ ] **Step 4: 跑测试验证通过**

Run: `bun test tests/services/loopback-register.test.ts`
Expected: PASS（4 个测试）

- [ ] **Step 5: 集成到 main.ts**

在 `src/main.ts` 的 `console.log(\`[Hub] Server running...\`)` 之后、backup cleanup 注册之前，加：

```typescript
// src/main.ts（在 server 启动日志之后）
console.log(`[Hub] Server running on http://localhost:${port}`);

// ─── Loopback host auto-register (P1) ────────────────────────────
const { ensureLoopbackHost } = await import("./services/loopback-register.js");
await ensureLoopbackHost();

// ─── Backup cleanup cron (Spec §7) ────────────────────────────────
// ... (现有代码)
```

- [ ] **Step 6: Commit**

```bash
git add src/services/loopback-register.ts src/main.ts tests/services/loopback-register.test.ts
git commit -m "$(cat <<'EOF'
feat(main): Hub 启动时自注册 loopback host_server

ensureLoopbackHost() 幂等，检查 hostname='hub-local' 是否存在，
不存在则 INSERT。labels={"loopback": true} 触发 LocalSpawnExecutor 路径。

失败时 log + 静默继续，不阻塞 Hub 启动。

支持 HUB_LOCAL_SSH_PORT / HUB_LOCAL_SSH_USER env 覆盖。

Co-Authored-By: Claude Opus 4.6 <noreply@anthropic.com>
EOF
)"
```

---

## Task 6: HostServerForm 补 SSH key 字段

**Files:**
- Modify: `frontend/src/pages/HostServerForm.tsx`
- Modify: `frontend/src/api/client.ts`（type 定义）
- Modify: `src/server/routes/host-servers.ts`（接受 `ssh_private_key_pem`）
- Test: `tests/routes/host-servers-ssh-key.test.ts`

**Interfaces:**
- Consumes: 现有 `HostServerRepo.create/update`（已调 `encryptString`）
- Produces: 后端 POST/PATCH body 接受 `ssh_private_key_pem` 字段；route 内部转写为 `ssh_key_encrypted`

- [ ] **Step 1: 写失败的集成测试**

```typescript
// tests/routes/host-servers-ssh-key.test.ts
import { describe, test, expect, beforeAll } from "bun:test";
import { createHubTestApp } from "../helpers/test-app";
import type { Server } from "bun";

describe("POST /host-servers with ssh_private_key_pem", () => {
  let app: { fetch: (r: Request) => Promise<Response> };

  beforeAll(async () => {
    app = await createHubTestApp();
  });

  test("ssh_private_key_pem 在 POST 时被加密存储", async () => {
    const pem = "-----BEGIN OPENSSH PRIVATE KEY-----\nfake-key-for-test\n-----END OPENSSH PRIVATE KEY-----\n";
    const r = await app.fetch(new Request("http://test/api/v1/host-servers", {
      method: "POST",
      headers: { "Content-Type": "application/json", Authorization: "Bearer test-admin-jwt" },
      body: JSON.stringify({
        hostname: `hs-ssh-test-${Date.now()}`,
        ssh_target_host: "10.0.99.99",
        ssh_private_key_pem: pem,
      }),
    }));
    expect(r.status).toBe(201);
    const body = await r.json();
    expect(body.id).toBeDefined();

    // 验证响应不返回明文 PEM
    expect(JSON.stringify(body)).not.toContain("BEGIN OPENSSH");

    // 验证响应不返回 ssh_key_encrypted 内容（应为 undefined 或 null）
    expect(body.ssh_key_encrypted).toBeUndefined();

    // 验证 DB 中有加密后的 ssh_key_encrypted
    const { getPool } = await import("../../src/store/pg");
    const { rows } = await getPool().query(
      "SELECT ssh_key_encrypted FROM host_servers WHERE id=$1",
      [body.id],
    );
    expect(rows[0].ssh_key_encrypted).toBeTruthy();
    expect(rows[0].ssh_key_encrypted).not.toContain("BEGIN OPENSSH");
  });

  test("GET 响应不含明文 PEM", async () => {
    const r = await app.fetch(new Request("http://test/api/v1/host-servers", {
      headers: { Authorization: "Bearer test-admin-jwt" },
    }));
    const body = await r.json();
    expect(JSON.stringify(body)).not.toContain("BEGIN OPENSSH");
  });
});
```

**注意：** 测试需要正确的 admin JWT。检查 `tests/helpers/test-app.ts` 看是否有现成的 admin JWT helper。

- [ ] **Step 2: 跑测试验证失败**

Run: `bun test tests/routes/host-servers-ssh-key.test.ts`
Expected: FAIL — POST 路由当前不接受 `ssh_private_key_pem`，schema 严格校验会拒绝未知 key

- [ ] **Step 3: 修改后端路由**

```typescript
// src/server/routes/host-servers.ts

// 修改 patchHostServerSchema（行 24-44），加 ssh_private_key_pem：
const patchHostServerSchema = z.object({
  hostname: z.string().min(1).optional(),
  ssh_target_host: z.string().min(1).optional(),
  ssh_target_port: z.number().int().min(1).max(65535).optional(),
  ssh_user: z.string().min(1).optional(),
  ssh_private_key_pem: z.string().optional(),  // ← 新增（明文 PEM，路由内部转写）
  ssh_key_encrypted: z.string().optional(),     // 保留向后兼容
  // ... 其余字段
}).strict();

// 修改 POST 路由（行 51-63），把 ssh_private_key_pem 翻译成 ssh_key_encrypted：
router.post("/", async (c) => {
  const body = await c.req.json();
  if (!body.hostname || !body.ssh_target_host) {
    return c.json({ error: "hostname and ssh_target_host required" }, 400);
  }
  try {
    const input = { ...body };
    if (input.ssh_private_key_pem) {
      input.ssh_key_encrypted = input.ssh_private_key_pem;
      delete input.ssh_private_key_pem;
    }
    const hs = await repo.create(input);
    // 响应不含 ssh_key_encrypted
    const { ssh_key_encrypted: _omit, ...safe } = hs;
    return c.json(safe, 201);
  } catch (e) {
    if (String(e).includes("unique")) return c.json({ error: "hostname exists" }, 409);
    throw e;
  }
});

// 修改 PATCH 路由（行 77-90），同样翻译：
router.patch("/:id", async (c) => {
  const parseResult = patchHostServerSchema.safeParse(
    await c.req.json().catch(() => ({})),
  );
  if (!parseResult.success) {
    return c.json({ error: "validation failed", issues: parseResult.error.issues }, 400);
  }
  let patch = { ...parseResult.data };
  if (patch.ssh_private_key_pem) {
    patch.ssh_key_encrypted = patch.ssh_private_key_pem;
    delete patch.ssh_private_key_pem;
  }
  const hs = await repo.update(c.req.param("id"), patch as any);
  if (!hs) return c.json({ error: "not found" }, 404);
  const { ssh_key_encrypted: _omit, ...safe } = hs;
  return c.json(safe);
});

// 修改 GET / 和 GET /:id（行 65-75），响应剥离 ssh_key_encrypted：
// 在 repo 返回后统一剥离
```

- [ ] **Step 4: 修改前端 client type + HostServerForm**

```typescript
// frontend/src/api/client.ts
// 找到 CreateHostServerInput 定义，加：
export interface CreateHostServerInput {
  // ... 已有字段
  ssh_private_key_pem?: string;  // ← 新增
}
```

```tsx
// frontend/src/pages/HostServerForm.tsx

// 1. 在 FormState interface 加：
//   ssh_private_key_pem: string;

// 2. 在 form 初始 state 加：
//   ssh_private_key_pem: "",

// 3. 替换 418-420 行的注释为真实字段：
// （删除 "{/* SSH key 字段暂未实现 ... */}" 注释，加：）
<div style={{ gridColumn: "1 / -1", marginTop: "var(--space-4)" }}>
  <label style={labelStyle}>SSH 私钥（PEM 格式）</label>
  <textarea
    value={form.ssh_private_key_pem}
    onChange={(e) => handleChange("ssh_private_key_pem", e.target.value)}
    style={{ ...textareaStyle, fontFamily: "monospace", fontSize: 12 }}
    placeholder={"-----BEGIN OPENSSH PRIVATE KEY-----\n...\n-----END OPENSSH PRIVATE KEY-----"}
    rows={8}
    disabled={isEdit}  // 编辑模式下不允许修改 SSH key（防止误删）
  />
  <small style={{ color: "var(--text-muted)", marginTop: "var(--space-2)" }}>
    Hub 用 AES-256-GCM 加密存储，不保留明文。{isEdit && " 编辑模式下不允许修改，需要更新请重新注册主机。"}
  </small>
</div>

// 4. 在 buildInput 函数内追加：
//   if (f.ssh_private_key_pem.trim()) input.ssh_private_key_pem = f.ssh_private_key_pem.trim();
```

- [ ] **Step 5: 跑集成测试验证通过**

Run: `bun test tests/routes/host-servers-ssh-key.test.ts`
Expected: PASS

- [ ] **Step 6: 跑前端类型检查**

Run: `cd frontend && bun run build` (vite + tsc)
Expected: 无 TypeScript 错误

- [ ] **Step 7: Commit**

```bash
git add src/server/routes/host-servers.ts frontend/src/pages/HostServerForm.tsx frontend/src/api/client.ts tests/routes/host-servers-ssh-key.test.ts
git commit -m "$(cat <<'EOF'
feat(host-servers): 补 SSH key 字段 + 响应剥离明文

前端 HostServerForm 加 SSH 私钥 textarea（创建时必填，编辑禁用）。
后端 POST/PATCH 接受 ssh_private_key_pem，内部转写为 ssh_key_encrypted
由 HostServerRepo 已有的 encryptString 调用加密。

GET 响应统一剥离 ssh_key_encrypted 字段，仅在后端保留密文。

Co-Authored-By: Claude Opus 4.6 <noreply@anthropic.com>
EOF
)"
```

---

## Task 7: GPU 三态分类算法（纯函数）

**Files:**
- Create: `src/services/classify-gpu.ts`
- Test: `tests/domain/classify-gpu.test.ts`

**Interfaces:**
- Produces: `export function classifyGpuDevices(input: ClassifyInput): ClassifyOutput`

```typescript
export interface GpuComputeApp {
  pid: number;
  gpu_uuid: string;
  used_memory_mb: number;
}

export interface DockerContainer {
  container_id: string;
  pid: number;
  worker_id: string | null;  // 从 label da-worker-id 取
  device_ids: number[];       // 从 HostConfig.DeviceRequests 解析
}

export interface GpuInfo {
  index: number;
  uuid: string;
  name: string;
  total_memory_mb: number;
  used_memory_mb: number;
}

export interface ClassifyInput {
  gpus: GpuInfo[];
  compute_apps: GpuComputeApp[];
  da_containers: DockerContainer[];
}

export interface ClassifiedDevice {
  device_id: number;
  gpu_uuid: string;
  model: string;
  total_memory_mb: number;
  used_memory_mb: number;
  classified_as: "free" | "da" | "external";
  da_worker_id: string | null;
  da_module: string | null;
  processes: Array<{ pid: number; cmd: string; mem_mb: number }>;
}

export interface ClassifyOutput {
  devices: ClassifiedDevice[];
}
```

- [ ] **Step 1: 写失败的测试（用 fixture）**

```typescript
// tests/domain/classify-gpu.test.ts
import { describe, test, expect } from "bun:test";
import { classifyGpuDevices } from "../../src/services/classify-gpu";
import type { ClassifyInput } from "../../src/services/classify-gpu";

describe("classifyGpuDevices", () => {
  test("空 GPU + 空 compute_apps → 空数组", () => {
    const out = classifyGpuDevices({ gpus: [], compute_apps: [], da_containers: [] });
    expect(out.devices).toEqual([]);
  });

  test("GPU 上无任何进程 → free", () => {
    const input: ClassifyInput = {
      gpus: [
        { index: 0, uuid: "GPU-aa", name: "A100", total_memory_mb: 40960, used_memory_mb: 0 },
      ],
      compute_apps: [],
      da_containers: [],
    };
    const out = classifyGpuDevices(input);
    expect(out.devices[0].classified_as).toBe("free");
    expect(out.devices[0].da_worker_id).toBeNull();
  });

  test("GPU 上进程属于 DA 容器 → da", () => {
    const input: ClassifyInput = {
      gpus: [
        { index: 0, uuid: "GPU-aa", name: "A100", total_memory_mb: 40960, used_memory_mb: 2048 },
      ],
      compute_apps: [
        { pid: 12345, gpu_uuid: "GPU-aa", used_memory_mb: 2048 },
      ],
      da_containers: [
        { container_id: "abc", pid: 12345, worker_id: "wkr_1", device_ids: [0] },
      ],
    };
    const out = classifyGpuDevices(input);
    expect(out.devices[0].classified_as).toBe("da");
    expect(out.devices[0].da_worker_id).toBe("wkr_1");
    expect(out.devices[0].processes).toHaveLength(1);
    expect(out.devices[0].processes[0].pid).toBe(12345);
  });

  test("GPU 上进程不属于任何 DA 容器 → external", () => {
    const input: ClassifyInput = {
      gpus: [
        { index: 0, uuid: "GPU-aa", name: "A100", total_memory_mb: 40960, used_memory_mb: 36000 },
      ],
      compute_apps: [
        { pid: 99999, gpu_uuid: "GPU-aa", used_memory_mb: 36000 },
      ],
      da_containers: [],
    };
    const out = classifyGpuDevices(input);
    expect(out.devices[0].classified_as).toBe("external");
    expect(out.devices[0].da_worker_id).toBeNull();
    expect(out.devices[0].processes[0].pid).toBe(99999);
  });

  test("同卡多 DA 模块（单卡复用）→ da + 主 worker_id 取第一个匹配", () => {
    const input: ClassifyInput = {
      gpus: [
        { index: 0, uuid: "GPU-aa", name: "A100", total_memory_mb: 40960, used_memory_mb: 6144 },
      ],
      compute_apps: [
        { pid: 100, gpu_uuid: "GPU-aa", used_memory_mb: 2048 },
        { pid: 200, gpu_uuid: "GPU-aa", used_memory_mb: 4096 },
      ],
      da_containers: [
        { container_id: "c1", pid: 100, worker_id: "wkr_A", device_ids: [0] },
        { container_id: "c2", pid: 200, worker_id: "wkr_B", device_ids: [0] },
      ],
    };
    const out = classifyGpuDevices(input);
    expect(out.devices[0].classified_as).toBe("da");
    expect(out.devices[0].da_worker_id).toBe("wkr_A");  // 第一个匹配
    expect(out.devices[0].processes).toHaveLength(2);
  });

  test("混合：device 0 free / device 1 da / device 2 external", () => {
    const input: ClassifyInput = {
      gpus: [
        { index: 0, uuid: "GPU-0", name: "A100", total_memory_mb: 40960, used_memory_mb: 0 },
        { index: 1, uuid: "GPU-1", name: "A100", total_memory_mb: 40960, used_memory_mb: 2048 },
        { index: 2, uuid: "GPU-2", name: "A100", total_memory_mb: 40960, used_memory_mb: 30000 },
      ],
      compute_apps: [
        { pid: 50, gpu_uuid: "GPU-1", used_memory_mb: 2048 },
        { pid: 60, gpu_uuid: "GPU-2", used_memory_mb: 30000 },
      ],
      da_containers: [
        { container_id: "c1", pid: 50, worker_id: "wkr_X", device_ids: [1] },
      ],
    };
    const out = classifyGpuDevices(input);
    expect(out.devices.map((d) => d.classified_as)).toEqual(["free", "da", "external"]);
  });
});
```

- [ ] **Step 2: 跑测试验证失败**

Run: `bun test tests/domain/classify-gpu.test.ts`
Expected: FAIL `Cannot find module '../../src/services/classify-gpu'`

- [ ] **Step 3: 写 classifyGpuDevices**

```typescript
// src/services/classify-gpu.ts
import type {
  GpuComputeApp, DockerContainer, GpuInfo,
  ClassifyInput, ClassifyOutput, ClassifiedDevice,
} from "./classify-gpu-types.js";

export type {
  GpuComputeApp, DockerContainer, GpuInfo,
  ClassifyInput, ClassifyOutput, ClassifiedDevice,
};

export function classifyGpuDevices(input: ClassifyInput): ClassifyOutput {
  const { gpus, compute_apps, da_containers } = input;

  // 构建 pid → container 索引
  const pidToContainer = new Map<number, DockerContainer>();
  for (const c of da_containers) {
    pidToContainer.set(c.pid, c);
  }

  const devices: ClassifiedDevice[] = gpus.map((gpu) => {
    // 该 GPU 上的所有进程
    const appsOnGpu = compute_apps.filter((a) => a.gpu_uuid === gpu.uuid);
    const processes = appsOnGpu.map((a) => {
      const container = pidToContainer.get(a.pid);
      return {
        pid: a.pid,
        cmd: container ? `da-worker-${container.container_id.slice(0, 8)}` : `pid-${a.pid}`,
        mem_mb: a.used_memory_mb,
      };
    });

    if (processes.length === 0) {
      return {
        device_id: gpu.index,
        gpu_uuid: gpu.uuid,
        model: gpu.name,
        total_memory_mb: gpu.total_memory_mb,
        used_memory_mb: gpu.used_memory_mb,
        classified_as: "free" as const,
        da_worker_id: null,
        da_module: null,
        processes: [],
      };
    }

    // 找第一个属于 DA 容器的进程
    const firstDa = appsOnGpu.find((a) => pidToContainer.has(a.pid));
    const daContainer = firstDa ? pidToContainer.get(firstDa.pid)! : null;

    if (daContainer) {
      return {
        device_id: gpu.index,
        gpu_uuid: gpu.uuid,
        model: gpu.name,
        total_memory_mb: gpu.total_memory_mb,
        used_memory_mb: gpu.used_memory_mb,
        classified_as: "da" as const,
        da_worker_id: daContainer.worker_id,
        da_module: null,  // 由心跳写入，分类算法不负责
        processes,
      };
    }

    // 有进程但都不属于 DA → external
    return {
      device_id: gpu.index,
      gpu_uuid: gpu.uuid,
      model: gpu.name,
      total_memory_mb: gpu.total_memory_mb,
      used_memory_mb: gpu.used_memory_mb,
      classified_as: "external" as const,
      da_worker_id: null,
      da_module: null,
      processes,
    };
  });

  return { devices };
}
```

需要把 types 拆到单独文件 `classify-gpu-types.ts`，避免运行时与 type-only import 混乱。

实际上更简单：types 与函数同文件，但用 `export type` 区分：

```typescript
// src/services/classify-gpu.ts（修正版）
export interface GpuComputeApp { /* ... */ }
export interface DockerContainer { /* ... */ }
export interface GpuInfo { /* ... */ }
export interface ClassifyInput { /* ... */ }
export interface ClassifiedDevice { /* ... */ }
export interface ClassifyOutput { devices: ClassifiedDevice[]; }

export function classifyGpuDevices(input: ClassifyInput): ClassifyOutput {
  // ... 同上
}
```

- [ ] **Step 4: 跑测试验证通过**

Run: `bun test tests/domain/classify-gpu.test.ts`
Expected: PASS（6 个测试）

- [ ] **Step 5: Commit**

```bash
git add src/services/classify-gpu.ts tests/domain/classify-gpu.test.ts
git commit -m "$(cat <<'EOF'
feat(services): classifyGpuDevices — GPU 三态分类纯函数

输入：nvidia-smi GPU 信息 + compute-apps + docker inspect 出的 DA 容器
输出：每张卡的 classified_as 状态（free/da/external）

核心逻辑：进程 PID 匹配 DA 容器 PID → da；有进程但无匹配 → external；
无进程 → free。同卡多模块取第一个匹配的 worker_id（DA 心跳负责精确）。

纯函数 + DI 友好，便于单测覆盖。

Co-Authored-By: Claude Opus 4.6 <noreply@anthropic.com>
EOF
)"
```

---

## Task 8: ProbeAgent — SSH 扫描 + 三态分类 + 写库

**Files:**
- Create: `src/services/host-probe.ts`
- Modify: `src/core/config.ts`（加 probe 配置）
- Modify: `src/main.ts`（启动后 setInterval 注册）
- Test: `tests/services/host-probe.test.ts`

**Interfaces:**
- Consumes: `classifyGpuDevices` from `./classify-gpu.js`, `HostServerRepo` from `../domain/host-server.js`, `connectSshForWorker`（间接用 loopback 分支）
- Produces: `export async function probeAllHosts(deps?): Promise<void>` + `export async function probeHost(hostId, ssh, deps?): Promise<ProbeResult>`

- [ ] **Step 1: 修改 config.ts 加 probe 配置**

```typescript
// src/core/config.ts — 在 HUB_CONFIG 对象内追加
probe: {
  intervalSec: parseInt(process.env.HOST_PROBE_INTERVAL_SEC || "60", 10),
  cmdTimeoutMs: parseInt(process.env.HOST_PROBE_CMD_TIMEOUT_MS || "5000", 10),
  totalTimeoutMs: parseInt(process.env.HOST_PROBE_TOTAL_TIMEOUT_MS || "30000", 10),
},
```

- [ ] **Step 2: 写失败的 probeHost 单机测试**

```typescript
// tests/services/host-probe.test.ts
import { describe, test, expect } from "bun:test";
import { probeHost, parseNvidiaSmiGpus, parseNvidiaSmiApps, parseDockerInspect } from "../../src/services/host-probe";
import type { SshExecutor } from "../../src/domain/ssh-executor";

function mockSsh(responses: Record<string, { stdout: string; stderr: string; exitCode: number }>): SshExecutor {
  return {
    async exec(cmd: string) {
      for (const key of Object.keys(responses)) {
        if (cmd.includes(key)) return responses[key];
      }
      return { stdout: "", stderr: "no mock", exitCode: 1 };
    },
    async pullFile() { throw new Error("not implemented"); },
    async pushFile() { throw new Error("not implemented"); },
    close() {},
  };
}

describe("probeHost parsers", () => {
  test("parseNvidiaSmiGpus 解析 CSV", () => {
    const csv = `index, uuid, name, memory.total [MiB], memory.used [MiB]\n0, GPU-aa, A100, 40960 MiB, 0 MiB\n1, GPU-bb, A100, 40960 MiB, 2048 MiB\n`;
    const gpus = parseNvidiaSmiGpus(csv);
    expect(gpus).toHaveLength(2);
    expect(gpus[0].index).toBe(0);
    expect(gpus[0].uuid).toBe("GPU-aa");
    expect(gpus[0].total_memory_mb).toBe(40960);
    expect(gpus[1].used_memory_mb).toBe(2048);
  });

  test("parseNvidiaSmiApps 解析 CSV", () => {
    const csv = `gpu_uuid, pid, used_memory [MiB]\nGPU-aa, 12345, 2048 MiB\nGPU-bb, 99999, 36000 MiB\n`;
    const apps = parseNvidiaSmiApps(csv);
    expect(apps).toHaveLength(2);
    expect(apps[0].pid).toBe(12345);
    expect(apps[1].gpu_uuid).toBe("GPU-bb");
  });

  test("parseDockerInspect 解析多容器", () => {
    const out = `abc123|100|[{"DeviceIDs":["0","1"]}]\ndef456|200|[{"DeviceIDs":["0"]}]\n`;
    const containers = parseDockerInspect(out);
    expect(containers).toHaveLength(2);
    expect(containers[0].pid).toBe(100);
    expect(containers[0].device_ids).toEqual([0, 1]);
    expect(containers[1].container_id).toBe("def456");
  });
});

describe("probeHost", () => {
  test("SSH 不通时返回 ok=false", async () => {
    const brokenSsh: SshExecutor = {
      async exec() { throw new Error("SSH timeout"); },
      async pullFile() { throw new Error(); },
      async pushFile() { throw new Error(); },
      close() {},
    };
    const r = await probeHost("hs_test", brokenSsh);
    expect(r.ok).toBe(false);
  });

  test("完整扫描：3 张 GPU 三态分类", async () => {
    const ssh = mockSsh({
      "echo ok": { stdout: "ok", stderr: "", exitCode: 0 },
      "nvidia-smi --query-gpu": {
        stdout: `index, uuid, name, memory.total [MiB], memory.used [MiB]
0, GPU-aa, A100, 40960 MiB, 0 MiB
1, GPU-bb, A100, 40960 MiB, 2048 MiB
2, GPU-cc, A100, 40960 MiB, 36000 MiB
`, stderr: "", exitCode: 0,
      },
      "nvidia-smi --query-compute-apps": {
        stdout: `gpu_uuid, pid, used_memory [MiB]
GPU-bb, 100, 2048 MiB
GPU-cc, 999, 36000 MiB
`, stderr: "", exitCode: 0,
      },
      "docker ps": { stdout: "abc123\n", stderr: "", exitCode: 0 },
      "docker inspect": {
        stdout: `abc123|100|[{"DeviceIDs":["1"]}]
`, stderr: "", exitCode: 0,
      },
      "free -m": { stdout: "              total        used        free\nMem:           256000      10240      240000\n", stderr: "", exitCode: 0 },
      "df -BG": { stdout: "Filesystem      Size  Used Avail Use%\n/dev/sda1       2000G   800G   1100G  43%\n", stderr: "", exitCode: 0 },
      "nproc": { stdout: "64\n", stderr: "", exitCode: 0 },
    });
    const r = await probeHost("hs_test", ssh, {
      dockerLabelWorkerId: new Map([["abc123", "wkr_test"]]),
    });
    expect(r.ok).toBe(true);
    expect(r.devices).toHaveLength(3);
    expect(r.devices.map((d) => d.classified_as)).toEqual(["free", "da", "external"]);
    expect(r.cpu_cores).toBe(64);
    expect(r.mem_total_mb).toBe(256000);
    expect(r.mem_used_mb).toBe(10240);
    expect(r.disk_used_gb).toBe(800);
  });
});
```

- [ ] **Step 3: 跑测试验证失败**

Run: `bun test tests/services/host-probe.test.ts`
Expected: FAIL `Cannot find module '../../src/services/host-probe'`

- [ ] **Step 4: 写 host-probe.ts**

```typescript
// src/services/host-probe.ts
import type { SshExecutor, SshExecResult } from "../domain/ssh-executor.js";
import { classifyGpuDevices } from "./classify-gpu.js";
import type { GpuInfo, GpuComputeApp, DockerContainer, ClassifiedDevice } from "./classify-gpu.js";
import { HUB_CONFIG } from "../core/config.js";
import { getPool } from "../store/pg.js";

export interface ProbeDeps {
  query?: <T extends Record<string, unknown> = Record<string, unknown>>(
    text: string, params?: unknown[]) => Promise<{ rows: T[] }>;
  /** 提供 container_id → worker_id 映射，从 docker label 解析时使用 */
  dockerLabelWorkerId?: Map<string, string>;
}

export interface ProbeResult {
  ok: boolean;
  devices: ClassifiedDevice[];
  cpu_cores: number | null;
  mem_total_mb: number | null;
  mem_used_mb: number | null;
  disk_total_gb: number | null;
  disk_used_gb: number | null;
}

export function parseNvidiaSmiGpus(csv: string): GpuInfo[] {
  const lines = csv.trim().split("\n").slice(1);  // skip header
  return lines.filter(Boolean).map((line) => {
    const [index, uuid, name, total, used] = line.split(",").map((s) => s.trim().replace(/ MiB$/, ""));
    return {
      index: parseInt(index, 10),
      uuid, name,
      total_memory_mb: parseInt(total, 10),
      used_memory_mb: parseInt(used, 10),
    };
  });
}

export function parseNvidiaSmiApps(csv: string): GpuComputeApp[] {
  const lines = csv.trim().split("\n").slice(1);
  return lines.filter(Boolean).map((line) => {
    const [gpu_uuid, pid, mem] = line.split(",").map((s) => s.trim().replace(/ MiB$/, ""));
    return {
      gpu_uuid, pid: parseInt(pid, 10),
      used_memory_mb: parseInt(mem, 10),
    };
  });
}

export function parseDockerInspect(out: string, workerIdMap?: Map<string, string>): DockerContainer[] {
  return out.trim().split("\n").filter(Boolean).map((line) => {
    const [container_id, pidStr, deviceReqsJson] = line.split("|");
    const pid = parseInt(pidStr, 10);
    let device_ids: number[] = [];
    try {
      const reqs = JSON.parse(deviceReqsJson || "[]");
      device_ids = reqs.flatMap((r: any) => (r.DeviceIDs || []).map((s: string) => parseInt(s, 10)));
    } catch { /* 空 */ }
    return {
      container_id,
      pid,
      worker_id: workerIdMap?.get(container_id) ?? null,
      device_ids,
    };
  });
}

async function execCmd(ssh: SshExecutor, cmd: string): Promise<SshExecResult | null> {
  try {
    return await ssh.exec(cmd);
  } catch {
    return null;
  }
}

export async function probeHost(
  hostId: string,
  ssh: SshExecutor,
  deps: ProbeDeps = {},
): Promise<ProbeResult> {
  const timeout = HUB_CONFIG.probe.cmdTimeoutMs;

  // 1. SSH 通断
  const echo = await execCmd(ssh, "echo ok");
  if (!echo || echo.exitCode !== 0) {
    return { ok: false, devices: [], cpu_cores: null, mem_total_mb: null, mem_used_mb: null, disk_total_gb: null, disk_used_gb: null };
  }

  // 2. GPU 总览
  const gpuOut = await execCmd(ssh, "nvidia-smi --query-gpu=index,uuid,name,memory.total,memory.used --format=csv,noheader");
  const gpus: GpuInfo[] = gpuOut && gpuOut.exitCode === 0 ? parseNvidiaSmiGpus(gpuOut.stdout) : [];

  // 3. GPU 进程
  const appsOut = await execCmd(ssh, "nvidia-smi --query-compute-apps=pid,gpu_uuid,used_memory --format=csv,noheader");
  const apps: GpuComputeApp[] = appsOut && appsOut.exitCode === 0 ? parseNvidiaSmiApps(appsOut.stdout) : [];

  // 4. DA 容器（用 label 过滤）
  const psOut = await execCmd(ssh, `docker ps --filter label=da-managed=true --format '{{.ID}}'`);
  const containerIds = psOut && psOut.exitCode === 0 ? psOut.stdout.trim().split("\n").filter(Boolean) : [];

  let containers: DockerContainer[] = [];
  if (containerIds.length > 0) {
    const inspectOut = await execCmd(
      ssh,
      `docker inspect ${containerIds.join(" ")} --format '{{.Id}}|{{.State.Pid}}|{{json .HostConfig.DeviceRequests}}'`,
    );
    if (inspectOut && inspectOut.exitCode === 0) {
      containers = parseDockerInspect(inspectOut.stdout, deps.dockerLabelWorkerId);
    }
  }

  // 5. 三态分类
  const { devices } = classifyGpuDevices({ gpus, compute_apps: apps, da_containers: containers });

  // 6. CPU/MEM/磁盘
  const freeOut = await execCmd(ssh, "free -m | awk '/Mem:/ {print $2,$3}'");
  let mem_total_mb: number | null = null;
  let mem_used_mb: number | null = null;
  if (freeOut && freeOut.exitCode === 0) {
    const [t, u] = freeOut.stdout.trim().split(/\s+/);
    mem_total_mb = parseInt(t, 10);
    mem_used_mb = parseInt(u, 10);
  }

  const dfOut = await execCmd(ssh, "df -BG / | awk 'NR==2 {print $2,$3}'");
  let disk_total_gb: number | null = null;
  let disk_used_gb: number | null = null;
  if (dfOut && dfOut.exitCode === 0) {
    const [t, u] = dfOut.stdout.trim().split(/\s+/);
    disk_total_gb = parseInt(t.replace("G", ""), 10);
    disk_used_gb = parseInt(u.replace("G", ""), 10);
  }

  const nprocOut = await execCmd(ssh, "nproc");
  const cpu_cores = nprocOut && nprocOut.exitCode === 0 ? parseInt(nprocOut.stdout.trim(), 10) : null;

  return {
    ok: true,
    devices,
    cpu_cores,
    mem_total_mb, mem_used_mb,
    disk_total_gb, disk_used_gb,
  };
}

/** 把 ProbeResult 写入 host_gpu_status + host_probe_snapshots + host_servers */
export async function persistProbe(hostId: string, result: ProbeResult, deps: ProbeDeps = {}): Promise<void> {
  const q = deps.query ?? ((await import("../store/pg.js")).getPool().query.bind((await import("../store/pg.js")).getPool()));

  if (!result.ok) {
    await q(`UPDATE host_servers SET last_probe_at=now(), last_probe_ok=false WHERE id=$1`, [hostId]);
    await q(`DELETE FROM host_gpu_status WHERE host_id=$1`, [hostId]);
    return;
  }

  // 写 host_gpu_status（DELETE + INSERT 全量刷新）
  await q(`DELETE FROM host_gpu_status WHERE host_id=$1`, [hostId]);
  for (const d of result.devices) {
    await q(`
      INSERT INTO host_gpu_status (
        host_id, device_id, gpu_uuid, model,
        total_memory_mb, used_memory_mb, classified_as,
        da_worker_id, da_module, processes, last_seen
      ) VALUES ($1,$2,$3,$4,$5,$6,$7,$8,$9,$10::jsonb,now())
    `, [
      hostId, d.device_id, d.gpu_uuid, d.model,
      d.total_memory_mb, d.used_memory_mb, d.classified_as,
      d.da_worker_id, d.da_module,
      JSON.stringify(d.processes),
    ]);
  }

  // 写 host_probe_snapshots
  await q(`
    INSERT INTO host_probe_snapshots (host_id, ok, payload, cpu_cores, mem_total_mb, mem_used_mb, disk_total_gb, disk_used_gb)
    VALUES ($1, $2, $3::jsonb, $4, $5, $6, $7, $8)
  `, [
    hostId, true, JSON.stringify({ device_count: result.devices.length }),
    result.cpu_cores, result.mem_total_mb, result.mem_used_mb,
    result.disk_total_gb, result.disk_used_gb,
  ]);

  // 更新 host_servers
  await q(`UPDATE host_servers SET last_probe_at=now(), last_probe_ok=true WHERE id=$1`, [hostId]);
}
```

- [ ] **Step 5: 跑测试验证通过**

Run: `bun test tests/services/host-probe.test.ts`
Expected: PASS

- [ ] **Step 6: 在 main.ts 注册 ProbeAgent**

```typescript
// src/main.ts（在 ensureLoopbackHost 之后追加）
// ─── Probe Agent (P1) ────────────────────────────────────────────
const { probeAllHosts } = await import("./services/host-probe.js");
const PROBE_INTERVAL_MS = HUB_CONFIG.probe.intervalSec * 1000;
setTimeout(() => {
  probeAllHosts().catch((err) => console.error("[probe] initial run failed:", err));
}, 30_000);  // 启动 30s 后跑一次
setInterval(() => {
  probeAllHosts().catch((err) => console.error("[probe] periodic run failed:", err));
}, PROBE_INTERVAL_MS);
console.log(`[Hub] Probe agent registered: every ${HUB_CONFIG.probe.intervalSec}s`);
```

```typescript
// 在 host-probe.ts 末尾追加 probeAllHosts
import { HostServerRepo } from "../domain/host-server.js";
import { connectSshForWorker } from "../domain/worker-ssh.js";
import { LocalSpawnExecutor } from "../domain/local-spawn-executor.js";

export async function probeAllHosts(deps: ProbeDeps = {}): Promise<void> {
  const repo = new HostServerRepo(() => getPool());
  const hosts = await repo.list({ status: "active" });
  await Promise.allSettled(hosts.map(async (h) => {
    let ssh;
    if (h.labels?.loopback === true) {
      ssh = new LocalSpawnExecutor();
    } else {
      // 用 host_server 的 SSH 凭据直接连接（不走 worker）
      const { connectRealSsh } = await import("../domain/ssh-executor.js");
      const { decryptSshKey } = await import("../domain/worker-ssh.js");
      if (!h.ssh_key_encrypted) {
        console.warn(`[probe] host ${h.hostname} has no SSH key, skipping`);
        return;
      }
      const privateKey = await decryptSshKey(h.ssh_key_encrypted);
      ssh = await connectRealSsh({
        host: h.ssh_target_host, port: h.ssh_target_port,
        username: h.ssh_user, privateKey,
      });
    }
    try {
      const result = await probeHost(h.id, ssh, deps);
      await persistProbe(h.id, result, deps);
    } finally {
      ssh.close();
    }
  }));
}
```

- [ ] **Step 7: Commit**

```bash
git add src/services/host-probe.ts src/core/config.ts src/main.ts tests/services/host-probe.test.ts
git commit -m "$(cat <<'EOF'
feat(services): ProbeAgent — SSH 扫描 + GPU 三态分类 + 写库

probeHost(hostId, ssh)：执行 7 条命令（echo/nvidia-smi×2/docker ps+inspect
/free/df/nproc），调 classifyGpuDevices 算三态，返回 ProbeResult。

persistProbe(hostId, result)：DELETE+INSERT 全量刷新 host_gpu_status，
追加 host_probe_snapshots，更新 host_servers.last_probe_at/ok。

probeAllHosts()：并发扫所有 active 主机，loopback 走 LocalSpawnExecutor，
其他走 connectRealSsh。失败用 Promise.allSettled 隔离。

main.ts 中 setTimeout(30s) + setInterval(60s) 注册。

配置：HOST_PROBE_INTERVAL_SEC / HOST_PROBE_CMD_TIMEOUT_MS / HOST_PROBE_TOTAL_TIMEOUT_MS。

Co-Authored-By: Claude Opus 4.6 <noreply@anthropic.com>
EOF
)"
```

---

## Task 9: 删除 LocalDockerExecutor 死代码

**Files:**
- Delete: `src/domain/local-docker-executor.ts`
- Test: 跑全测试套件确认无回归

- [ ] **Step 1: 跑全测试套件作为基线**

Run: `bun test`
Expected: 全部 PASS（记录当前通过数）

- [ ] **Step 2: 删除文件**

```bash
rm src/domain/local-docker-executor.ts
```

- [ ] **Step 3: 跑全测试套件验证无回归**

Run: `bun test`
Expected: 通过数与基线一致（无 import 错误）

- [ ] **Step 4: 跑 TypeScript 检查**

Run: `bunx tsc --noEmit`
Expected: 无错误（确认没有遗漏的 import）

- [ ] **Step 5: Commit**

```bash
git add -A
git commit -m "$(cat <<'EOF'
chore(cleanup): 删除死代码 LocalDockerExecutor

127 行死代码，无任何文件 import 它。被 LocalSpawnExecutor 取代，
后者更通用（不耦合 docker，是 SshExecutor 接口的纯本地实现）。

Co-Authored-By: Claude Opus 4.6 <noreply@anthropic.com>
EOF
)"
```

---

## Task 10: P1 集成验证

**Files:** 无修改，仅运行验证

- [ ] **Step 1: 跑全部单测**

Run: `bun test`
Expected: 全部 PASS，新增测试覆盖：migration 042/043、LocalSpawnExecutor、worker-ssh loopback、loopback-register、host-servers-ssh-key、classify-gpu、host-probe

- [ ] **Step 2: 跑 TypeScript 类型检查**

Run: `bunx tsc --noEmit`
Expected: 无错误

- [ ] **Step 3: 跑前端类型检查**

Run: `cd frontend && bunx tsc --noEmit`
Expected: 无错误

- [ ] **Step 4: 启动 Hub 做端到端冒烟**

```bash
# 启动 Hub
bun run src/main.ts &
HUB_PID=$!
sleep 5

# 验证 loopback 自注册
curl -s -H "Authorization: Bearer $ADMIN_JWT" http://localhost:22000/api/v1/host-servers | grep -q "hub-local"
echo "loopback registered: $?"

# 验证 60s 内 probe 跑一次
sleep 65
curl -s -H "Authorization: Bearer $ADMIN_JWT" http://localhost:22000/api/v1/host-servers | jq '.items[] | select(.hostname=="hub-local") | .last_probe_ok'
# 期望：true（如果 Hub 主机有 docker + nvidia-smi；否则 false 但有 last_probe_at 时间戳）

kill $HUB_PID
```

- [ ] **Step 5: Commit P1 完成标记（可选）**

如果使用 git tag，可打 `p1-complete` 标签：
```bash
git tag p1-infrastructure-complete
```

---

## P1 完成定义

P1 完成时应满足：
1. ✅ Hub 启动时自动注册 `hostname='hub-local'` host_server
2. ✅ Hub 启动 30s 后 ProbeAgent 跑首次扫描，之后每 60s 一次
3. ✅ 主机列表页能显示 `last_probe_at` + `last_probe_ok`（前端在 P4 才展示，但 DB 已写入）
4. ✅ HostServerForm 能粘贴 SSH 私钥并加密存储
5. ✅ LocalDockerExecutor 死代码已删除
6. ✅ 所有新代码有单测覆盖，关键路径有集成测试
7. ✅ 全部测试通过、TypeScript 类型检查通过

---

**End of P1 Plan**
