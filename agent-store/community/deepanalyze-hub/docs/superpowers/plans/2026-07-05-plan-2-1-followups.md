# Plan 2.1 Follow-ups Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 处理 Plan 2.1 final review 识别的 11 个 deferred Minors，让 `deployWorkerStack` 真正接入生产路径，并清理 SSH 凭据解析重复。

**Architecture:** 9 个独立 task，按依赖顺序：Batch A 小清理（#1-#8）→ #9 端口读取 → #10 SSH helper（新文件 + 5 站点迁移 + 老 API 迁移）→ #11 POST /deploy 切换。每个 task 独立 commit。

**Tech Stack:** TypeScript + Bun test runner + Hono + node:crypto + ssh2 + DI pattern via optional `deps?` parameter。

## Global Constraints

- TypeScript strict mode（`bunx tsc --noEmit` 必须清洁）
- 所有 SSH 凭据校验正则：`/^[a-zA-Z0-9_-]+$/`（workerId）、`/^[a-zA-Z0-9_]+$/`（database/username）、`creds.password.includes("'")` 拒绝（与 `ensurePgContainer:38-50` 一致）
- 所有新代码遵循 DI pattern（`deps?: Partial<...>` 注入，production 用 `??` fallback）
- 测试用 `MockSshExecutor`（`new MockSshExecutor(); ssh.when(/regex/).resolve({stdout, stderr, exitCode})`），DB 测试用真 pg pool
- 全套测试基线：169 pass / 1 skip / 8 pre-existing fail；任何 task 完成后不能引入新 fail
- Hub repo 版本号当前 `0.7.7`（v0.7.7 已发布）；这个 plan 的 commits 不 bump version（留给后续 minor release）

---

## Task 1: Migration 038 测试加固（#1 + #2）

**Files:**
- Modify: `tests/migrations/worker-pg-credentials.test.ts:6-19, 47-57`

**Interfaces:**
- Consumes: `import { up } from "../../src/store/migrations/038_worker_pg_credentials"` 的 `up(query)` 签名
- Produces: 无（仅测试改动）

**背景**：当前 L47-57 的 idempotency test 用硬编码 SQL ALTER（重复 migration 内部 SQL），不是真正调用 migration module。如果 migration 文件的 SQL 改了，测试不会跟着对。#1 改为调 `up(query)`。L6-19 的"三列都存在"test 不断言 `data_type`，是 #2 的 assertion gap。

- [ ] **Step 1: 改写 idempotency test 调 migration module**

把 `tests/migrations/worker-pg-credentials.test.ts:47-57` 整块替换为：

```typescript
  test("migration 幂等（再跑 up() 不报错）", async () => {
    // 真正调用 migration module，而不是硬编码 SQL — 跟随 migration 文件变化
    const { up } = await import("../../src/store/migrations/038_worker_pg_credentials");
    await up(query);
    // 二次调用也应成功（ADD COLUMN IF NOT EXISTS / ALTER 重复幂等）
    await up(query);
    // 如果上面没抛错就过
    expect(true).toBe(true);
  });
```

`query` 来自 `import { query } from "../../src/store/pg"`（L3 已 import）。

- [ ] **Step 2: 加 data_type 断言**

把 `tests/migrations/worker-pg-credentials.test.ts:6-19` 的"三列都存在"test 整块替换为：

```typescript
  test("三列都存在 + data_type 都是 text", async () => {
    const { rows } = await query<{
      column_name: string; data_type: string; is_nullable: string; column_default: string | null;
    }>(`
      SELECT column_name, data_type, is_nullable, column_default
      FROM information_schema.columns
      WHERE table_name = 'workers'
        AND column_name IN ('pg_database', 'pg_username', 'pg_password_encrypted')
      ORDER BY column_name
    `);
    expect(rows.length).toBe(3);
    const names = rows.map(r => r.column_name).sort();
    expect(names).toEqual(["pg_database", "pg_password_encrypted", "pg_username"]);
    // #2 fix: 严格断言 data_type（之前只查列存在，未断言类型）
    for (const row of rows) {
      expect(row.data_type).toBe("text");
    }
  });
```

- [ ] **Step 3: 跑测试验证通过**

Run: `NODE_ENV=development bun test tests/migrations/worker-pg-credentials.test.ts`
Expected: `5 pass, 0 fail`

- [ ] **Step 4: 跑 tsc + 全套测试**

Run: `bunx tsc --noEmit && NODE_ENV=development bun test 2>&1 | tail -5`
Expected: tsc clean; 全套 169 pass / 1 skip / 8 pre-existing fail。

- [ ] **Step 5: Commit**

```bash
git add tests/migrations/worker-pg-credentials.test.ts
git commit -m "test(hub): #1+#2 migration 038 测试加固 — idempotency 调 up() + data_type 断言"
```

---

## Task 2: PG 凭据管理改进（#4 + #5）

**Files:**
- Modify: `src/domain/worker-pg-credentials.ts:20-28, 45-62`
- Modify: `src/domain/worker-pg-credentials.ts:73`（ensurePgCredentials 调用点去 await）
- Test: `tests/domain/worker-pg-credentials.test.ts`（追加 1 个 test）

**Interfaces:**
- Consumes: 无新接口
- Produces: `generatePgCredentials(): PgCredentials`（同步签名变化）+ `loadPgCredentials` 增加非空校验

**背景**：`generatePgCredentials` 当前是 `async` 但内部无 await（#4 style nit）。`loadPgCredentials` 当前不校验 `pg_database`/`pg_username` 是否为空字符串（#5 defense-in-depth，DB NOT NULL 约束已 enforce，但显式 throw 友好）。

- [ ] **Step 1: 写失败测试 — loadPgCredentials 空字符串校验**

在 `tests/domain/worker-pg-credentials.test.ts` 末尾追加（在最后一个 `});` 之前，最后一个 describe 块内）：

```typescript
  test("loadPgCredentials 抛错当 pg_database/username 为空字符串（#5 defense-in-depth）", async () => {
    // 模拟脏数据 — DB NOT NULL 约束允许空字符串，但 load 应显式拒绝
    await query(
      `UPDATE workers SET pg_database = '', pg_username = '', pg_password_encrypted = $2 WHERE id = $1`,
      [TEST_WORKER_ID, encryptString("test-pw")],
    );
    await expect(loadPgCredentials(TEST_WORKER_ID)).rejects.toThrow(/incomplete pg credentials/i);

    // 清理：恢复默认值供后续测试
    await query(
      `UPDATE workers SET pg_database = 'deepanalyze', pg_username = 'da' WHERE id = $1`,
      [TEST_WORKER_ID],
    );
  });
```

需要在文件顶部 import 中加 `encryptString`：
```typescript
import { encryptString } from "../../src/core/crypto";
```

也需要确认 `loadPgCredentials` 已 import（应已 import）。

- [ ] **Step 2: 跑测试验证 fail**

Run: `NODE_ENV=development bun test tests/domain/worker-pg-credentials.test.ts`
Expected: 新 test FAIL（"incomplete pg credentials" 不抛 — 当前实现直接返回空对象）

- [ ] **Step 3: 加 loadPgCredentials 非空校验**

修改 `src/domain/worker-pg-credentials.ts:53-61`，在 `if (!row.pg_password_encrypted)` 之后、return 之前加：

```typescript
  if (!row.pg_database || !row.pg_username) {
    throw new Error(
      `worker ${workerId} has incomplete pg credentials (database=${row.pg_database ?? "null"}, username=${row.pg_username ?? "null"})`,
    );
  }
```

完整修改后的 `loadPgCredentials` body（L45-62 替换）：

```typescript
export async function loadPgCredentials(workerId: string): Promise<PgCredentials> {
  const { rows } = await query<{
    pg_database: string; pg_username: string; pg_password_encrypted: string | null;
  }>(
    `SELECT pg_database, pg_username, pg_password_encrypted FROM workers WHERE id = $1`,
    [workerId],
  );
  if (rows.length === 0) throw new Error(`worker ${workerId} not found`);
  const row = rows[0];
  if (!row.pg_password_encrypted) {
    throw new Error(`worker ${workerId} has no pg_password_encrypted (not yet provisioned)`);
  }
  if (!row.pg_database || !row.pg_username) {
    throw new Error(
      `worker ${workerId} has incomplete pg credentials (database=${row.pg_database ?? "null"}, username=${row.pg_username ?? "null"})`,
    );
  }
  return {
    database: row.pg_database,
    username: row.pg_username,
    password: decryptString(row.pg_password_encrypted),
  };
}
```

- [ ] **Step 4: generatePgCredentials 改同步**

修改 `src/domain/worker-pg-credentials.ts:20-28`：

```typescript
export function generatePgCredentials(): PgCredentials {
  // 32 字节随机 → base64 (~44 字符)，作为 PG password 足够强
  const password = randomBytes(32).toString("base64");
  return {
    database: DEFAULT_DATABASE,
    username: DEFAULT_USERNAME,
    password,
  };
}
```

（去 `async`、去 `Promise<>`）

- [ ] **Step 5: 更新 ensurePgCredentials 调用点**

修改 `src/domain/worker-pg-credentials.ts:73`：

```typescript
    const creds = generatePgCredentials();
```

（去 `await`，因为 generatePgCredentials 现在同步）

- [ ] **Step 6: 跑测试验证 pass**

Run: `NODE_ENV=development bun test tests/domain/worker-pg-credentials.test.ts`
Expected: `7 pass, 0 fail`（原 6 个 + 新增 1 个）

- [ ] **Step 7: 跑 tsc + 全套测试**

Run: `bunx tsc --noEmit && NODE_ENV=development bun test 2>&1 | tail -5`
Expected: tsc clean; 全套 170 pass（+1 新 test）/ 1 skip / 8 pre-existing fail

- [ ] **Step 8: Commit**

```bash
git add src/domain/worker-pg-credentials.ts tests/domain/worker-pg-credentials.test.ts
git commit -m "fix(hub): #4+#5 PG 凭据管理 — generatePgCredentials 改同步 + loadPgCredentials 非空校验"
```

---

## Task 3: worker-network 加固（#6 + #7）

**Files:**
- Modify: `src/domain/worker-network.ts:17-22`（ensureWorkerNetwork 加 workerId regex）
- Test: `tests/domain/worker-network.test.ts`（追加 2 个 test）

**Interfaces:**
- Consumes: 无新接口
- Produces: 无（仅添加防御性 throw）

**背景**：`ensureWorkerNetwork(ssh, workerId)` 当前不校验 workerId（#6），且 `docker network create` 失败路径未被任何 test 覆盖（#7）。

- [ ] **Step 1: 写失败测试 — workerId regex**

在 `tests/domain/worker-network.test.ts` 中找 `describe("ensureWorkerNetwork"` 块，在最后一个 test 之后追加：

```typescript
  test("workerId 含非法字符 → 立即抛错（#6 defense-in-depth）", async () => {
    const ssh = new MockSshExecutor();
    // 不注册任何 mock — 输入校验应在任何 SSH 命令前抛错
    await expect(ensureWorkerNetwork(ssh, "bad;worker")).rejects.toThrow(/invalid workerId/i);
    await expect(ensureWorkerNetwork(ssh, "worker`whoami")).rejects.toThrow(/invalid workerId/i);
  });

  test("docker network create 失败时抛错（#7 error path）", async () => {
    const ssh = new MockSshExecutor();
    // 已存在 = false
    ssh.when(/docker network inspect/).resolve({ stdout: "", stderr: "not found", exitCode: 1 });
    // create 失败
    ssh.when(/docker network create/).resolve({
      stdout: "", stderr: "Error: permission denied\n", exitCode: 1,
    });
    await expect(ensureWorkerNetwork(ssh, "abc")).rejects.toThrow(/failed to create network.*permission denied/i);
  });
```

- [ ] **Step 2: 跑测试验证 fail**

Run: `NODE_ENV=development bun test tests/domain/worker-network.test.ts`
Expected: 新增 2 个 test FAIL（当前实现不校验 workerId；error path 已有 throw 但 regex 验证 fail）

- [ ] **Step 3: 加 workerId 校验**

修改 `src/domain/worker-network.ts:17-22`，在 `ensureWorkerNetwork` 函数体第一行（`if (await networkExists...)` 之前）加：

```typescript
export async function ensureWorkerNetwork(ssh: SshExecutor, workerId: string): Promise<void> {
  if (!/^[a-zA-Z0-9_-]+$/.test(workerId)) {
    throw new Error(`invalid workerId: ${workerId}`);
  }
  if (await networkExists(ssh, workerId)) return;
  // ...rest unchanged
}
```

- [ ] **Step 4: 跑测试验证 pass**

Run: `NODE_ENV=development bun test tests/domain/worker-network.test.ts`
Expected: `9 pass, 0 fail`（原 7 个 + 新增 2 个）

- [ ] **Step 5: 跑 tsc + 全套测试**

Run: `bunx tsc --noEmit && NODE_ENV=development bun test 2>&1 | tail -5`
Expected: tsc clean; 全套 172 pass（+2 新 test）/ 1 skip / 8 pre-existing fail

- [ ] **Step 6: Commit**

```bash
git add src/domain/worker-network.ts tests/domain/worker-network.test.ts
git commit -m "fix(hub): #6+#7 worker-network — workerId regex + ensureWorkerNetwork error path test"
```

---

## Task 4: ensurePgContainer orgId 校验（#8）

**Files:**
- Modify: `src/domain/worker-pg-container.ts:37-50`（在现有 validation block 加 orgId check）
- Test: `tests/domain/worker-pg-container.test.ts`（追加 1 个 test）

**Interfaces:**
- Consumes: 无新接口（orgId 已是 ensurePgContainer 第 4 个可选参数）
- Produces: 无

**背景**：`ensurePgContainer(ssh, workerId, creds, orgId?)` 当前校验 workerId/database/username/password 但**不**校验 orgId（#8）。orgId 直接拼到 docker `--label com.deepanalyze.orgId=${orgId}` 标签，shell 注入风险。

- [ ] **Step 1: 写失败测试 — orgId regex**

在 `tests/domain/worker-pg-container.test.ts` 的 `describe("ensurePgContainer"` 块末尾追加：

```typescript
  test("orgId 含非法字符 → 立即抛错（#8 defense-in-depth，与 workerId 校验一致）", async () => {
    const ssh = new MockSshExecutor();
    // 不注册任何 mock — 输入校验应在任何 SSH 命令前抛错
    await expect(
      ensurePgContainer(ssh, "abc", FAKE_CREDS, "bad;orgId"),
    ).rejects.toThrow(/invalid orgId/i);
    await expect(
      ensurePgContainer(ssh, "abc", FAKE_CREDS, "org`whoami"),
    ).rejects.toThrow(/invalid orgId/i);
  });
```

需要确认 `FAKE_CREDS` 和 `ensurePgContainer` 已 import（应已 import，见 explore report）。

- [ ] **Step 2: 跑测试验证 fail**

Run: `NODE_ENV=development bun test tests/domain/worker-pg-container.test.ts`
Expected: 新 test FAIL（当前实现不校验 orgId，会进 SSH 调用，因没注册 mock 会抛 "unexpected command" 而非 "invalid orgId"）

- [ ] **Step 3: 加 orgId 校验**

修改 `src/domain/worker-pg-container.ts:48-50`（password 校验之后、`if (await pgContainerExists...)` 之前）：

```typescript
  if (creds.password.includes("'")) {
    throw new Error("password contains single quote — refused for shell safety");
  }
  // #8: orgId 拼到 docker label，必须严格白名单（与 workerId 一致）
  if (orgId && !/^[a-zA-Z0-9_-]+$/.test(orgId)) {
    throw new Error(`invalid orgId: ${orgId}`);
  }
```

- [ ] **Step 4: 跑测试验证 pass**

Run: `NODE_ENV=development bun test tests/domain/worker-pg-container.test.ts`
Expected: 全部 pass（原 12 个 + 新增 1 个）

- [ ] **Step 5: 跑 tsc + 全套测试**

Run: `bunx tsc --noEmit && NODE_ENV=development bun test 2>&1 | tail -5`
Expected: tsc clean; 全套 173 pass（+1 新 test）

- [ ] **Step 6: Commit**

```bash
git add src/domain/worker-pg-container.ts tests/domain/worker-pg-container.test.ts
git commit -m "fix(hub): #8 ensurePgContainer orgId regex 校验（与 workerId 防御一致）"
```

---

## Task 5: routes/workers.ts 端口 + upgradeWorker 端口（#9 部分）

**Files:**
- Modify: `src/server/routes/workers.ts:434`（pre-create INSERT 的 da_url 用 hostPort）
- Modify: `src/domain/worker-deployment.ts:323`（upgradeWorker SELECT 加 host_port 字段）
- Modify: `src/domain/worker-deployment.ts:412`（containerPort 用 row.host_port ?? 21000）

**Interfaces:**
- Consumes: `host_port` 列已存在于 workers 表（migration 029）
- Produces: 无（仅内部读）

**背景**：`POST /deploy` 已在 L374 调 `allocatePortBlock` 拿到 `hostPort`，但 L434 的 pre-create INSERT 仍用硬编码 `21000` 写 `da_url`，导致 worker 部署后 da_url 端口与实际 host_port 不一致。`upgradeWorker` 也硬编码 21000，升级时端口可能错。

注意：`deployWorkerStack` 内部端口读取和 `migrateWorker` 端口读取在 Task 7 一起做（与 #10 站点迁移同时改）。

- [ ] **Step 1: 改 routes/workers.ts L434 pre-create INSERT**

修改 `src/server/routes/workers.ts:434`，把：

```typescript
       sshHost, `http://${sshHost}:21000`, body.image_tag, JSON.stringify({}),
```

改为：

```typescript
       sshHost, `http://${sshHost}:${hostPort ?? 21000}`, body.image_tag, JSON.stringify({}),
```

（`hostPort` 变量已存在于 L378；非 host_server 分支为 null，fallback 21000 保持原行为）

- [ ] **Step 2: 改 upgradeWorker SELECT 加 host_port 字段**

修改 `src/domain/worker-deployment.ts:320-324`，把：

```typescript
    const w = await q<{
      ssh_target_host: string; ssh_target_port: number; ssh_user: string;
      ssh_key_encrypted: string | null; current_image_tag: string;
    }>(`SELECT ssh_target_host, ssh_target_port, ssh_user, ssh_key_encrypted, current_image_tag
        FROM workers WHERE id = $1`, [workerId]);
```

改为：

```typescript
    const w = await q<{
      ssh_target_host: string; ssh_target_port: number; ssh_user: string;
      ssh_key_encrypted: string | null; current_image_tag: string;
      host_port: number | null;
    }>(`SELECT ssh_target_host, ssh_target_port, ssh_user, ssh_key_encrypted, current_image_tag, host_port
        FROM workers WHERE id = $1`, [workerId]);
```

- [ ] **Step 3: 改 upgradeWorker L412 containerPort**

修改 `src/domain/worker-deployment.ts:412`，把：

```typescript
        containerPort: 21000,
```

改为：

```typescript
        containerPort: row.host_port ?? 21000,
```

- [ ] **Step 4: 跑 tsc + 全套测试**

Run: `bunx tsc --noEmit && NODE_ENV=development bun test 2>&1 | tail -5`
Expected: tsc clean; 全套 173 pass（无新 test，仅 wiring 改动）

- [ ] **Step 5: Commit**

```bash
git add src/server/routes/workers.ts src/domain/worker-deployment.ts
git commit -m "fix(hub): #9 端口读取 — POST /deploy INSERT 用 hostPort + upgradeWorker 用 row.host_port"
```

---

## Task 6: SSH helper 新文件（#10 helper）

**Files:**
- Create: `src/domain/worker-ssh.ts`
- Create: `tests/domain/worker-ssh.test.ts`

**Interfaces:**
- Consumes: `query` from `../store/pg.js`、`decryptString` from `../core/crypto.js`、`connectRealSsh` + `SshExecutor` from `./ssh-executor.js`
- Produces:
  - `resolveSshCredentials(workerId, opts?, deps?): Promise<ResolvedSshCreds>`
  - `connectSshForWorker(workerId, opts?, deps?): Promise<{ssh, ownsSsh}>`
  - `decryptSshKey(encrypted): Promise<string>`（从 worker-deployment.ts 迁出）

**完整接口定义**（写出所有 type 和函数签名，后续 task 依赖这些）：

```typescript
// src/domain/worker-ssh.ts
export interface ResolvedSshCreds {
  host: string;
  port: number;
  user: string;
  encryptedKey: string;
  source: "worker" | "host_server";
}

export interface ResolveSshCredsOpts {
  hostServerId?: string;
}

export interface ResolveSshCredsDeps {
  query?: <T extends Record<string, unknown> = Record<string, unknown>>(
    text: string, params?: unknown[],
  ) => Promise<{ rows: T[] }>;
}

export interface ConnectSshForWorkerDeps {
  query?: <T extends Record<string, unknown> = Record<string, unknown>>(
    text: string, params?: unknown[],
  ) => Promise<{ rows: T[] }>;
  decryptSshKey?: (encrypted: string) => Promise<string>;
  connectRealSsh?: (opts: {
    host: string; port: number; username: string; privateKey: string;
  }) => Promise<SshExecutor>;
}

export async function resolveSshCredentials(
  workerId: string,
  opts?: ResolveSshCredsOpts,
  deps?: ResolveSshCredsDeps,
): Promise<ResolvedSshCreds>

export interface ConnectResult {
  ssh: SshExecutor;
  ownsSsh: boolean;
}

export async function connectSshForWorker(
  workerId: string,
  opts?: ResolveSshCredsOpts,
  deps?: ConnectSshForWorkerDeps,
): Promise<ConnectResult>

// 从 worker-deployment.ts:555-561 迁出
export async function decryptSshKey(encrypted: string): Promise<string>
```

**resolve 算法**：
1. SELECT workers.ssh_target_host, ssh_target_port, ssh_user, ssh_key_encrypted, host_id FROM workers WHERE id=$1
2. 若 workers 行任一 SSH 字段为 null AND (`opts.hostServerId` 或 `workers.host_id`) → SELECT host_servers WHERE id=$1
3. host_servers 字段覆盖 workers 中为 null 的字段（workers 显式值优先）
4. 若结果仍任一为 null → throw `no SSH credentials for worker ${workerId}`
5. 返回 `{host, port, user, encryptedKey, source}`（source = "host_server" if fallback 用了 else "worker"）

**connect 算法**：
1. `const creds = await resolveSshCredentials(...)`
2. `const privateKey = await decrypt(creds.encryptedKey)`
3. `const ssh = await connect({host, port, username, privateKey})`
4. 返回 `{ssh, ownsSsh: true}`

- [ ] **Step 1: 写失败测试 `tests/domain/worker-ssh.test.ts`**

完整文件：

```typescript
import { describe, test, expect } from "bun:test";
import { resolveSshCredentials, connectSshForWorker, decryptSshKey } from "../../src/domain/worker-ssh";

// 所有 test 都用 DI mock — 不真连 SSH、不真查 DB

describe("resolveSshCredentials", () => {
  test("workers 行齐全 → source='worker'", async () => {
    const mockQuery = async (text: string) => {
      if (text.includes("FROM workers")) {
        return {
          rows: [{
            ssh_target_host: "w-host",
            ssh_target_port: 22,
            ssh_user: "w-user",
            ssh_key_encrypted: "ENC_KEY",
            host_id: null,
          }],
        };
      }
      return { rows: [] };
    };
    const r = await resolveSshCredentials("w1", {}, { query: mockQuery as any });
    expect(r.host).toBe("w-host");
    expect(r.user).toBe("w-user");
    expect(r.encryptedKey).toBe("ENC_KEY");
    expect(r.source).toBe("worker");
  });

  test("workers 部分字段 null + host_server 行齐全 → source='host_server'", async () => {
    const mockQuery = async (text: string) => {
      if (text.includes("FROM workers")) {
        return {
          rows: [{
            ssh_target_host: null,
            ssh_target_port: null,
            ssh_user: "w-user",  // workers 显式值优先
            ssh_key_encrypted: null,
            host_id: "hs-1",
          }],
        };
      }
      if (text.includes("FROM host_servers")) {
        return {
          rows: [{
            ssh_target_host: "hs-host",
            ssh_target_port: 2222,
            ssh_user: "hs-user",
            ssh_key_encrypted: "HS_ENC_KEY",
          }],
        };
      }
      return { rows: [] };
    };
    const r = await resolveSshCredentials("w1", {}, { query: mockQuery as any });
    expect(r.host).toBe("hs-host");
    expect(r.port).toBe(2222);
    expect(r.user).toBe("w-user");  // workers 显式值优先于 host_server
    expect(r.encryptedKey).toBe("HS_ENC_KEY");
    expect(r.source).toBe("host_server");
  });

  test("opts.hostServerId 显式覆盖 workers.host_id", async () => {
    const mockQuery = async (text: string) => {
      if (text.includes("FROM workers")) {
        return {
          rows: [{
            ssh_target_host: null,
            ssh_target_port: null,
            ssh_user: null,
            ssh_key_encrypted: null,
            host_id: "hs-default",
          }],
        };
      }
      // host_servers 查询应使用 opts.hostServerId 而非 host_id
      if (text.includes("FROM host_servers") && text.includes("$1")) {
        // 验证查询的 id 是显式指定的（这里通过返回不同 host 来标识）
        return {
          rows: [{
            ssh_target_host: "hs-explicit",
            ssh_target_port: 22,
            ssh_user: "explicit-user",
            ssh_key_encrypted: "EXPLICIT_KEY",
          }],
        };
      }
      return { rows: [] };
    };
    const r = await resolveSshCredentials("w1", { hostServerId: "hs-explicit-id" }, { query: mockQuery as any });
    expect(r.host).toBe("hs-explicit");
    expect(r.source).toBe("host_server");
  });

  test("所有字段 null（worker 和 host_server 都查不到）→ throw", async () => {
    const mockQuery = async (_text: string) => ({ rows: [{ ssh_target_host: null, ssh_target_port: null, ssh_user: null, ssh_key_encrypted: null, host_id: null }] });
    await expect(
      resolveSshCredentials("w1", {}, { query: mockQuery as any }),
    ).rejects.toThrow(/no SSH credentials for worker w1/i);
  });

  test("workerId 不存在 → throw", async () => {
    const mockQuery = async (_text: string) => ({ rows: [] });
    await expect(
      resolveSshCredentials("w-none", {}, { query: mockQuery as any }),
    ).rejects.toThrow(/not found/i);
  });
});

describe("connectSshForWorker", () => {
  test("happy path — resolve + decrypt + connect", async () => {
    const mockQuery = async (text: string) => {
      if (text.includes("FROM workers")) {
        return { rows: [{ ssh_target_host: "h", ssh_target_port: 22, ssh_user: "u", ssh_key_encrypted: "ENC", host_id: null }] };
      }
      return { rows: [] };
    };
    const mockDecrypt = async (s: string) => `decrypted(${s})`;
    const sshMock = { exec: async () => ({ stdout: "", stderr: "", exitCode: 0 }), close: () => {} } as any;
    const mockConnect = async (opts: any) => {
      if (opts.privateKey !== "decrypted(ENC)") throw new Error("decrypt not applied");
      return sshMock;
    };
    const { ssh, ownsSsh } = await connectSshForWorker("w1", {}, {
      query: mockQuery as any,
      decryptSshKey: mockDecrypt,
      connectRealSsh: mockConnect as any,
    });
    expect(ssh).toBe(sshMock);
    expect(ownsSsh).toBe(true);
  });

  test("decrypt 失败 → throw", async () => {
    const mockQuery = async (_text: string) => ({ rows: [{ ssh_target_host: "h", ssh_target_port: 22, ssh_user: "u", ssh_key_encrypted: "ENC", host_id: null }] });
    await expect(
      connectSshForWorker("w1", {}, {
        query: mockQuery as any,
        decryptSshKey: async () => { throw new Error("bad key"); },
        connectRealSsh: async () => { throw new Error("should not reach"); },
      }),
    ).rejects.toThrow(/failed to decrypt ssh key.*bad key/i);
  });

  test("connect 失败 → throw", async () => {
    const mockQuery = async (_text: string) => ({ rows: [{ ssh_target_host: "h", ssh_target_port: 22, ssh_user: "u", ssh_key_encrypted: "ENC", host_id: null }] });
    await expect(
      connectSshForWorker("w1", {}, {
        query: mockQuery as any,
        decryptSshKey: async (s) => `dec(${s})`,
        connectRealSsh: async () => { throw new Error("conn refused"); },
      }),
    ).rejects.toThrow(/conn refused/i);
  });
});

describe("decryptSshKey", () => {
  test("成功解密 — 透传 decryptString", async () => {
    // decryptString 是同步的；decryptSshKey 包装为 async + try/catch
    const result = await decryptSshKey(encryptString("hello"));
    expect(result).toBe("hello");
  });

  test("解密失败 — 包装错误消息", async () => {
    await expect(decryptSshKey("not-valid-base64-or-tag")).rejects.toThrow(/failed to decrypt ssh key:/i);
  });
});
```

注意 `decryptSshKey` test 用 `encryptString` 准备 fixture，需要在 import 加：

```typescript
import { encryptString } from "../../src/core/crypto";
```

- [ ] **Step 2: 跑测试验证 fail**

Run: `NODE_ENV=development bun test tests/domain/worker-ssh.test.ts`
Expected: FAIL（"module not found" — `src/domain/worker-ssh.ts` 还没创建）

- [ ] **Step 3: 写 src/domain/worker-ssh.ts**

```typescript
// Worker SSH 凭据解析 + 一站式连接（Plan 2.1 #10 提取）
//
// 设计：
// - resolveSshCredentials 是 pure DB lookup，返回加密 key（不 decrypt）
// - connectSshForWorker 封装 resolve + decrypt + connect
// - 所有函数支持 DI（query/decryptSshKey/connectRealSsh）用于 hermetic 测试
// - host_server fallback：workers 行 SSH 字段任一 null 时查 host_servers
//
// 用法：
//   const { ssh, ownsSsh } = await connectSshForWorker(workerId);
//   try { ... } finally { if (ownsSsh) ssh.close(); }

import type { SshExecutor } from "./ssh-executor.js";
import { connectRealSsh } from "./ssh-executor.js";
import { query as realQuery } from "../store/pg.js";
import { decryptString } from "../core/crypto.js";

export interface ResolvedSshCreds {
  host: string;
  port: number;
  user: string;
  encryptedKey: string;
  source: "worker" | "host_server";
}

export interface ResolveSshCredsOpts {
  hostServerId?: string;
}

export interface ResolveSshCredsDeps {
  query?: <T extends Record<string, unknown> = Record<string, unknown>>(
    text: string, params?: unknown[],
  ) => Promise<{ rows: T[] }>;
}

export interface ConnectSshForWorkerDeps {
  query?: <T extends Record<string, unknown> = Record<string, unknown>>(
    text: string, params?: unknown[],
  ) => Promise<{ rows: T[] }>;
  decryptSshKey?: (encrypted: string) => Promise<string>;
  connectRealSsh?: (opts: {
    host: string; port: number; username: string; privateKey: string;
  }) => Promise<SshExecutor>;
}

export interface ConnectResult {
  ssh: SshExecutor;
  ownsSsh: boolean;
}

// decryptSshKey 包装 — 从 worker-deployment.ts:555-561 迁出
// 保持 decryptString 同步原语 + 异步 try/catch 友好错误消息
export async function decryptSshKey(encrypted: string): Promise<string> {
  try {
    return decryptString(encrypted);
  } catch (err) {
    throw new Error(
      `failed to decrypt ssh key: ${err instanceof Error ? err.message : String(err)}`,
    );
  }
}

export async function resolveSshCredentials(
  workerId: string,
  opts: ResolveSshCredsOpts = {},
  deps: ResolveSshCredsDeps = {},
): Promise<ResolvedSshCreds> {
  const q = deps.query ?? realQuery;

  // 1. 读 workers 行
  const w = await q<{
    ssh_target_host: string | null;
    ssh_target_port: number | null;
    ssh_user: string | null;
    ssh_key_encrypted: string | null;
    host_id: string | null;
  }>(
    `SELECT ssh_target_host, ssh_target_port, ssh_user, ssh_key_encrypted, host_id
     FROM workers WHERE id = $1`,
    [workerId],
  );
  if (w.rows.length === 0) throw new Error(`worker ${workerId} not found`);
  const wRow = w.rows[0];

  let host = wRow.ssh_target_host;
  let port = wRow.ssh_target_port;
  let user = wRow.ssh_user;
  let encryptedKey = wRow.ssh_key_encrypted;
  let usedFallback = false;

  // 2. 若任一字段 null，尝试 host_server fallback
  const needsFallback = (!host || !port || !user || !encryptedKey);
  const hsId = opts.hostServerId ?? wRow.host_id;
  if (needsFallback && hsId) {
    const hs = await q<{
      ssh_target_host: string | null;
      ssh_target_port: number | null;
      ssh_user: string | null;
      ssh_key_encrypted: string | null;
    }>(
      `SELECT ssh_target_host, ssh_target_port, ssh_user, ssh_key_encrypted
       FROM host_servers WHERE id = $1`,
      [hsId],
    );
    if (hs.rows.length > 0) {
      const hsRow = hs.rows[0];
      // workers 显式值优先，host_server 仅覆盖 null
      host = host ?? hsRow.ssh_target_host;
      port = port ?? hsRow.ssh_target_port;
      user = user ?? hsRow.ssh_user;
      encryptedKey = encryptedKey ?? hsRow.ssh_key_encrypted;
      usedFallback = true;
    }
  }

  // 3. 仍任一 null → throw
  if (!host || !port || !user || !encryptedKey) {
    throw new Error(`no SSH credentials for worker ${workerId}`);
  }

  return {
    host,
    port,
    user,
    encryptedKey,
    source: usedFallback ? "host_server" : "worker",
  };
}

export async function connectSshForWorker(
  workerId: string,
  opts: ResolveSshCredsOpts = {},
  deps: ConnectSshForWorkerDeps = {},
): Promise<ConnectResult> {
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

- [ ] **Step 4: 跑测试验证 pass**

Run: `NODE_ENV=development bun test tests/domain/worker-ssh.test.ts`
Expected: `9 pass, 0 fail`

- [ ] **Step 5: 跑 tsc + 全套测试**

Run: `bunx tsc --noEmit && NODE_ENV=development bun test 2>&1 | tail -5`
Expected: tsc clean; 全套 182 pass（+9 新 test）

- [ ] **Step 6: Commit**

```bash
git add src/domain/worker-ssh.ts tests/domain/worker-ssh.test.ts
git commit -m "feat(hub): #10 SSH helper — resolveSshCredentials + connectSshForWorker + decryptSshKey 提取"
```

---

## Task 7: SSH helper 站点迁移（#10 新 API）+ deployWorkerStack 端口 + migrateWorker 端口（#9 剩余）

**Files:**
- Modify: `src/domain/worker-deployment.ts:305-442`（upgradeWorker SSH setup 替换）
- Modify: `src/domain/worker-deployment.ts:555-561`（删除本地 decryptSshKey helper，改 import）
- Modify: `src/domain/worker-deployment.ts:711-828`（deployWorkerStack SSH setup 替换 + 加端口读取）
- Modify: `src/domain/worker-deployment.ts:852-950`（deleteWorkerStack SSH setup 替换）
- Modify: `scripts/migrate-workers-to-b.ts:125-182`（migrateWorker SSH setup 替换 + 加端口读取）

**Interfaces:**
- Consumes (from Task 6): `connectSshForWorker(workerId, opts, deps)` 返回 `{ssh, ownsSsh}`；`decryptSshKey(encrypted)` 返回 `Promise<string>`
- Produces: 无新接口；现有 deployWorkerStack/deleteWorkerStack/upgradeWorker/migrateWorker 签名不变

**背景**：5 个站点（4 在 worker-deployment.ts + 1 在 migrate-workers-to-b.ts）各自实现"读 workers 行 → 可选 host_server fallback → decrypt → connect"。Task 6 提取的 helper 已就绪，本 task 把所有站点迁移到 helper。同时 #9 deployWorkerStack 和 migrateWorker 端口读取一并完成（这些代码已经在改，避免重复 commit）。

**关键约束**：
- upgradeWorker 当前用 `deps.connectRealSsh ?? connectRealSsh` + workers-only（无 fallback）— 迁移到 helper 后**新增** host_server fallback（behavior change，但与其它站点对齐）
- deployWorkerStack/deleteWorkerStack 已有 fallback — 迁移只是删除内部 fallback 块
- migrateWorker 当前用 `deps.decryptString ?? decryptString` 直接调（不是 `decryptSshKey` wrapper）— 迁移后统一用 wrapper
- 所有 DI 接口（UpgradeWorkerDeps/WorkerStackDeps/MigrateWorkerDeps）保留兼容

- [ ] **Step 1: 改 worker-deployment.ts imports**

在 `src/domain/worker-deployment.ts` 顶部 import 块加（替换现有 `decryptSshKey` 内部定义）：

```typescript
import { connectSshForWorker, decryptSshKey } from "./worker-ssh.js";
```

注意：`connectRealSsh` 已 import；`decryptSshKey` 之前在文件内定义，现在从 worker-ssh.js import。

- [ ] **Step 2: 删除本地 decryptSshKey 定义**

删除 `src/domain/worker-deployment.ts:553-562` 的本地 `decryptSshKey` 函数（已迁出到 worker-ssh.ts）。同时删除 `import { decryptString } from "../core/crypto.js"` 中 decryptString 的 import（如果只用于 decryptSshKey，删除整行；如果其他地方还用，保留）。

需要先 grep 确认 `decryptString` 在 worker-deployment.ts 的其他使用：

```bash
grep -n "decryptString" src/domain/worker-deployment.ts
```

如果只在 decryptSshKey helper 内使用 → 删除 import；否则保留。

- [ ] **Step 3: 改 upgradeWorker SSH setup（L351-396）**

`src/domain/worker-deployment.ts:351-396` 当前结构：

```typescript
    // ─── 3. decrypt key ───
    const privateKey = await decryptKey(row.ssh_key_encrypted);

    // ─── 4. backup execution (SSH + executeWorkerBackup) ───
    if (!skipBackup && backupId) {
      let ssh: SshExecutor | null = null;
      try {
        ssh = await connect({...});  // workers-only
        const result = await runBackup(ssh, {...});
      } finally { if (ssh) try { ssh.close(); } catch {} }
    }
```

改为（用 connectSshForWorker 统一 SSH 凭据源 + host_server fallback）：

```typescript
    // ─── 3. SSH setup (用 helper 统一) ───
    const { ssh, ownsSsh } = await (deps.connectSshForWorker ?? connectSshForWorker)(
      workerId, {}, deps,
    );

    // ─── 4. backup execution ───
    if (!skipBackup && backupId) {
      try {
        const result = await runBackup(ssh, {
          workerId, backupId, workerImageTag: fromTag,
          hubBackupDir: backupCfg.storageDir,
          retentionDays: backupCfg.retentionDays,
        });
        if (!result.success) { /* mark backup failed, abort */ }
      } finally {
        // backup 不关 SSH — deployWorker 还要用（如果 backup 失败已经 return 了）
      }
    }
```

需要在 `UpgradeWorkerDeps` interface 加可选 `connectSshForWorker`:

```typescript
export interface UpgradeWorkerDeps {
  // ... existing fields ...
  connectSshForWorker?: typeof connectSshForWorker;
}
```

注意原代码 `deployWorker` 是单独 SSH 会话（在 deployWorker 内部开 ssh2.Client），迁移后仍保持 — `upgradeWorker` 用 helper 开 SSH #1 给 backup 用，`deployWorker` 内部仍开自己的 SSH #2。这是 Plan 2.2 之前就有的行为（不是本 plan 引入的），保留。

- [ ] **Step 4: 删除 upgradeWorker 末尾的 ssh.close()**

`src/domain/worker-deployment.ts` L392-396 原本在 backup finally 里 close。改为：backup 块不再 close，统一在 upgradeWorker 函数末尾的 finally 中 close。

修改 upgradeWorker 末尾（L423-441 附近）：

```typescript
    // ─── 5. deployWorker call ───
    let result: DeployResult;
    try {
      result = await deploy({...});
    } finally {
      if (ownsSsh) try { ssh.close(); } catch {}
    }
    // ─── 6. link backup ↔ deploy_job, return ───
```

（把 `if (ownsSsh) ssh.close()` 移到 upgradeWorker 的最外层 finally）

- [ ] **Step 5: 改 deployWorkerStack SSH setup（L742-782）+ 加端口读取**

`src/domain/worker-deployment.ts:742-782` 当前结构（host_server fallback + decrypt + connect）。替换为：

```typescript
    // ─── 1. SSH setup (用 helper) ───
    const { ssh, ownsSsh } = await (deps.connectSshForWorker ?? connectSshForWorker)(
      opts.workerId,
      { hostServerId: opts.hostServerId },
      { query: q, decryptSshKey: deps.decryptSshKey, connectRealSsh: deps.connectRealSsh },
    );

    // ─── 2. 读 host_port ───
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

    try {
      addLog("info", `ensuring network da-net-${opts.workerId}`);
      await ensureWorkerNetwork(ssh, opts.workerId);
      // ...
      return await deploy({
        // ...
        containerPort,
        // ...
      });
    } finally {
      if (ownsSsh) { try { ssh.close(); } catch {} }
    }
```

需要在 `WorkerStackDeps` interface 加 `connectSshForWorker?`:

```typescript
export interface WorkerStackDeps {
  // ... existing fields ...
  connectSshForWorker?: typeof connectSshForWorker;
}
```

- [ ] **Step 6: 改 deleteWorkerStack SSH setup（L878-933）**

类似 Step 5 — 把 host_server fallback + decrypt + connect 替换为 `connectSshForWorker`。

- [ ] **Step 7: 改 migrateWorker SSH setup（migrate-workers-to-b.ts:152-182）+ 加端口读取**

`scripts/migrate-workers-to-b.ts:152-182` 当前结构。替换为：

```typescript
    // ─── SSH setup (用 helper) ───
    const { ssh, ownsSsh } = await (deps.connectSshForWorker ?? connectSshForWorker)(
      workerId, {},
      {
        query: q as any,
        decryptSshKey: deps.decryptString
          ? async (s) => deps.decryptString!(s)  // 兼容旧 DI 名
          : undefined,
        connectRealSsh: deps.connectRealSsh,
      },
    );
```

并在 L272 附近加端口读取：

```typescript
    // ─── 读老容器 port mapping ───
    const inspectR = await ssh.exec(
      `docker inspect ${oldName} --format '{{range \$k, \$v := .NetworkSettings.Ports}}{{range \$p := \$v}}{{\$p.HostPort}}{{end}}{{end}}' 2>/dev/null || echo 21000`,
    );
    const oldPort = parseInt(inspectR.stdout.trim(), 10) || 21000;
    const portFlag = `-p ${oldPort}:${oldPort}`;

    // 同时 UPDATE workers SET host_port = oldPort（保留端口）
    await q(`UPDATE workers SET host_port = $2 WHERE id = $1`, [workerId, oldPort]);
```

注意 shell escape：`${oldName}` 已校验为合法容器名（不是用户输入），`${oldPort}` 是 parseInt 后的数字，无 escape 风险。

需要在 `MigrateWorkerDeps` interface 加 `connectSshForWorker?`:

```typescript
export interface MigrateWorkerDeps {
  // ... existing fields ...
  connectSshForWorker?: typeof connectSshForWorker;
}
```

- [ ] **Step 8: 跑 tsc + 全套测试**

Run: `bunx tsc --noEmit && NODE_ENV=development bun test 2>&1 | tail -10`
Expected: tsc clean; 全套 182 pass（无新 test，仅重构）

如果某个测试 fail，可能是 mock 签名变化 — 检查 `worker-deployment-stack.test.ts`、`worker-stop-cleanup.test.ts`、`migrate-workers-to-b.test.ts` 是否需要更新 DI mock。

- [ ] **Step 9: 修复任何因签名变化的现有测试**

如果 `worker-deployment-stack.test.ts` 或 `migrate-workers-to-b.test.ts` 的 DI mock fail，更新它们用 `connectSshForWorker` 替代 `connectRealSsh`。

具体修复策略：测试当前用 `connectRealSsh: async () => mockSsh` 注入 SSH mock；改为 `connectSshForWorker: async () => ({ ssh: mockSsh, ownsSsh: false })`。注意 `ownsSsh: false` 让 helper 不在 finally 关闭，保留测试现有行为（mock SSH 不可 close）。

- [ ] **Step 10: Commit**

```bash
git add src/domain/worker-deployment.ts scripts/migrate-workers-to-b.ts tests/domain/worker-deployment-stack.test.ts tests/scripts/migrate-workers-to-b.test.ts
git commit -m "refactor(hub): #10+#9 — 5 站点迁到 connectSshForWorker + deployWorkerStack/migrateWorker 读 host_port"
```

---

## Task 8: stopWorker 老 API 迁移（#10 老 API）

**Files:**
- Modify: `src/domain/worker-deployment.ts:444-491`（stopWorker）

**Interfaces:**
- Consumes (from Task 6): `connectSshForWorker(workerId) → {ssh, ownsSsh}`
- Produces: 无（stopWorker 签名不变）

**背景**：`stopWorker` 当前用 `ssh2.Client` + `connectSsh` + `execRemote`（老 API）。其它站点已迁到 `SshExecutor.exec`。这是唯一剩余的老 API 站点。命令字符串本身（`docker stop da-app-<id>` / `docker stop da-<id12>`）保持不变，只换连接 + 执行机制。

注意 `restartWorker`（L493-500）和 `rollbackWorker`（L509-551）**不直接用 SSH** — 它们委托给 `stopWorker` 和 `upgradeWorker`，本 task 不需要单独修改。

- [ ] **Step 1: 写失败测试 — stopWorker 用 SshExecutor**

`tests/domain/worker-stop-cleanup.test.ts` 已存在（覆盖 stopWorker + deleteWorkerStack）。检查它的现有 mock pattern。

跑现有测试基线：
```bash
NODE_ENV=development bun test tests/domain/worker-stop-cleanup.test.ts
```

预期：当前 pass（旧 API 工作）。本 task 改 stopWorker 后，这些测试**应该仍 pass**（命令字符串不变），只是底层 SSH 实现换了。如果 fail，说明 mock pattern 需要更新。

- [ ] **Step 2: 改 stopWorker L444-491**

`src/domain/worker-deployment.ts:444-491` 替换为：

```typescript
export async function stopWorker(workerId: string, initiatedBy: string): Promise<DeployResult> {
  const jobId = `dpl_${randomUUID().replace(/-/g, "")}`;
  const logs: DeployResult["logs"] = [];
  const addLog = (level: "info" | "warn" | "error", msg: string) =>
    logs.push({ ts: new Date().toISOString(), level, msg });

  await query(
    `INSERT INTO deploy_jobs (id, worker_id, action, status, started_at, initiated_by)
     VALUES ($1, $2, 'stop', 'running', NOW(), $3)`,
    [jobId, workerId, initiatedBy],
  );

  try {
    // ─── SSH setup (用 helper，与其它站点统一) ───
    const { ssh, ownsSsh } = await connectSshForWorker(workerId);
    addLog("info", "ssh connected");

    try {
      // 双名兼容：新 da-app-<fullId> + 老 da-<slice12>
      const containerNameNew = `da-app-${workerId}`;
      const containerNameLegacy = `da-${workerId.slice(0, 12)}`;

      // 尝试新名 first
      let r = await ssh.exec(`docker stop ${containerNameNew} 2>/dev/null`);
      if (r.exitCode !== 0) {
        // fallback 到老名
        r = await ssh.exec(`docker stop ${containerNameLegacy} 2>/dev/null`);
      }
      if (r.exitCode !== 0) {
        throw new Error(`container not found (tried ${containerNameNew} and ${containerNameLegacy})`);
      }
      addLog("info", `container stopped`);

      await query(`UPDATE workers SET status = 'offline' WHERE id = $1`, [workerId]);
      await query(
        `UPDATE deploy_jobs SET status = 'success', completed_at = NOW(), logs = $2::jsonb WHERE id = $1`,
        [jobId, JSON.stringify(logs)],
      );
      return { jobId, success: true, logs };
    } finally {
      if (ownsSsh) try { ssh.close(); } catch {}
    }
  } catch (err) {
    const msg = err instanceof Error ? err.message : String(err);
    addLog("error", msg);
    await query(
      `UPDATE deploy_jobs SET status = 'failed', completed_at = NOW(), logs = $2::jsonb, error = $3 WHERE id = $1`,
      [jobId, JSON.stringify(logs), msg],
    );
    return { jobId, success: false, error: msg, logs };
  }
}
```

注意：移除了 `const conn = new Client()` / `await connectSsh(conn, ...)` / `await execRemote(conn, ...)` / `conn.end()`。改用 `ssh.exec()` 直接返回 `{stdout, stderr, exitCode}`。

**行为对比**：
- 原 stopWorker：只 stop `da-${workerId.slice(0, 12)}`（老命名）
- 新 stopWorker：先试 `da-app-${workerId}`（B-mode 新名），失败 fallback `da-${workerId.slice(0, 12)}`（老名兼容）
- 这是 **behavior improvement** — B-mode worker 现在能正确停

- [ ] **Step 3: 删除不再使用的 imports**

`worker-deployment.ts` 顶部，如果 `Client`、`connectSsh`、`execRemote` 不再被任何其它函数使用（grep 确认），删除它们的 import：

```bash
grep -n "new Client\|connectSsh\|execRemote" src/domain/worker-deployment.ts
```

如果输出仅在删除的 stopWorker 块内 → 删除 import 语句（通常在 `import { Client } from "ssh2"` 这类行）。

- [ ] **Step 4: 跑 tsc + 全套测试**

Run: `bunx tsc --noEmit && NODE_ENV=development bun test 2>&1 | tail -10`
Expected: tsc clean; 全套测试 pass

如果 `worker-stop-cleanup.test.ts` fail：
- 检查现有 mock：是否注入 `connectSshForWorker`？还是仍尝试 mock `connectSsh`？
- 更新 mock：`connectSshForWorker: async () => ({ ssh: mockSsh, ownsSsh: false })`
- 命令字符串需要从 `docker stop da-${workerId.slice(0, 12)}` 改为 `docker stop da-app-${workerId}`（先试新名）+ 老名 fallback

- [ ] **Step 5: Commit**

```bash
git add src/domain/worker-deployment.ts tests/domain/worker-stop-cleanup.test.ts
git commit -m "refactor(hub): #10 stopWorker 从 ssh2.Client 迁到 SshExecutor + 双名兼容"
```

---

## Task 9: POST /deploy 切换到 deployWorkerStack（#11）

**Files:**
- Modify: `src/server/routes/workers.ts:447-470`（fire-and-forget 块）

**Interfaces:**
- Consumes (from earlier tasks): `deployWorkerStack(opts: WorkerStackOpts, deps?: WorkerStackDeps)` 已存在
- Produces: 无

**背景**：`POST /deploy` 当前 fire-and-forget 调 `deployWorker`（只拉应用容器）。切换到 `deployWorkerStack`（拉网络+PG+应用容器完整 B-mode 堆栈）。`deployWorkerStack` 内部用 Task 7 的 helper + 端口读取，外部 caller 不需要传 SSH 凭据。

- [ ] **Step 1: 改 routes/workers.ts L447-470 fire-and-forget 块**

`src/server/routes/workers.ts:447-470` 当前：

```typescript
    deployWorker({
      workerId,
      sshHost, sshPort, sshUser,
      sshPrivateKeyPem: sshKeyPem,
      imageTag: body.image_tag,
      source: body.source || "hub_stream",
      hubBaseUrl,
      containerName: body.container_name || `da-${workerId.slice(0, 12)}`,
      containerPort: 21000,
      envVars: { DA_AUTH_MODE: "hub", DA_HUB_URL: hubBaseUrl, DA_JOIN_TOKEN: joinToken.token,
                DA_ORG_ID: body.organization_id, ...conditional limits..., ...(body.env_vars||{}) },
      volumeMounts: body.volume_mounts || [`da-data-${workerId.slice(0, 12)}:/app/data`],
      initiatedBy: c.get("userId"),
    }).catch((err) => console.error("[deploy] async error:", err));
```

替换为：

```typescript
    deployWorkerStack({
      workerId,
      imageTag: body.image_tag,
      initiatedBy: c.get("userId"),
      hostServerId: hostServerId ?? undefined,
    }).catch((err) => console.error("[deploy] async error:", err));
```

`deployWorkerStack` 内部：
- 用 Task 7 的 helper 解析 SSH 凭据（自动 host_server fallback）
- 用 Task 7 加的端口读取拿 containerPort
- `ensureWorkerNetwork` + `ensurePgCredentials` + `ensurePgContainer` 拉 B-mode 堆栈
- 调 `deployWorker` 时自动设 PG_* env vars（worker-deployment.ts L798-805）

**保留**：上面这一段插入到现有 fire-and-forget 块的位置。前面的 INSERT workers 行（L424-443）和后面的 return（L471+）不动。

- [ ] **Step 2: 更新 import**

确认 `deployWorkerStack` 已在 `routes/workers.ts` 顶部 import：

```bash
grep -n "deployWorkerStack" src/server/routes/workers.ts
```

如果只有即将添加的调用，没有 import → 加：

```typescript
import { deployWorkerStack } from "../../domain/worker-deployment.js";
```

（同位置加 `deployWorker` 旁边）

- [ ] **Step 3: 检查 hubBaseUrl / joinToken 等变量是否还有其他引用**

L453-456 计算 `hubBaseUrl` 和 `joinToken.token` 等，原本传给 deployWorker。切换后 deployWorkerStack 不需要这些（PG_* env 在 worker-deployment.ts 内部算）。但如果 `joinToken` 还在其他地方用（比如 return 给客户端）→ 保留计算。

```bash
grep -n "hubBaseUrl\|joinToken" src/server/routes/workers.ts
```

如果 `hubBaseUrl` 和 `joinToken` 仅用于被删除的 deployWorker 调用 → 可以一并删除计算（YAGNI）。但更安全是先保留（避免破坏 return 块）。本 plan 保守保留。

- [ ] **Step 4: 跑 tsc + 全套测试**

Run: `bunx tsc --noEmit && NODE_ENV=development bun test 2>&1 | tail -10`
Expected: tsc clean; 全套测试 pass（无新 test）

如果 tsc 报 `hubBaseUrl` / `joinToken` 等未使用变量警告（取决于 noUnusedLocals 设置）→ 删除这些计算（用 grep 确认没其它引用）。

- [ ] **Step 5: 跑 e2e 手动验证**

```bash
# 启动 hub（确保 PG + hub server 运行）
NODE_ENV=development bun run src/main.ts &

# 用 curl 调 POST /deploy 创建一个 test worker（替换 <token> 和 <org_id>）
curl -X POST http://localhost:22000/api/v1/workers/deploy \
  -H "Authorization: Bearer <token>" \
  -H "Content-Type: application/json" \
  -d '{
    "host_server_id": "<existing-host-server-id>",
    "organization_id": "<existing-org-id>",
    "image_tag": "da-personal-core:0.7.7",
    "assigned_user_id": "test-user"
  }'

# 验证（在 host 上）：
# 1. workers 行写入（host_port 非 null）
# 2. da-net-<workerId> 网络创建
# 3. da-pg-<workerId> PG 容器 healthy
# 4. da-app-<workerId> 应用容器 /api/health 200
# 5. workers.da_url 端口与 host_port 一致
```

如果 e2e fail，回滚这一 commit（`git revert HEAD`）并诊断。

- [ ] **Step 6: Commit**

```bash
git add src/server/routes/workers.ts
git commit -m "feat(hub): #11 POST /deploy 切到 deployWorkerStack — 新 worker 默认 B-mode 完整堆栈"
```

---

## 全 Plan 验收（所有 task 完成后）

- [ ] **Final verification**

```bash
# 全套测试
NODE_ENV=development bun test 2>&1 | tail -5
# 期望：≥182 pass（基线 169 + Task 1/2/3/4/6 共 +13 新 test）/ 1 skip / 8 pre-existing fail

# tsc
bunx tsc --noEmit
# 期望：clean

# git log 看 commit 序列
git log --oneline 64067f8..HEAD
# 期望：9 个 task commit + 1-2 个 spec/plan docs commit
```

- [ ] **更新 progress.md ledger**

在 `.superpowers/sdd/progress.md` 末尾追加新的 "Plan 2.1 Follow-ups COMPLETE" 块，记录：
- 9 个 task commits
- 新增测试数（13）
- 关键设计决策（保守切换 #11、宽提取 #10、内部读 #9）
- 后续 follow-up（如果有）：备份恢复（Plan 2.3）会消费 pushFile 覆盖（#3 wontfix 解决）

- [ ] **可选：bump version 0.7.7 → 0.7.8**

如果用户希望发布，按 Plan 2.2 的版本号模式 bump。否则保留 0.7.7（这批改动属于 unreleased）。

---

## Spec coverage 自检

| Spec Section | Plan Task | 状态 |
|--------------|-----------|------|
| #1 T1 idempotency | Task 1 Step 1 | ✅ |
| #2 T1 data_type | Task 1 Step 2 | ✅ |
| #3 T2 pushFile | (wontfix) | ✅ 标记 wontfix |
| #4 T3 generatePgCredentials | Task 2 Step 4-5 | ✅ |
| #5 T3 loadPgCredentials 非空 | Task 2 Step 3 | ✅ |
| #6 T4 worker-network regex | Task 3 Step 3 | ✅ |
| #7 T4 ensureWorkerNetwork error test | Task 3 Step 1 (test) | ✅ |
| #8 T5 orgId regex | Task 4 Step 3 | ✅ |
| #9 端口 | Task 5 + Task 7 (Step 5, 7) | ✅ |
| #10 SSH helper | Task 6 + Task 7 + Task 8 | ✅ |
| #11 deployWorkerStack 切换 | Task 9 | ✅ |

全部覆盖。
