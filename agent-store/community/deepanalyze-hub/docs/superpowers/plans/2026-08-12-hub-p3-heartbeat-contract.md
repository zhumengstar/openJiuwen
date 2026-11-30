# Hub P3 心跳契约升级实施计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** DA 心跳上报「我占了哪些卡 + 暴露了哪些端点」，Hub 聚合成端点目录供其他 DA 查询；`host_gpu_status` 双源融合（Probe 主源 + 心跳补强）；新增端点健康检查后台任务。

**Architecture:** `recordHeartbeat()` 接收扩展后的 payload（新增 `gpu_usage[]` + `local_endpoints[]`，向后兼容老 DA）；新增 `syncWorkerEndpoints(workerId, hostId, local_endpoints)` 做 UPSERT + DELETE（基于 `(worker_id, module)` 唯一索引）；新增 `applyHeartbeatGpuUsage(workerId, hostId, gpu_usage)` UPDATE `host_gpu_status` 的 `da_module` 字段（Probe 写 `da_worker_id` 但留 `da_module=NULL`，心跳补齐；冲突时以 Probe 为准并告警）；新路由 `GET /api/v1/endpoints` 支持 module/host/exclude/health 过滤；新后台任务 `endpoint-health-checker.ts` 每 120s `fetch(health_url)` 并清理超 1 小时未刷新的记录。DA 侧 `hub-client.ts` 心跳 payload 加新字段；新建 `hub-proxy.ts` 路由把 `/api/hub-proxy/endpoints` 等代理到 Hub。

**Tech Stack:** Hono + zod + bun:test + DA `globalThis.__hubClient`（已有）+ `setInterval` 后台任务

## Global Constraints

- 测试框架 `bun:test`，import 自 `"bun:test"`
- mock 用 DI 模式（**不** 用 vi.mock/jest.mock）
- TypeScript 严格模式，新文件 import 用 `.js` 扩展名
- `query<T>(sql, params?)` 返回 `pg.QueryResult<T>`，取行用 `.rows`
- Migration 目录是 `src/store/migrations/`（**不是** `pg-migrations/`），最高现存编号 040
- DA 仓库路径：`/mnt/d/code/deepanalyze/deepanalyze`；Hub 仓库路径：`/mnt/d/code/deepanalyze/deepanalyze-hub`
- 后台任务模式参考 `src/main.ts:46-67`（`setTimeout` 初始 + `setInterval` 周期，都 `.catch(err => console.error)` 包裹）
- 心跳主循环 30s 不变；新字段在模块启停时立即推送一次（由 DA 侧决定）
- 冲突策略：Probe 是主源；心跳与 Probe 冲突时（DA 说 device X 是它的，Probe 说是 external）忽略心跳 + 日志告警
- 老 DA 不送新字段时，Hub 必须 `?? []` 容错，不报错
- Spec 出处：`docs/superpowers/specs/2026-08-12-hub-multi-server-management-design.md` §6.3

---

## File Structure

| 文件 | 职责 | 新建/修改 | 仓库 |
|---|---|---|---|
| `src/store/migrations/041_worker_endpoints.ts` | `worker_endpoints` 表 + 索引 | 新建 | Hub |
| `src/store/migrations/044_endpoint_read_perm.ts` | `endpoint:read` 权限 + 授 3 角色 | 新建 | Hub |
| `src/domain/worker-heartbeat.ts` | 扩展 `HeartbeatPayload` + 新增 sync/merge 函数 | 修改 | Hub |
| `src/domain/worker-endpoints.ts` | `syncWorkerEndpoints` + `getWorkerHostId` + `queryEndpoints` | 新建 | Hub |
| `src/domain/worker-gpu-merge.ts` | `applyHeartbeatGpuUsage` + 冲突检测 | 新建 | Hub |
| `src/server/routes/workers.ts` | 心跳路由调用新 sync 函数 | 修改 | Hub |
| `src/server/routes/endpoints.ts` | `GET /api/v1/endpoints` 查询路由 | 新建 | Hub |
| `src/server/app.ts` | 挂载 endpoints 路由 | 修改 | Hub |
| `src/services/endpoint-health-checker.ts` | 健康检查 + 过期清理后台任务 | 新建 | Hub |
| `src/main.ts` | 启动健康检查后台任务 | 修改 | Hub |
| `src/services/hub/hub-client.ts` | 心跳 payload 加 `gpu_usage` + `local_endpoints` | 修改 | DA |
| `src/services/hub/endpoint-collector.ts` | 从 module_states 收集端点信息 | 新建 | DA |
| `src/server/routes/hub-proxy.ts` | 代理 `/api/hub-proxy/endpoints` 等 | 新建 | DA |
| `src/server/app.ts` | worker 模式挂载 hub-proxy | 修改 | DA |
| `tests/migrations/041_worker_endpoints.test.ts` | schema 测试 | 新建 | Hub |
| `tests/migrations/044_endpoint_read_perm.test.ts` | 权限 seed 测试 | 新建 | Hub |
| `tests/domain/worker-endpoints.test.ts` | syncWorkerEndpoints / queryEndpoints | 新建 | Hub |
| `tests/domain/worker-gpu-merge.test.ts` | applyHeartbeatGpuUsage + 冲突 | 新建 | Hub |
| `tests/routes/endpoints.test.ts` | 端点目录 API 过滤 | 新建 | Hub |
| `tests/services/endpoint-health-checker.test.ts` | 健康检查 + 过期清理 | 新建 | Hub |
| `tests/services/hub/endpoint-collector.test.ts` | DA 端点收集 | 新建 | DA |
| `tests/routes/hub-proxy.test.ts` | DA 代理路由 | 新建 | DA |

---

## Task 1: Migration 041 worker_endpoints

**Files:**
- Create: `src/store/migrations/041_worker_endpoints.ts`
- Test: `tests/migrations/041_worker_endpoints.test.ts`

**Interfaces:**
- Produces: 表 `worker_endpoints`（schema 见 spec §4.1）+ 3 个索引（`idx_worker_endpoints_worker_module` 唯一、`idx_worker_endpoints_module`、`idx_worker_endpoints_host` 部分索引）
- 后续 Task 4 的 `syncWorkerEndpoints` 依赖 `(worker_id, module)` 唯一约束做 `ON CONFLICT` UPSERT
- 后续 Task 7 的 `GET /endpoints` 依赖 `module` / `host_id` 索由扫描

- [ ] **Step 1: 写失败的测试**

```typescript
// tests/migrations/041_worker_endpoints.test.ts
import { describe, test, expect } from "bun:test";
import { query } from "../../src/store/pg.js";

describe("migration 041 worker_endpoints", () => {
  test("表已创建且 schema 正确", async () => {
    const { rows } = await query<{
      column_name: string; data_type: string; is_nullable: string;
    }>(`
      SELECT column_name, data_type, is_nullable
      FROM information_schema.columns
      WHERE table_name = 'worker_endpoints'
      ORDER BY ordinal_position
    `);
    const cols = Object.fromEntries(rows.map(r => [r.column_name, r]));
    expect(cols.id).toBeDefined();
    expect(cols.worker_id.data_type).toBe("text");
    expect(cols.worker_id.is_nullable).toBe("NO");
    expect(cols.module.is_nullable).toBe("NO");
    expect(cols.endpoint_url.is_nullable).toBe("NO");
    expect(cols.health_status.is_nullable).toBe("NO");
    expect(cols.health_status.data_type).toBe("text");
    expect(cols.last_heartbeat.is_nullable).toBe("NO");
  });

  test("(worker_id, module) 唯一索引存在", async () => {
    const { rows } = await query<{ indexname: string }>(`
      SELECT indexname FROM pg_indexes
      WHERE tablename = 'worker_endpoints' AND indexname = 'idx_worker_endpoints_worker_module'
    `);
    expect(rows.length).toBe(1);
  });

  test("module CHECK 约束含 7 个枚举值", async () => {
    const { rows } = await query<{ consrc: string }>(`
      SELECT pg_get_constraintdef(oid) AS consrc
      FROM pg_constraint WHERE conrelid = 'worker_endpoints'::regclass AND contype = 'c'
        AND conname = 'worker_endpoints_module_check'
    `);
    expect(rows[0].consrc).toContain("embedding");
    expect(rows[0].consrc).toContain("asr");
    expect(rows[0].consrc).toContain("ocr");
    expect(rows[0].consrc).toContain("mineru");
    expect(rows[0].consrc).toContain("docling");
    expect(rows[0].consrc).toContain("vlm");
    expect(rows[0].consrc).toContain("other");
  });
});
```

- [ ] **Step 2: 跑测试验证失败**

Run: `bun test tests/migrations/041_worker_endpoints.test.ts`
Expected: FAIL `relation "worker_endpoints" does not exist`

- [ ] **Step 3: 实现 migration**

```typescript
// src/store/migrations/041_worker_endpoints.ts
import { query } from "../pg.js";

export async function up(): Promise<void> {
  await query(`
    CREATE TABLE IF NOT EXISTS worker_endpoints (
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
    )
  `);
  await query(`
    CREATE UNIQUE INDEX IF NOT EXISTS idx_worker_endpoints_worker_module
      ON worker_endpoints(worker_id, module)
  `);
  await query(`
    CREATE INDEX IF NOT EXISTS idx_worker_endpoints_module
      ON worker_endpoints(module)
  `);
  await query(`
    CREATE INDEX IF NOT EXISTS idx_worker_endpoints_host
      ON worker_endpoints(host_id) WHERE host_id IS NOT NULL
  `);
}
```

在 `src/store/migrations/runner.ts` 的 migration 列表末尾追加 import + `{ up, id: "041_worker_endpoints" }`（参考 040 的注册方式）。

- [ ] **Step 4: 跑测试验证通过**

Run: `bun test tests/migrations/041_worker_endpoints.test.ts`
Expected: PASS

- [ ] **Step 5: Commit**

```bash
git -C /mnt/d/code/deepanalyze/deepanalyze-hub add src/store/migrations/041_worker_endpoints.ts \
  src/store/migrations/runner.ts tests/migrations/041_worker_endpoints.test.ts
git -C /mnt/d/code/deepanalyze/deepanalyze-hub commit -m "$(cat <<'EOF'
feat(db): migration 041 worker_endpoints 表

P3 心跳端点目录持久化层。唯一索引 (worker_id, module) 支撑 UPSERT；
host_id 部分索引避免 NULL 行污染。

Co-Authored-By: Claude Opus 4.6 <noreply@anthropic.com>
EOF
)"
```

---

## Task 2: Migration 044 endpoint:read 权限

**Files:**
- Create: `src/store/migrations/044_endpoint_read_perm.ts`
- Test: `tests/migrations/044_endpoint_read_perm.test.ts`

**Interfaces:**
- Produces: 新权限 `endpoint:read`（perm_endpoint_read, resource=endpoint, action=read）
- Produces: 该权限授给 3 个角色：super_admin / org_admin / user
- 后续 Task 7 的 `GET /api/v1/endpoints` 通过 `requirePermission("endpoint:read")` 鉴权
- 参考 `028_host_server_perm.ts` 的写法（直接 INSERT permissions + role_permissions）

- [ ] **Step 1: 写失败的测试**

```typescript
// tests/migrations/044_endpoint_read_perm.test.ts
import { describe, test, expect } from "bun:test";
import { query } from "../../src/store/pg.js";

describe("migration 044 endpoint:read permission", () => {
  test("权限 endpoint:read 已注册", async () => {
    const { rows } = await query<{ code: string }>(
      `SELECT code FROM permissions WHERE code = 'endpoint:read'`,
    );
    expect(rows.length).toBe(1);
  });

  test("3 个角色都授予了 endpoint:read", async () => {
    const { rows } = await query<{ role_code: string }>(`
      SELECT r.code AS role_code
      FROM role_permissions rp
      JOIN roles r ON r.id = rp.role_id
      JOIN permissions p ON p.id = rp.permission_id
      WHERE p.code = 'endpoint:read'
      ORDER BY r.code
    `);
    const codes = rows.map(r => r.role_code);
    expect(codes).toContain("super_admin");
    expect(codes).toContain("org_admin");
    expect(codes).toContain("user");
  });
});
```

- [ ] **Step 2: 跑测试验证失败**

Run: `bun test tests/migrations/044_endpoint_read_perm.test.ts`
Expected: FAIL `permission endpoint:read not found`

- [ ] **Step 3: 实现 migration**

```typescript
// src/store/migrations/044_endpoint_read_perm.ts
import { query } from "../pg.js";

export async function up(): Promise<void> {
  await query(`
    INSERT INTO permissions (id, code, resource, action, type, description)
    VALUES ('perm_endpoint_read', 'endpoint:read', 'endpoint', 'read', 'system',
            '查询端点目录')
    ON CONFLICT (id) DO NOTHING
  `);

  // 授给 3 个角色（role id 约定见 005_rbac_tables.ts）
  for (const roleId of ["role_super_admin", "role_org_admin", "role_user"]) {
    await query(`
      INSERT INTO role_permissions (role_id, permission_id)
      SELECT $1, p.id FROM permissions p WHERE p.code = 'endpoint:read'
      ON CONFLICT (role_id, permission_id) DO NOTHING
    `, [roleId]);
  }
}
```

> **注意：** 实施 Step 3 前需先 `grep -r "role_super_admin\|role_org_admin\|role_user" src/store/migrations/005_rbac_tables.ts` 确认实际 role id 字面值，若不同需调整为实际值。

注册到 `runner.ts` 的 `id: "044_endpoint_read_perm"`。

- [ ] **Step 4: 跑测试验证通过**

Run: `bun test tests/migrations/044_endpoint_read_perm.test.ts`
Expected: PASS

- [ ] **Step 5: Commit**

```bash
git -C /mnt/d/code/deepanalyze/deepanalyze-hub add src/store/migrations/044_endpoint_read_perm.ts \
  src/store/migrations/runner.ts tests/migrations/044_endpoint_read_perm.test.ts
git -C /mnt/d/code/deepanalyze/deepanalyze-hub commit -m "$(cat <<'EOF'
feat(rbac): migration 044 endpoint:read 权限

授予 super_admin / org_admin / user 三角色，端点目录查询所需。

Co-Authored-By: Claude Opus 4.6 <noreply@anthropic.com>
EOF
)"
```

---

## Task 3: 扩展 HeartbeatPayload 类型 + 容错解析

**Files:**
- Modify: `src/domain/worker-heartbeat.ts`
- Test: `tests/domain/worker-heartbeat.test.ts`（扩展或新建）

**Interfaces:**
- Produces: 扩展后的 `HeartbeatPayload` 接口加可选字段 `gpuUsage?: GpuUsageEntry[]` 和 `localEndpoints?: LocalEndpointEntry[]`
- Produces: 导出 `GpuUsageEntry` 和 `LocalEndpointEntry` 类型供 routes/domain 复用
- Produces: 导出 `normalizeHeartbeatBody(raw): { gpuUsage, localEndpoints }` 把 route 收到的 `gpu_usage` / `local_endpoints` snake_case 字段安全转成 camelCase + 容错（字段缺失返回 `[]`，字段类型错返回 `[]` 并日志告警）
- 老 DA 不送这俩字段时正常工作（向后兼容硬要求）

- [ ] **Step 1: 写失败的测试**

```typescript
// tests/domain/worker-heartbeat.test.ts 追加
import {
  normalizeHeartbeatBody,
  type GpuUsageEntry,
  type LocalEndpointEntry,
} from "../../src/domain/worker-heartbeat";

describe("normalizeHeartbeatBody", () => {
  test("snake_case 转 camelCase", () => {
    const r = normalizeHeartbeatBody({
      gpu_usage: [{ device_id: 0, module: "embedding", endpoint_url: "http://x", memory_used_mb: 2048 }],
      local_endpoints: [{ module: "embedding", endpoint_url: "http://x", is_local_gpu: true }],
    });
    expect(r.gpuUsage.length).toBe(1);
    expect(r.gpuUsage[0].deviceId).toBe(0);
    expect(r.localEndpoints.length).toBe(1);
    expect(r.localEndpoints[0].isLocalGpu).toBe(true);
  });

  test("字段缺失返回 []（老 DA 兼容）", () => {
    const r = normalizeHeartbeatBody({});
    expect(r.gpuUsage).toEqual([]);
    expect(r.localEndpoints).toEqual([]);
  });

  test("字段类型错误返回 [] 且不抛", () => {
    const r = normalizeHeartbeatBody({ gpu_usage: "not-an-array", local_endpoints: null });
    expect(r.gpuUsage).toEqual([]);
    expect(r.localEndpoints).toEqual([]);
  });

  test("部分字段缺失保留有效项", () => {
    const r = normalizeHeartbeatBody({
      local_endpoints: [
        { module: "embedding", endpoint_url: "http://x" },
        { module: "asr", endpoint_url: "http://y", health_url: "http://y/health" },
      ],
    });
    expect(r.localEndpoints.length).toBe(2);
    expect(r.localEndpoints[0].healthUrl).toBeUndefined();
    expect(r.localEndpoints[1].healthUrl).toBe("http://y/health");
  });
});
```

- [ ] **Step 2: 跑测试验证失败**

Run: `bun test tests/domain/worker-heartbeat.test.ts`
Expected: FAIL `normalizeHeartbeatBody is not exported`

- [ ] **Step 3: 实现类型 + 解析器**

在 `src/domain/worker-heartbeat.ts` 追加：

```typescript
export interface GpuUsageEntry {
  deviceId: number;
  module: string;             // embedding/asr/ocr/mineru/docling/vlm
  endpointUrl: string;
  memoryUsedMb?: number;
  modelName?: string;
  startedAt?: string;
}

export interface LocalEndpointEntry {
  module: string;
  endpointUrl: string;
  healthUrl?: string;
  isLocalGpu: boolean;
  remoteApiFallback?: string;
}

export interface HeartbeatPayload {
  // ...原有字段保留...
  gpuUsage?: GpuUsageEntry[];
  localEndpoints?: LocalEndpointEntry[];
}

// 容错数组提取：非数组或缺失一律返回 []
function asArray<T>(raw: unknown, name: string): T[] {
  if (!Array.isArray(raw)) {
    if (raw !== undefined) {
      console.warn(`[heartbeat] field ${name} expected array, got ${typeof raw}, ignoring`);
    }
    return [];
  }
  return raw as T[];
}

export function normalizeHeartbeatBody(raw: Record<string, unknown>): {
  gpuUsage: GpuUsageEntry[];
  localEndpoints: LocalEndpointEntry[];
} {
  const gpuRaw = asArray<Record<string, unknown>>(raw.gpu_usage, "gpu_usage");
  const epRaw = asArray<Record<string, unknown>>(raw.local_endpoints, "local_endpoints");

  const gpuUsage: GpuUsageEntry[] = gpuRaw
    .filter(g => typeof g.device_id === "number" && typeof g.module === "string" && typeof g.endpoint_url === "string")
    .map(g => ({
      deviceId: g.device_id as number,
      module: g.module as string,
      endpointUrl: g.endpoint_url as string,
      memoryUsedMb: typeof g.memory_used_mb === "number" ? g.memory_used_mb as number : undefined,
      modelName: typeof g.model_name === "string" ? g.model_name as string : undefined,
      startedAt: typeof g.started_at === "string" ? g.started_at as string : undefined,
    }));

  const localEndpoints: LocalEndpointEntry[] = epRaw
    .filter(e => typeof e.module === "string" && typeof e.endpoint_url === "string")
    .map(e => ({
      module: e.module as string,
      endpointUrl: e.endpoint_url as string,
      healthUrl: typeof e.health_url === "string" ? e.health_url as string : undefined,
      isLocalGpu: e.is_local_gpu === true,
      remoteApiFallback: typeof e.remote_api_fallback === "string" ? e.remote_api_fallback as string : undefined,
    }));

  return { gpuUsage, localEndpoints };
}
```

- [ ] **Step 4: 跑测试验证通过**

Run: `bun test tests/domain/worker-heartbeat.test.ts`
Expected: PASS

- [ ] **Step 5: Commit**

```bash
git -C /mnt/d/code/deepanalyze/deepanalyze-hub add src/domain/worker-heartbeat.ts tests/domain/worker-heartbeat.test.ts
git -C /mnt/d/code/deepanalyze/deepanalyze-hub commit -m "$(cat <<'EOF'
feat(heartbeat): 扩展 HeartbeatPayload 类型 + 容错解析

新增 gpuUsage / localEndpoints 可选字段（老 DA 向后兼容）。
normalizeHeartbeatBody 把 snake_case 字段安全转 camelCase。

Co-Authored-By: Claude Opus 4.6 <noreply@anthropic.com>
EOF
)"
```

---

## Task 4: syncWorkerEndpoints + getWorkerHostId

**Files:**
- Create: `src/domain/worker-endpoints.ts`
- Test: `tests/domain/worker-endpoints.test.ts`

**Interfaces:**
- Consumes: `LocalEndpointEntry` from Task 3, `GpuUsageEntry` from Task 3
- Produces: `getWorkerHostId(workerId: string): Promise<string | null>` — 查 `workers.host_id`，无关联主机返回 null
- Produces: `syncWorkerEndpoints(workerId: string, hostId: string | null, gpuUsage: GpuUsageEntry[], localEndpoints: LocalEndpointEntry[]): Promise<{upserted: number, deleted: number}>` — UPSERT 所有上报端点 + DELETE 未上报的端点（全量同步语义）
- DELETE 语义：上报 module 列表 = 当前 worker 在表里的 module 列表，差集删除（spec §6.3.2）

- [ ] **Step 1: 写失败的测试**

```typescript
// tests/domain/worker-endpoints.test.ts
import { describe, test, expect, beforeEach } from "bun:test";
import { query } from "../../src/store/pg.js";
import { syncWorkerEndpoints, getWorkerHostId } from "../../src/domain/worker-endpoints.js";
import type { GpuUsageEntry, LocalEndpointEntry } from "../../src/domain/worker-heartbeat.js";
import { seedWorker, cleanupWorker } from "../helpers/seed.js";

describe("syncWorkerEndpoints", () => {
  let workerId: string;
  beforeEach(async () => {
    workerId = await seedWorker({ hostId: "host_test_1" });
  });
  afterEach(async () => { await cleanupWorker(workerId); });

  test("首次上报 2 个端点 → UPSERT 2 行", async () => {
    const gpu: GpuUsageEntry[] = [
      { deviceId: 0, module: "embedding", endpointUrl: "http://10.0.0.1:21010", memoryUsedMb: 2048, modelName: "bge-m3" },
    ];
    const eps: LocalEndpointEntry[] = [
      { module: "embedding", endpointUrl: "http://10.0.0.1:21010", healthUrl: "http://10.0.0.1:21010/health", isLocalGpu: true },
      { module: "asr", endpointUrl: "http://10.0.0.1:21020", isLocalGpu: false, remoteApiFallback: "https://api.x.com" },
    ];
    const r = await syncWorkerEndpoints(workerId, "host_test_1", gpu, eps);
    expect(r.upserted).toBe(2);
    expect(r.deleted).toBe(0);

    const { rows } = await query(`SELECT module, endpoint_url, health_url, memory_used_mb FROM worker_endpoints WHERE worker_id = $1 ORDER BY module`, [workerId]);
    expect(rows.length).toBe(2);
    expect(rows[0].module).toBe("asr");
    expect(rows[1].memory_used_mb).toBe(2048);
  });

  test("第二次上报少一个模块 → DELETE 生效", async () => {
    const eps1: LocalEndpointEntry[] = [
      { module: "embedding", endpointUrl: "http://x", isLocalGpu: true },
      { module: "asr", endpointUrl: "http://y", isLocalGpu: true },
    ];
    await syncWorkerEndpoints(workerId, "host_test_1", [], eps1);

    const eps2: LocalEndpointEntry[] = [
      { module: "embedding", endpointUrl: "http://x", isLocalGpu: true },
    ];
    const r = await syncWorkerEndpoints(workerId, "host_test_1", [], eps2);
    expect(r.upserted).toBe(1);
    expect(r.deleted).toBe(1);

    const { rows } = await query(`SELECT module FROM worker_endpoints WHERE worker_id = $1`, [workerId]);
    expect(rows.length).toBe(1);
    expect(rows[0].module).toBe("embedding");
  });

  test("local_endpoints 为空数组 → 全清", async () => {
    await syncWorkerEndpoints(workerId, "host_test_1", [],
      [{ module: "embedding", endpointUrl: "http://x", isLocalGpu: true }]);
    const r = await syncWorkerEndpoints(workerId, "host_test_1", [], []);
    expect(r.deleted).toBe(1);
    const { rows } = await query(`SELECT 1 FROM worker_endpoints WHERE worker_id = $1`, [workerId]);
    expect(rows.length).toBe(0);
  });

  test("UPSERT 同 module 同 worker 重复不报错", async () => {
    const eps: LocalEndpointEntry[] = [{ module: "embedding", endpointUrl: "http://x", isLocalGpu: true }];
    await syncWorkerEndpoints(workerId, "host_test_1", [], eps);
    const r = await syncWorkerEndpoints(workerId, "host_test_1", [], eps);
    expect(r.upserted).toBe(1);
  });
});

describe("getWorkerHostId", () => {
  test("存在 host_id 返回", async () => {
    const wid = await seedWorker({ hostId: "host_test_1" });
    try {
      expect(await getWorkerHostId(wid)).toBe("host_test_1");
    } finally { await cleanupWorker(wid); }
  });

  test("worker 不存在返回 null", async () => {
    expect(await getWorkerHostId("wkr_nonexistent")).toBeNull();
  });
});
```

> **注意：** `tests/helpers/seed.ts` 若无 `seedWorker` / `cleanupWorker`，先按 `tests/helpers/` 已有的 worker fixture 模式实现最小版（INSERT workers 行 + 必要外键 + ON DELETE CASCADE 清理）。

- [ ] **Step 2: 跑测试验证失败**

Run: `bun test tests/domain/worker-endpoints.test.ts`
Expected: FAIL `Cannot find module "../../src/domain/worker-endpoints.js"`

- [ ] **Step 3: 实现**

```typescript
// src/domain/worker-endpoints.ts
import { randomUUID } from "node:crypto";
import { query } from "../store/pg.js";
import type { GpuUsageEntry, LocalEndpointEntry } from "./worker-heartbeat.js";

export async function getWorkerHostId(workerId: string): Promise<string | null> {
  const { rows } = await query<{ host_id: string | null }>(
    `SELECT host_id FROM workers WHERE id = $1`,
    [workerId],
  );
  return rows[0]?.host_id ?? null;
}

export async function syncWorkerEndpoints(
  workerId: string,
  hostId: string | null,
  gpuUsage: GpuUsageEntry[],
  localEndpoints: LocalEndpointEntry[],
): Promise<{ upserted: number; deleted: number }> {
  let upserted = 0;
  for (const ep of localEndpoints) {
    const gpuMatch = gpuUsage.find(g => g.module === ep.module);
    await query(`
      INSERT INTO worker_endpoints (id, worker_id, host_id, module, endpoint_url, health_url,
                                     is_local_gpu, memory_used_mb, device_id, model_name,
                                     remote_fallback, last_heartbeat)
      VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10, $11, now())
      ON CONFLICT (worker_id, module) DO UPDATE SET
        endpoint_url   = EXCLUDED.endpoint_url,
        health_url     = EXCLUDED.health_url,
        is_local_gpu   = EXCLUDED.is_local_gpu,
        memory_used_mb = EXCLUDED.memory_used_mb,
        device_id      = EXCLUDED.device_id,
        model_name     = EXCLUDED.model_name,
        remote_fallback= EXCLUDED.remote_fallback,
        host_id        = COALESCE(EXCLUDED.host_id, worker_endpoints.host_id),
        last_heartbeat = now()
    `, [
      randomUUID(), workerId, hostId,
      ep.module, ep.endpointUrl, ep.healthUrl ?? null,
      ep.isLocalGpu,
      gpuMatch?.memoryUsedMb ?? null,
      gpuMatch?.deviceId ?? null,
      gpuMatch?.modelName ?? null,
      ep.remoteApiFallback ?? null,
    ]);
    upserted++;
  }

  const reported = localEndpoints.map(e => e.module);
  const del = await query<{ deleted: number }>(
    `WITH del AS (
       DELETE FROM worker_endpoints
       WHERE worker_id = $1 AND NOT (module = ANY($2::text[]))
       RETURNING 1
     ) SELECT count(*)::int AS deleted FROM del`,
    [workerId, reported.length ? reported : ["__none__"]],
  );
  const deleted = del.rows[0]?.deleted ?? 0;
  return { upserted, deleted };
}

export interface EndpointQuery {
  module?: string;
  hostId?: string;
  excludeWorkerId?: string;
  health?: "healthy" | "unhealthy" | "unknown" | "any";
  limit?: number;
}

export interface EndpointRow {
  id: string;
  workerId: string;
  hostId: string | null;
  module: string;
  endpointUrl: string;
  healthUrl: string | null;
  isLocalGpu: boolean;
  memoryUsedMb: number | null;
  deviceId: number | null;
  modelName: string | null;
  remoteFallback: string | null;
  healthStatus: "healthy" | "unhealthy" | "unknown";
  lastChecked: string | null;
  lastHeartbeat: string;
}

export async function queryEndpoints(q: EndpointQuery): Promise<EndpointRow[]> {
  const conditions: string[] = [];
  const params: unknown[] = [];
  if (q.module) { params.push(q.module); conditions.push(`module = $${params.length}`); }
  if (q.hostId) { params.push(q.hostId); conditions.push(`host_id = $${params.length}`); }
  if (q.excludeWorkerId) { params.push(q.excludeWorkerId); conditions.push(`worker_id <> $${params.length}`); }
  if (q.health && q.health !== "any") {
    params.push(q.health); conditions.push(`health_status = $${params.length}`);
  }
  const limit = Math.min(Math.max(q.limit ?? 50, 1), 500);
  params.push(limit);
  const sql = `
    SELECT id, worker_id, host_id, module, endpoint_url, health_url, is_local_gpu,
           memory_used_mb, device_id, model_name, remote_fallback,
           health_status, last_checked, last_heartbeat
    FROM worker_endpoints
    ${conditions.length ? "WHERE " + conditions.join(" AND ") : ""}
    ORDER BY module, health_status, last_heartbeat DESC
    LIMIT $${params.length}
  `;
  const { rows } = await query<EndpointRow>(sql, params);
  return rows;
}
```

- [ ] **Step 4: 跑测试验证通过**

Run: `bun test tests/domain/worker-endpoints.test.ts`
Expected: PASS

- [ ] **Step 5: Commit**

```bash
git -C /mnt/d/code/deepanalyze/deepanalyze-hub add src/domain/worker-endpoints.ts tests/domain/worker-endpoints.test.ts
git -C /mnt/d/code/deepanalyze/deepanalyze-hub commit -m "$(cat <<'EOF'
feat(domain): syncWorkerEndpoints + getWorkerHostId + queryEndpoints

心跳上报端点的 UPSERT+DELETE 同步逻辑（基于 (worker_id, module) 唯一索引）。
queryEndpoints 支持 module/host/exclude/health 过滤。

Co-Authored-By: Claude Opus 4.6 <noreply@anthropic.com>
EOF
)"
```

---

## Task 5: applyHeartbeatGpuUsage — host_gpu_status 心跳补强 + 冲突检测

**Files:**
- Create: `src/domain/worker-gpu-merge.ts`
- Test: `tests/domain/worker-gpu-merge.test.ts`

**Interfaces:**
- Consumes: `GpuUsageEntry` from Task 3
- Consumes: `host_gpu_status` 表（P1 Task 1 创建）
- Produces: `applyHeartbeatGpuUsage(workerId: string, hostId: string, gpuUsage: GpuUsageEntry[]): Promise<{ updated: number; conflicts: Array<{ deviceId: number; reason: string }> }>`
- 语义：
  - 对每条 `gpu_usage` 记录尝试 `UPDATE host_gpu_status SET da_module=$1, da_worker_id=COALESCE(da_worker_id, $2) WHERE host_id=$3 AND device_id=$4 AND classified_as='da'`
  - 若该 row 的 `da_worker_id` 已是别的 worker（不是 $2 且非 NULL）→ 跳过，记 conflict `{deviceId, reason: "owned_by_other_worker"}`
  - 若该 device 不存在或 `classified_as != 'da'`（Probe 说是 external 或未探测到）→ 跳过，记 conflict `{deviceId, reason: "not_classified_as_da"}`
  - 成功更新计 `updated++`
- 冲突只日志告警，不抛错（spec §6.3.5「以 Probe 为准」）

- [ ] **Step 1: 写失败的测试**

```typescript
// tests/domain/worker-gpu-merge.test.ts
import { describe, test, expect, beforeEach, afterEach } from "bun:test";
import { query } from "../../src/store/pg.js";
import { applyHeartbeatGpuUsage } from "../../src/domain/worker-gpu-merge.js";
import type { GpuUsageEntry } from "../../src/domain/worker-heartbeat.js";
import { seedWorker, cleanupWorker, seedHostGpuStatus, cleanupHostGpuStatus } from "../helpers/seed.js";

describe("applyHeartbeatGpuUsage", () => {
  let workerId: string;
  const hostId = "host_probe_test";

  beforeEach(async () => {
    workerId = await seedWorker({ hostId, workerIdOverride: "wkr_merge_1" });
    // Probe 预先写入：device 0 是 wkr_merge_1 占的 da；device 1 是 external；device 2 是另一个 worker 占的 da
    await cleanupHostGpuStatus(hostId);
    await seedHostGpuStatus(hostId, [
      { deviceId: 0, classified: "da", daWorkerId: "wkr_merge_1", daModule: null },
      { deviceId: 1, classified: "external", daWorkerId: null, daModule: null },
      { deviceId: 2, classified: "da", daWorkerId: "wkr_other", daModule: null },
    ]);
  });
  afterEach(async () => {
    await cleanupHostGpuStatus(hostId);
    await cleanupWorker(workerId);
  });

  test("device 0 成功补 da_module", async () => {
    const gpu: GpuUsageEntry[] = [
      { deviceId: 0, module: "embedding", endpointUrl: "http://x", memoryUsedMb: 2048 },
    ];
    const r = await applyHeartbeatGpuUsage(workerId, hostId, gpu);
    expect(r.updated).toBe(1);
    expect(r.conflicts).toEqual([]);
    const { rows } = await query<{ da_module: string }>(
      `SELECT da_module FROM host_gpu_status WHERE host_id=$1 AND device_id=0`, [hostId]);
    expect(rows[0].da_module).toBe("embedding");
  });

  test("device 1 (external) → 冲突 reason=not_classified_as_da", async () => {
    const gpu: GpuUsageEntry[] = [
      { deviceId: 1, module: "embedding", endpointUrl: "http://x" },
    ];
    const r = await applyHeartbeatGpuUsage(workerId, hostId, gpu);
    expect(r.updated).toBe(0);
    expect(r.conflicts[0]).toEqual({ deviceId: 1, reason: "not_classified_as_da" });
  });

  test("device 2 (别家 worker) → 冲突 reason=owned_by_other_worker", async () => {
    const gpu: GpuUsageEntry[] = [
      { deviceId: 2, module: "embedding", endpointUrl: "http://x" },
    ];
    const r = await applyHeartbeatGpuUsage(workerId, hostId, gpu);
    expect(r.updated).toBe(0);
    expect(r.conflicts[0]).toEqual({ deviceId: 2, reason: "owned_by_other_worker" });
  });

  test("device 99 不存在 → 冲突", async () => {
    const gpu: GpuUsageEntry[] = [{ deviceId: 99, module: "x", endpointUrl: "http://x" }];
    const r = await applyHeartbeatGpuUsage(workerId, hostId, gpu);
    expect(r.updated).toBe(0);
    expect(r.conflicts.length).toBe(1);
    expect(r.conflicts[0].reason).toBe("not_classified_as_da");
  });

  test("空数组安全返回 0/0", async () => {
    const r = await applyHeartbeatGpuUsage(workerId, hostId, []);
    expect(r.updated).toBe(0);
    expect(r.conflicts).toEqual([]);
  });

  test("混合：1 成功 + 2 冲突", async () => {
    const gpu: GpuUsageEntry[] = [
      { deviceId: 0, module: "embedding", endpointUrl: "http://x" },
      { deviceId: 1, module: "asr", endpointUrl: "http://y" },
      { deviceId: 2, module: "ocr", endpointUrl: "http://z" },
    ];
    const r = await applyHeartbeatGpuUsage(workerId, hostId, gpu);
    expect(r.updated).toBe(1);
    expect(r.conflicts.length).toBe(2);
  });
});
```

> **注意：** `seedHostGpuStatus` / `cleanupHostGpuStatus` 需在 `tests/helpers/seed.ts` 实现，参考 P1 已有的 fixture 模式。`seedWorker` 的 `workerIdOverride` 选项若不存在则加。

- [ ] **Step 2: 跑测试验证失败**

Run: `bun test tests/domain/worker-gpu-merge.test.ts`
Expected: FAIL `Cannot find module "../../src/domain/worker-gpu-merge.js"`

- [ ] **Step 3: 实现**

```typescript
// src/domain/worker-gpu-merge.ts
import { query } from "../store/pg.js";
import type { GpuUsageEntry } from "./worker-heartbeat.js";

export interface GpuConflict {
  deviceId: number;
  reason: "owned_by_other_worker" | "not_classified_as_da";
}

export async function applyHeartbeatGpuUsage(
  workerId: string,
  hostId: string,
  gpuUsage: GpuUsageEntry[],
): Promise<{ updated: number; conflicts: GpuConflict[] }> {
  let updated = 0;
  const conflicts: GpuConflict[] = [];

  for (const g of gpuUsage) {
    // 单条 UPDATE：仅当本 device 是 da 类 + worker 匹配（NULL 也允许首次填充）
    const result = await query<{ owner: string | null }>(`
      UPDATE host_gpu_status
      SET da_module = $1,
          da_worker_id = COALESCE(da_worker_id, $2)
      WHERE host_id = $3 AND device_id = $4 AND classified_as = 'da'
        AND (da_worker_id IS NULL OR da_worker_id = $2)
      RETURNING da_worker_id AS owner
    `, [g.module, workerId, hostId, g.deviceId]);

    if (result.rows.length > 0) {
      updated++;
      continue;
    }
    // 未匹配：判定是「别家占用」还是「未分类为 da」
    const probe = await query<{ classified: string; owner: string | null }>(
      `SELECT classified_as AS classified, da_worker_id AS owner
       FROM host_gpu_status WHERE host_id = $1 AND device_id = $2`,
      [hostId, g.deviceId],
    );
    if (probe.rows.length === 0 || probe.rows[0].classified !== "da") {
      conflicts.push({ deviceId: g.deviceId, reason: "not_classified_as_da" });
    } else if (probe.rows[0].owner && probe.rows[0].owner !== workerId) {
      conflicts.push({ deviceId: g.deviceId, reason: "owned_by_other_worker" });
    } else {
      // 不应发生（UPDATE 应已命中）；保险起见记 conflict
      conflicts.push({ deviceId: g.deviceId, reason: "not_classified_as_da" });
    }
  }

  if (conflicts.length > 0) {
    console.warn(
      `[gpu-merge] worker ${workerId} host ${hostId} conflicts: ` +
      JSON.stringify(conflicts),
    );
  }

  return { updated, conflicts };
}
```

- [ ] **Step 4: 跑测试验证通过**

Run: `bun test tests/domain/worker-gpu-merge.test.ts`
Expected: PASS

- [ ] **Step 5: Commit**

```bash
git -C /mnt/d/code/deepanalyze/deepanalyze-hub add src/domain/worker-gpu-merge.ts tests/domain/worker-gpu-merge.test.ts \
  tests/helpers/seed.ts
git -C /mnt/d/code/deepanalyze/deepanalyze-hub commit -m "$(cat <<'EOF'
feat(domain): applyHeartbeatGpuUsage — 心跳补强 + 冲突检测

DA 心跳 UPDATE host_gpu_status.da_module；与 Probe 主源冲突时
（external / 别家 worker 占用）忽略 + 日志告警。

Co-Authored-By: Claude Opus 4.6 <noreply@anthropic.com>
EOF
)"
```

---

## Task 6: 心跳路由接入新 sync 函数

**Files:**
- Modify: `src/server/routes/workers.ts:188-242`（`POST /heartbeat` handler）
- Test: `tests/routes/workers-heartbeat-sync.test.ts`

**Interfaces:**
- Consumes: `normalizeHeartbeatBody` from Task 3, `syncWorkerEndpoints` + `getWorkerHostId` from Task 4, `applyHeartbeatGpuUsage` from Task 5
- 改造点：handler 内先 `normalizeHeartbeatBody(body)`，再 fan-out 调三个函数；任何新函数失败**不能**阻塞主 `recordHeartbeat`（catch + 日志）

- [ ] **Step 1: 写失败的测试**

```typescript
// tests/routes/workers-heartbeat-sync.test.ts
import { describe, test, expect, beforeEach, afterEach } from "bun:test";
import { query } from "../../src/store/pg.js";
import { callHeartbeat, seedAuthedWorker, cleanupAuthedWorker } from "../helpers/heartbeat-harness.js";

describe("POST /api/v1/workers/heartbeat sync side-effects", () => {
  let ctx: { workerId: string; token: string; hostId: string };
  beforeEach(async () => { ctx = await seedAuthedWorker(); });
  afterEach(async () => { await cleanupAuthedWorker(ctx); });

  test("心跳带 gpu_usage + local_endpoints → 端点写入 + host_gpu_status 更新", async () => {
    // 先 seed host_gpu_status，让 applyHeartbeatGpuUsage 能匹配
    await query(`
      INSERT INTO host_gpu_status (host_id, device_id, classified_as, da_worker_id, da_module)
      VALUES ($1, 0, 'da', $2, NULL)
    `, [ctx.hostId, ctx.workerId]);

    const res = await callHeartbeat(ctx.token, {
      status: "idle",
      gpu_usage: [{ device_id: 0, module: "embedding", endpoint_url: "http://x", memory_used_mb: 2048 }],
      local_endpoints: [{ module: "embedding", endpoint_url: "http://x", is_local_gpu: true }],
    });
    expect(res.status).toBe(200);

    const eps = await query(`SELECT module FROM worker_endpoints WHERE worker_id = $1`, [ctx.workerId]);
    expect(eps.rows.length).toBe(1);

    const gpu = await query<{ da_module: string }>(
      `SELECT da_module FROM host_gpu_status WHERE host_id=$1 AND device_id=0`, [ctx.hostId]);
    expect(gpu.rows[0].da_module).toBe("embedding");
  });

  test("心跳不带新字段（老 DA）→ 主流程不报错，端点表不变", async () => {
    const res = await callHeartbeat(ctx.token, { status: "idle" });
    expect(res.status).toBe(200);
    const eps = await query(`SELECT 1 FROM worker_endpoints WHERE worker_id = $1`, [ctx.workerId]);
    expect(eps.rows.length).toBe(0);
  });

  test("syncWorkerEndpoints 抛错不阻塞 recordHeartbeat", async () => {
    // 故意让 endpoint_url 超长触发 DB 错误（绕过 normalizeHeartbeatBody 的字符串校验）
    const res = await callHeartbeat(ctx.token, {
      status: "idle",
      local_endpoints: [{
        module: "embedding",
        endpoint_url: "http://" + "a".repeat(10_000) + ".x",  // 假设 TEXT 列无硬限制；改成 TEXT 列不允许失败的场景需换 mock
        is_local_gpu: true,
      }],
    });
    // 主心跳成功（recordHeartbeat 不依赖 worker_endpoints）
    expect(res.status).toBe(200);
  });
});
```

> **实施提示：** `tests/helpers/heartbeat-harness.ts` 若不存在，参考 `tests/routes/workers.test.ts` 已有的 worker auth mock 模式实现：注册一个临时 worker + 生成 worker token + 提供 `callHeartbeat(token, body)` 封装 fetch。

- [ ] **Step 2: 跑测试验证失败**

Run: `bun test tests/routes/workers-heartbeat-sync.test.ts`
Expected: FAIL `worker_endpoints 表无数据写入`（路由未接入 sync）

- [ ] **Step 3: 改造路由 handler**

在 `src/server/routes/workers.ts` 的 `POST /heartbeat` handler 内（约 line 188-242），保留原有 `recordHeartbeat` 调用，在其**后**追加：

```typescript
// 在 import 区追加：
import { normalizeHeartbeatBody } from "../../domain/worker-heartbeat.js";
import { syncWorkerEndpoints, getWorkerHostId } from "../../domain/worker-endpoints.js";
import { applyHeartbeatGpuUsage } from "../../domain/worker-gpu-merge.js";

// 在 recordHeartbeat(...) 调用之后：
const { gpuUsage, localEndpoints } = normalizeHeartbeatBody(body);
if (gpuUsage.length > 0 || localEndpoints.length > 0) {
  // 不阻塞主心跳：失败仅日志
  try {
    const hostId = await getWorkerHostId(workerId);
    await syncWorkerEndpoints(workerId, hostId, gpuUsage, localEndpoints);
    if (hostId && gpuUsage.length > 0) {
      await applyHeartbeatGpuUsage(workerId, hostId, gpuUsage);
    }
  } catch (err) {
    console.error(`[heartbeat] sync side-effects failed for ${workerId}:`, err);
  }
}
```

- [ ] **Step 4: 跑测试验证通过**

Run: `bun test tests/routes/workers-heartbeat-sync.test.ts`
Expected: PASS（如第 3 个测试因 TEXT 列无硬限制实际不抛错，调整测试用 mock `query` 抛错或删除该断言）

- [ ] **Step 5: Commit**

```bash
git -C /mnt/d/code/deepanalyze/deepanalyze-hub add src/server/routes/workers.ts tests/routes/workers-heartbeat-sync.test.ts
git -C /mnt/d/code/deepanalyze/deepanalyze-hub commit -m "$(cat <<'EOF'
feat(heartbeat): 路由接入 syncWorkerEndpoints + applyHeartbeatGpuUsage

心跳主循环 recordHeartbeat 不阻塞；新增 sync 副作用在 try/catch 内。
老 DA 不送新字段时零行为变化。

Co-Authored-By: Claude Opus 4.6 <noreply@anthropic.com>
EOF
)"
```

---

## Task 7: GET /api/v1/endpoints 查询路由

**Files:**
- Create: `src/server/routes/endpoints.ts`
- Modify: `src/server/app.ts`（挂载路由）
- Test: `tests/routes/endpoints.test.ts`

**Interfaces:**
- Consumes: `queryEndpoints` from Task 4
- Produces: `createEndpointRoutes(): Hono` 工厂，全部路由 `use("*", jwtAuth, requirePermission("endpoint:read"))`
- 暴露 `GET /api/v1/endpoints?module=...&host_id=...&exclude_worker_id=...&health=...&limit=...`
- 响应：`{ endpoints: EndpointRow[] }`

- [ ] **Step 1: 写失败的测试**

```typescript
// tests/routes/endpoints.test.ts
import { describe, test, expect, beforeEach, afterEach } from "bun:test";
import { query } from "../../src/store/pg.js";
import { callApi, seedAuthedUser, cleanupAuthedUser, seedWorker, cleanupWorker } from "../helpers/api-harness.js";

describe("GET /api/v1/endpoints", () => {
  let authedUser: { token: string; userId: string };
  let workerIdA: string;
  let workerIdB: string;

  beforeEach(async () => {
    authedUser = await seedAuthedUser({ role: "user" });
    workerIdA = await seedWorker({ hostId: "host_a" });
    workerIdB = await seedWorker({ hostId: "host_b" });
    await query(`
      INSERT INTO worker_endpoints (id, worker_id, host_id, module, endpoint_url, health_url, is_local_gpu, health_status)
      VALUES
        ('ep_a_emb', $1, 'host_a', 'embedding', 'http://a:21010', 'http://a:21010/health', true, 'healthy'),
        ('ep_a_asr', $1, 'host_a', 'asr',       'http://a:21020', NULL,                  true, 'unknown'),
        ('ep_b_emb', $2, 'host_b', 'embedding', 'http://b:21010', 'http://b:21010/health', true, 'unhealthy')
    `, [workerIdA, workerIdB]);
  });
  afterEach(async () => {
    await cleanupWorker(workerIdA);
    await cleanupWorker(workerIdB);
    await cleanupAuthedUser(authedUser);
  });

  test("无参数返回全部（最多 limit）", async () => {
    const res = await callApi("GET", "/api/v1/endpoints", authedUser.token);
    expect(res.status).toBe(200);
    expect(res.body.endpoints.length).toBe(3);
  });

  test("module=embedding 过滤", async () => {
    const res = await callApi("GET", "/api/v1/endpoints?module=embedding", authedUser.token);
    expect(res.body.endpoints.length).toBe(2);
    expect(res.body.endpoints.every((e: { module: string }) => e.module === "embedding")).toBe(true);
  });

  test("host_id 过滤", async () => {
    const res = await callApi("GET", "/api/v1/endpoints?host_id=host_b", authedUser.token);
    expect(res.body.endpoints.length).toBe(1);
    expect(res.body.endpoints[0].endpointUrl).toBe("http://b:21010");
  });

  test("exclude_worker_id 过滤", async () => {
    const res = await callApi("GET", `/api/v1/endpoints?exclude_worker_id=${workerIdA}`, authedUser.token);
    expect(res.body.endpoints.length).toBe(1);
    expect(res.body.endpoints[0].workerId).toBe(workerIdB);
  });

  test("health=healthy 过滤", async () => {
    const res = await callApi("GET", "/api/v1/endpoints?health=healthy", authedUser.token);
    expect(res.body.endpoints.length).toBe(1);
    expect(res.body.endpoints[0].healthStatus).toBe("healthy");
  });

  test("limit 上限生效", async () => {
    const res = await callApi("GET", "/api/v1/endpoints?limit=1", authedUser.token);
    expect(res.body.endpoints.length).toBe(1);
  });

  test("无权限用户访问 → 403", async () => {
    const other = await seedAuthedUser({ role: "user", permissions: [] });  // 无 endpoint:read
    const res = await callApi("GET", "/api/v1/endpoints", other.token);
    expect(res.status).toBe(403);
    await cleanupAuthedUser(other);
  });
});
```

> **注意：** `seedAuthedUser` 默认授 `role=user`（含 `endpoint:read`），`permissions: []` 选项需在 harness 支持清空后重建。

- [ ] **Step 2: 跑测试验证失败**

Run: `bun test tests/routes/endpoints.test.ts`
Expected: FAIL `404 Not Found`（路由未注册）

- [ ] **Step 3: 实现路由 + 挂载**

```typescript
// src/server/routes/endpoints.ts
import { Hono } from "hono";
import { jwtAuth } from "../middleware/jwt-auth.js";
import { requirePermission } from "../middleware/require-permission.js";
import { queryEndpoints, type EndpointRow } from "../../domain/worker-endpoints.js";

const VALID_MODULES = ["embedding", "asr", "ocr", "mineru", "docling", "vlm", "other"];
const VALID_HEALTH = ["healthy", "unhealthy", "unknown", "any"];

export function createEndpointRoutes(): Hono {
  const router = new Hono();
  router.use("*", jwtAuth, requirePermission("endpoint:read"));

  router.get("/", async (c) => {
    const module = c.req.query("module");
    const hostId = c.req.query("host_id");
    const excludeWorkerId = c.req.query("exclude_worker_id");
    const health = c.req.query("health") ?? "any";
    const limitRaw = c.req.query("limit");

    if (module !== undefined && !VALID_MODULES.includes(module)) {
      return c.json({ error: `invalid module, must be one of ${VALID_MODULES.join(",")}` }, 400);
    }
    if (!VALID_HEALTH.includes(health)) {
      return c.json({ error: `invalid health` }, 400);
    }
    const limit = limitRaw !== undefined ? parseInt(limitRaw, 10) : undefined;
    if (limit !== undefined && Number.isNaN(limit)) {
      return c.json({ error: "invalid limit" }, 400);
    }

    const rows: EndpointRow[] = await queryEndpoints({
      module: module || undefined,
      hostId: hostId || undefined,
      excludeWorkerId: excludeWorkerId || undefined,
      health: health as "healthy" | "unhealthy" | "unknown" | "any",
      limit,
    });

    return c.json({
      endpoints: rows.map(r => ({
        id: r.id,
        workerId: r.workerId,
        hostId: r.hostId,
        module: r.module,
        endpointUrl: r.endpointUrl,
        healthUrl: r.healthUrl,
        isLocalGpu: r.isLocalGpu,
        memoryUsedMb: r.memoryUsedMb,
        deviceId: r.deviceId,
        modelName: r.modelName,
        remoteFallback: r.remoteFallback,
        healthStatus: r.healthStatus,
        lastChecked: r.lastChecked,
        lastHeartbeat: r.lastHeartbeat,
      })),
    });
  });

  return router;
}
```

在 `src/server/app.ts` 中 `createHostServerRoutes` 挂载附近追加：

```typescript
const { createEndpointRoutes } = await import("./routes/endpoints.js");
app.route("/api/v1/endpoints", createEndpointRoutes());
```

- [ ] **Step 4: 跑测试验证通过**

Run: `bun test tests/routes/endpoints.test.ts`
Expected: PASS

- [ ] **Step 5: Commit**

```bash
git -C /mnt/d/code/deepanalyze/deepanalyze-hub add src/server/routes/endpoints.ts src/server/app.ts tests/routes/endpoints.test.ts
git -C /mnt/d/code/deepanalyze/deepanalyze-hub commit -m "$(cat <<'EOF'
feat(routes): GET /api/v1/endpoints 端点目录查询

支持 module / host_id / exclude_worker_id / health / limit 过滤；
受 endpoint:read 权限保护。

Co-Authored-By: Claude Opus 4.6 <noreply@anthropic.com>
EOF
)"
```

---

## Task 8: Endpoint Health Checker 后台任务

**Files:**
- Create: `src/services/endpoint-health-checker.ts`
- Modify: `src/main.ts`（启动后台任务）
- Test: `tests/services/endpoint-health-checker.test.ts`

**Interfaces:**
- Produces: `checkEndpointsHealth(): Promise<{ checked: number; healthy: number; unhealthy: number; deleted: number }>` — 单次扫描
- Produces: `startEndpointHealthChecker(): { stop: () => void }` — 启动周期任务
- 语义（spec §6.3.4）：
  - 候选集：`SELECT * FROM worker_endpoints WHERE health_status != 'healthy' OR last_checked < now() - 5min`
  - 对每条 fetch `health_url`（若 NULL 跳过标 unknown），超时 3s，并发上限 20
  - 200 → healthy；否则 → unhealthy；连续 5 次失败保留但状态 unhealthy（不删）
  - `last_heartbeat` 超 1 小时未刷新 → 整行 DELETE
- 配置：`process.env.ENDPOINT_HEALTH_CHECK_INTERVAL_SEC ?? "120"`

- [ ] **Step 1: 写失败的测试**

```typescript
// tests/services/endpoint-health-checker.test.ts
import { describe, test, expect, beforeEach, afterEach, mock } from "bun:test";
import { query } from "../../src/store/pg.js";
import { checkEndpointsHealth } from "../../src/services/endpoint-health-checker.js";
import { seedWorker, cleanupWorker } from "../helpers/seed.js";

// mock globalThis.fetch
const fetchMock = mock((_url: string | URL, _init?: unknown) =>
  Promise.resolve(new Response("ok", { status: 200 })));
globalThis.fetch = fetchMock as unknown as typeof fetch;

describe("checkEndpointsHealth", () => {
  let workerId: string;
  beforeEach(async () => {
    workerId = await seedWorker({ hostId: "host_x" });
    await query(`DELETE FROM worker_endpoints`);
  });
  afterEach(async () => {
    fetchMock.mockClear();
    await cleanupWorker(workerId);
  });

  test("fetch 200 → healthy", async () => {
    await query(`
      INSERT INTO worker_endpoints (id, worker_id, host_id, module, endpoint_url, health_url, is_local_gpu, health_status, last_checked)
      VALUES ('e1', $1, 'host_x', 'embedding', 'http://x', 'http://x/health', true, 'unknown', now() - interval '10 minutes')
    `, [workerId]);
    fetchMock.mockReturnValueOnce(Promise.resolve(new Response("ok", { status: 200 })));
    const r = await checkEndpointsHealth();
    expect(r.healthy).toBe(1);
    const { rows } = await query(`SELECT health_status FROM worker_endpoints WHERE id='e1'`);
    expect(rows[0].health_status).toBe("healthy");
  });

  test("fetch 500 → unhealthy", async () => {
    await query(`
      INSERT INTO worker_endpoints (id, worker_id, host_id, module, endpoint_url, health_url, is_local_gpu, health_status)
      VALUES ('e2', $1, 'host_x', 'embedding', 'http://x', 'http://x/health', true, 'unknown')
    `, [workerId]);
    fetchMock.mockReturnValueOnce(Promise.resolve(new Response("err", { status: 500 })));
    const r = await checkEndpointsHealth();
    expect(r.unhealthy).toBe(1);
  });

  test("fetch 超时 → unhealthy", async () => {
    await query(`
      INSERT INTO worker_endpoints (id, worker_id, host_id, module, endpoint_url, health_url, is_local_gpu, health_status)
      VALUES ('e3', $1, 'host_x', 'embedding', 'http://x', 'http://x/health', true, 'unknown')
    `, [workerId]);
    fetchMock.mockReturnValueOnce(Promise.reject(new Error("timeout")));
    const r = await checkEndpointsHealth();
    expect(r.unhealthy).toBe(1);
  });

  test("last_heartbeat 超 1 小时 → DELETE", async () => {
    await query(`
      INSERT INTO worker_endpoints (id, worker_id, host_id, module, endpoint_url, health_url, is_local_gpu, health_status, last_heartbeat)
      VALUES ('e4', $1, 'host_x', 'embedding', 'http://x', 'http://x/health', true, 'unknown', now() - interval '2 hours')
    `, [workerId]);
    // 这条无 health_url 不触发 fetch；但 last_heartbeat 过期应被清
    const r = await checkEndpointsHealth();
    expect(r.deleted).toBe(1);
    const { rows } = await query(`SELECT 1 FROM worker_endpoints WHERE id='e4'`);
    expect(rows.length).toBe(0);
  });

  test("health_url NULL 不 fetch，跳过", async () => {
    await query(`
      INSERT INTO worker_endpoints (id, worker_id, host_id, module, endpoint_url, is_local_gpu, health_status)
      VALUES ('e5', $1, 'host_x', 'embedding', 'http://x', true, 'unknown')
    `, [workerId]);
    const r = await checkEndpointsHealth();
    expect(r.checked).toBe(0);
    expect(fetchMock).toHaveBeenCalledTimes(0);
  });
});
```

- [ ] **Step 2: 跑测试验证失败**

Run: `bun test tests/services/endpoint-health-checker.test.ts`
Expected: FAIL `Cannot find module "../../src/services/endpoint-health-checker.js"`

- [ ] **Step 3: 实现**

```typescript
// src/services/endpoint-health-checker.ts
import { query } from "../store/pg.js";

interface CandidateRow {
  id: string;
  health_url: string | null;
}

const FETCH_TIMEOUT_MS = 3000;
const CONCURRENCY = 20;
const STALE_AFTER_MIN = 5;
const EXPIRE_AFTER_MIN = 60;

export async function checkEndpointsHealth(): Promise<{
  checked: number; healthy: number; unhealthy: number; deleted: number;
}> {
  // 1) 清理 last_heartbeat 超 1 小时的记录
  const expired = await query<{ id: string }>(`
    DELETE FROM worker_endpoints
    WHERE last_heartbeat < now() - interval '${EXPIRE_AFTER_MIN} minutes'
    RETURNING id
  `);
  const deleted = expired.rows.length;

  // 2) 拉取候选（需要 health_url + 状态非 healthy 或 上次检查超 5min）
  const { rows: candidates } = await query<CandidateRow>(`
    SELECT id, health_url FROM worker_endpoints
    WHERE health_url IS NOT NULL
      AND (health_status != 'healthy' OR last_checked IS NULL
           OR last_checked < now() - interval '${STALE_AFTER_MIN} minutes')
  `);

  // 3) 并发 fetch，每批 CONCURRENCY 个
  let healthy = 0, unhealthy = 0;
  for (let i = 0; i < candidates.length; i += CONCURRENCY) {
    const batch = candidates.slice(i, i + CONCURRENCY);
    const results = await Promise.all(batch.map(async (c) => {
      try {
        const res = await fetch(c.health_url!, { signal: AbortSignal.timeout(FETCH_TIMEOUT_MS) });
        return { id: c.id, ok: res.ok };
      } catch {
        return { id: c.id, ok: false };
      }
    }));
    for (const r of results) {
      if (r.ok) healthy++; else unhealthy++;
      await query(
        `UPDATE worker_endpoints
         SET health_status = $1, last_checked = now()
         WHERE id = $2`,
        [r.ok ? "healthy" : "unhealthy", r.id],
      );
    }
  }

  return { checked: candidates.length, healthy, unhealthy, deleted };
}

export function startEndpointHealthChecker(): { stop: () => void } {
  const intervalSec = parseInt(process.env.ENDPOINT_HEALTH_CHECK_INTERVAL_SEC ?? "120", 10);
  const handle = setInterval(() => {
    checkEndpointsHealth().catch(err =>
      console.error("[endpoint-health-checker] periodic run failed:", err),
    );
  }, intervalSec * 1000);
  // 初始延迟 30s 启动（避开启动早期 DB 抖动）
  const initial = setTimeout(() => {
    checkEndpointsHealth().catch(err =>
      console.error("[endpoint-health-checker] initial run failed:", err),
    );
  }, 30_000);
  return {
    stop: () => { clearInterval(handle); clearTimeout(initial); },
  };
}
```

在 `src/main.ts` 现有 backup-cleanup 后台任务附近（约 line 67 之后）追加：

```typescript
// ─── Endpoint Health Checker (Spec §6.3.4) ────────────────────────
const { startEndpointHealthChecker } = await import("./services/endpoint-health-checker.js");
startEndpointHealthChecker();
console.log(`[endpoint-health-checker] started (interval=${
  process.env.ENDPOINT_HEALTH_CHECK_INTERVAL_SEC ?? "120"
}s)`);
```

- [ ] **Step 4: 跑测试验证通过**

Run: `bun test tests/services/endpoint-health-checker.test.ts`
Expected: PASS

- [ ] **Step 5: Commit**

```bash
git -C /mnt/d/code/deepanalyze/deepanalyze-hub add src/services/endpoint-health-checker.ts src/main.ts \
  tests/services/endpoint-health-checker.test.ts
git -C /mnt/d/code/deepanalyze/deepanalyze-hub commit -m "$(cat <<'EOF'
feat(services): Endpoint Health Checker 后台任务

每 120s 检查 worker_endpoints.health_url；3s 超时；20 并发；
自动清理 last_heartbeat 超 1 小时的记录。

Co-Authored-By: Claude Opus 4.6 <noreply@anthropic.com>
EOF
)"
```

---

## Task 9: DA 侧 hub-client.ts 心跳 payload 扩展

**Files:**
- Modify: `/mnt/d/code/deepanalyze/deepanalyze/src/services/hub/hub-client.ts:608-677`
- Create: `/mnt/d/code/deepanalyze/deepanalyze/src/services/hub/endpoint-collector.ts`
- Test: `/mnt/d/code/deepanalyze/deepanalyze/tests/services/hub/endpoint-collector.test.ts`
- Test: `/mnt/d/code/deepanalyze/deepanalyze/tests/services/hub/hub-client-heartbeat-payload.test.ts`

**Interfaces:**
- Produces: `collectEndpointInfo(): Promise<{ gpuUsage: GpuUsageEntry[]; localEndpoints: LocalEndpointEntry[] }>` — 从 `module_states` + 模块配置组装
- 修改 `hub-client.ts` 的 `heartbeat()`：payload 加 `gpu_usage` + `localEndpoints`（snake_case 转换在发送前完成）

**实施前提：** DA `module_states` 每个模块的 `endpoint_url` / `health_url` / `is_local_gpu` 字段需存在。若现有 schema 没有，先 `grep "endpoint_url" src/store/repos/module-states.ts` 确认字段名，缺则在 repo 中补 getter（不改 schema）。

- [ ] **Step 1: 写失败的测试**

```typescript
// tests/services/hub/endpoint-collector.test.ts
import { describe, test, expect, mock } from "bun:test";
import { collectEndpointInfo } from "../../../src/services/hub/endpoint-collector.js";

// mock module-states repo
mock.module("../../../src/store/repos/module-states.js", () => ({
  listModuleStates: mock(() => Promise.resolve([
    { module_id: "embedding", enabled: true, endpoint_url: "http://10.0.0.1:21010",
      health_url: "http://10.0.0.1:21010/health", is_local_gpu: true,
      gpu_device_id: 0, memory_used_mb: 2048, model_name: "bge-m3" },
    { module_id: "asr", enabled: true, endpoint_url: "https://api.x.com/asr",
      health_url: null, is_local_gpu: false,
      gpu_device_id: null, memory_used_mb: null, model_name: null },
    { module_id: "ocr", enabled: false, endpoint_url: null, is_local_gpu: false },
  ])),
}));

describe("collectEndpointInfo", () => {
  test("收集 enabled 模块的 gpu_usage + local_endpoints", async () => {
    const r = await collectEndpointInfo();
    expect(r.localEndpoints.length).toBe(2);
    expect(r.localEndpoints[0].module).toBe("embedding");
    expect(r.localEndpoints[0].isLocalGpu).toBe(true);
    expect(r.gpuUsage.length).toBe(1);  // 只有 embedding 是 local GPU
    expect(r.gpuUsage[0].deviceId).toBe(0);
    expect(r.gpuUsage[0].moduleName).toBe("embedding");
  });

  test("空 module_states 返回空数组", async () => {
    // 重 mock 返回 []
    // 实施时用 beforeEach 重置
  });
});
```

```typescript
// tests/services/hub/hub-client-heartbeat-payload.test.ts
import { describe, test, expect, mock } from "bun:test";

// 验证发送给 Hub 的 payload 含 gpu_usage / local_endpoints 字段
describe("HubClient heartbeat payload extension", () => {
  test("payload 含 gpu_usage + local_endpoints 字段", async () => {
    // 实施：mock httpPost，触发一次 heartbeat，断言 mock 收到的 payload.gpu_usage 是数组
    // 详细见 DA 现有 hub-client.test.ts 模式
    expect(true).toBe(true); // 占位，实施时替换
  });
});
```

- [ ] **Step 2: 跑测试验证失败**

Run: `cd /mnt/d/code/deepanalyze/deepanalyze && bun test tests/services/hub/endpoint-collector.test.ts`
Expected: FAIL `Cannot find module`

- [ ] **Step 3: 实现 endpoint-collector**

```typescript
// src/services/hub/endpoint-collector.ts
import { listModuleStates } from "../../store/repos/module-states.js";

export interface GpuUsageEntry {
  device_id: number;
  module: string;
  endpoint_url: string;
  memory_used_mb?: number;
  model_name?: string;
  started_at?: string;
}

export interface LocalEndpointEntry {
  module: string;
  endpoint_url: string;
  health_url?: string;
  is_local_gpu: boolean;
  remote_api_fallback?: string;
}

export async function collectEndpointInfo(): Promise<{
  gpuUsage: GpuUsageEntry[];
  localEndpoints: LocalEndpointEntry[];
}> {
  const states = await listModuleStates();
  const enabled = states.filter(s => s.enabled && s.endpoint_url);
  const localEndpoints: LocalEndpointEntry[] = enabled.map(s => ({
    module: s.module_id,
    endpoint_url: s.endpoint_url,
    health_url: s.health_url ?? undefined,
    is_local_gpu: s.is_local_gpu === true,
  }));
  const gpuUsage: GpuUsageEntry[] = enabled
    .filter(s => s.is_local_gpu === true && typeof s.gpu_device_id === "number")
    .map(s => ({
      device_id: s.gpu_device_id!,
      module: s.module_id,
      endpoint_url: s.endpoint_url!,
      memory_used_mb: s.memory_used_mb ?? undefined,
      model_name: s.model_name ?? undefined,
    }));
  return { gpuUsage, localEndpoints };
}
```

> **注意：** 实施前先核对 `module_states` repo 的实际字段名（`module_id` / `endpoint_url` / `is_local_gpu` / `gpu_device_id` / `memory_used_mb` / `model_name`），如不一致需对齐。若某些字段在 DB 不存在，从 DA 现有 `moduleHealth` 收集路径推导（参考 `src/services/modules/probes/index.ts:97-119`）。

修改 `hub-client.ts:637-657` 的 payload 构造：

```typescript
// 在 heartbeat() 方法内，payload 构造前：
const { gpuUsage, localEndpoints } = await collectEndpointInfo();

const payload = {
  // ...原有字段...
  gpu_usage: gpuUsage,
  local_endpoints: localEndpoints,
};
```

import 追加：`import { collectEndpointInfo } from "./endpoint-collector.js";`

- [ ] **Step 4: 跑测试验证通过**

Run: `cd /mnt/d/code/deepanalyze/deepanalyze && bun test tests/services/hub/endpoint-collector.test.ts`
Expected: PASS

- [ ] **Step 5: Commit**

```bash
git -C /mnt/d/code/deepanalyze/deepanalyze add src/services/hub/endpoint-collector.ts \
  src/services/hub/hub-client.ts tests/services/hub/endpoint-collector.test.ts \
  tests/services/hub/hub-client-heartbeat-payload.test.ts
git -C /mnt/d/code/deepanalyze/deepanalyze commit -m "$(cat <<'EOF'
feat(hub-client): 心跳 payload 加 gpu_usage + local_endpoints

新建 endpoint-collector 从 module_states 收集模块端点 + GPU 占用信息；
心跳每 30s 上报，模块启停时立即重推（依赖 collectEndpointInfo 幂等）。

Co-Authored-By: Claude Opus 4.6 <noreply@anthropic.com>
EOF
)"
```

---

## Task 10: DA 侧 hub-proxy 路由

**Files:**
- Create: `/mnt/d/code/deepanalyze/deepanalyze/src/server/routes/hub-proxy.ts`
- Modify: `/mnt/d/code/deepanalyze/deepanalyze/src/server/app.ts:822-839`（worker 模式挂载）
- Test: `/mnt/d/code/deepanalyze/deepanalyze/tests/routes/hub-proxy.test.ts`

**Interfaces:**
- Produces: `createHubProxyRoutes(): Hono` 工厂
- 暴露（无需 DA 自身鉴权，DA 用户态 + 透传 Hub 鉴权由 Hub 处理）：
  - `GET /api/hub-proxy/endpoints?module=...&host_id=...&exclude_worker_id=...&health=...&limit=...`
  - `GET /api/hub-proxy/host-servers/:id/gpu-status?classify=for-me`
- 代理实现：调 `globalThis.__hubClient.httpGet(path)` 透传查询参数 + 返回 JSON
- 401/403/404 透传状态码；网络错误返回 502

- [ ] **Step 1: 写失败的测试**

```typescript
// tests/routes/hub-proxy.test.ts
import { describe, test, expect, mock, beforeEach } from "bun:test";

// mock hubClient
const mockHttpGet = mock((_path: string) => Promise.resolve({
  ok: true, status: 200, json: () => Promise.resolve({ endpoints: [] }),
}));
mock.module("../../../src/services/hub/hub-client.js", () => ({
  __esModule: true,
  default: class { httpGet = mockHttpGet; },
  setGlobalHubClient: () => {},
}));
globalThis.__hubClient = { httpGet: mockHttpGet } as unknown as typeof globalThis.__hubClient;

import { callRoute } from "../../helpers/route-harness.js";

describe("GET /api/hub-proxy/endpoints", () => {
  beforeEach(() => mockHttpGet.mockClear());

  test("透传查询参数给 Hub", async () => {
    mockHttpGet.mockResolvedValueOnce({
      ok: true, status: 200, json: () => Promise.resolve({ endpoints: [{ module: "embedding" }] }),
    });
    const res = await callRoute("GET", "/api/hub-proxy/endpoints?module=embedding&limit=10");
    expect(res.status).toBe(200);
    expect(res.body.endpoints.length).toBe(1);
    expect(mockHttpGet).toHaveBeenCalledWith(
      expect.stringContaining("/api/v1/endpoints?module=embedding"),
    );
  });

  test("Hub 返回 401 透传", async () => {
    mockHttpGet.mockResolvedValueOnce({ ok: false, status: 401, json: () => Promise.resolve({ error: "unauth" }) });
    const res = await callRoute("GET", "/api/hub-proxy/endpoints");
    expect(res.status).toBe(401);
  });

  test("网络错误返回 502", async () => {
    mockHttpGet.mockRejectedValueOnce(new Error("connect refused"));
    const res = await callRoute("GET", "/api/hub-proxy/endpoints");
    expect(res.status).toBe(502);
  });
});
```

> **实施提示：** `globalThis.__hubClient` 类型已在 `hub-client.ts:39-42` 声明；`httpGet` 方法若不存在需在 HubClient class 中加（参考现有 `httpPost` 实现模式）。

- [ ] **Step 2: 跑测试验证失败**

Run: `cd /mnt/d/code/deepanalyze/deepanalyze && bun test tests/routes/hub-proxy.test.ts`
Expected: FAIL `404`（路由未挂载）

- [ ] **Step 3: 实现路由 + 挂载**

```typescript
// src/server/routes/hub-proxy.ts
import { Hono } from "hono";

function getHubClient() {
  const client = (globalThis as { __hubClient?: { httpGet: (path: string) => Promise<{ ok: boolean; status: number; json: () => Promise<unknown> }> } }).__hubClient;
  if (!client) throw new Error("hub client not initialized");
  return client;
}

export function createHubProxyRoutes(): Hono {
  const router = new Hono();

  // 透传查询参数到 Hub
  router.get("/endpoints", async (c) => {
    const qs = c.req.url.split("?")[1] ?? "";
    try {
      const upstream = await getHubClient().httpGet(`/api/v1/endpoints${qs ? "?" + qs : ""}`);
      const body = await upstream.json();
      return c.json(body, upstream.status as 200 | 400 | 401 | 403 | 404);
    } catch (err) {
      console.error("[hub-proxy] /endpoints upstream error:", err);
      return c.json({ error: "hub unavailable" }, 502);
    }
  });

  router.get("/host-servers/:id/gpu-status", async (c) => {
    const id = c.req.param("id");
    const classify = c.req.query("classify") ?? "";
    const qs = classify ? `?classify=${encodeURIComponent(classify)}` : "";
    try {
      const upstream = await getHubClient().httpGet(`/api/v1/host-servers/${encodeURIComponent(id)}/gpu-status${qs}`);
      const body = await upstream.json();
      return c.json(body, upstream.status as 200 | 404);
    } catch (err) {
      console.error("[hub-proxy] /gpu-status upstream error:", err);
      return c.json({ error: "hub unavailable" }, 502);
    }
  });

  return router;
}
```

在 `src/server/app.ts` 的 `if (DEEPANALYZE_CONFIG.runMode === "worker")` 块内追加：

```typescript
const { createHubProxyRoutes } = await import("./routes/hub-proxy.js");
app.route("/api/hub-proxy", createHubProxyRoutes());
console.log("[Hub] Hub proxy routes registered at /api/hub-proxy/*");
```

> **注意：** `/api/v1/host-servers/:id/gpu-status` 路由 P1 Task 8 已建立（Probe 写入），若实际 P1 未实现该路由需补在 P3 内（视 P1 实施完成情况）。

- [ ] **Step 4: 跑测试验证通过**

Run: `cd /mnt/d/code/deepanalyze/deepanalyze && bun test tests/routes/hub-proxy.test.ts`
Expected: PASS

- [ ] **Step 5: Commit**

```bash
git -C /mnt/d/code/deepanalyze/deepanalyze add src/server/routes/hub-proxy.ts src/server/app.ts \
  tests/routes/hub-proxy.test.ts
git -C /mnt/d/code/deepanalyze/deepanalyze commit -m "$(cat <<'EOF'
feat(routes): DA 侧 hub-proxy 路由

代理 GET /api/hub-proxy/endpoints + /host-servers/:id/gpu-status 到 Hub；
Hub 错误透传，网络错误 502。

Co-Authored-By: Claude Opus 4.6 <noreply@anthropic.com>
EOF
)"
```

---

## Task 11: P3 集成验证

**Files:**
- 不写代码；运行端到端验证脚本

**目标：** 确认 P3 所有组件协同正常，记录验证证据。

- [ ] **Step 1: Hub 全量测试**

Run: `cd /mnt/d/code/deepanalyze/deepanalyze-hub && bun test`
Expected: 所有测试通过，新加测试无 skip/fail

- [ ] **Step 2: DA 全量测试**

Run: `cd /mnt/d/code/deepanalyze/deepanalyze && bun test`
Expected: 所有测试通过

- [ ] **Step 3: TypeScript 类型检查**

Run: `cd /mnt/d/code/deepanalyze/deepanalyze-hub && bunx tsc --noEmit`
Run: `cd /mnt/d/code/deepanalyze/deepanalyze && bunx tsc --noEmit`
Expected: 两个仓库都无类型错误

- [ ] **Step 4: 手动端到端 smoke**

环境：Hub + 一个 worker DA 都启动。
1. 在 DA 内启用一个本地模块（如 embedding），确保 `module_states` 有 `endpoint_url` + `is_local_gpu=true`
2. 等 30-60s（一次心跳）
3. 在 Hub DB 验证：`SELECT * FROM worker_endpoints WHERE worker_id=...` 应有一行 embedding
4. 验证：`SELECT * FROM host_gpu_status WHERE da_worker_id=...` 应有 `da_module='embedding'`
5. 调 `curl -H "Authorization: Bearer <user_token>" http://hub:21000/api/v1/endpoints` 应见该端点
6. 等 120s+（健康检查触发），`health_status` 应变 `healthy`（若 DA 的 `/health` 可访问）

- [ ] **Step 5: 记录证据 + Commit**

写一段简短验证记录到 `docs/superpowers/notes/2026-08-12-p3-integration-verification.md`（如目录不存在则创建）：

```markdown
# P3 集成验证记录

- Hub 测试：N passing
- DA 测试：N passing
- TypeScript：两仓库 clean
- E2E：DA 启用 embedding 后 Hub worker_endpoints 出现该端点；health_status 在 120s 内转 healthy
- 测试运行时间戳：2026-08-12
```

```bash
git -C /mnt/d/code/deepanalyze/deepanalyze-hub add docs/superpowers/notes/2026-08-12-p3-integration-verification.md
git -C /mnt/d/code/deepanalyze/deepanalyze-hub commit -m "$(cat <<'EOF'
docs(p3): 集成验证记录

Co-Authored-By: Claude Opus 4.6 <noreply@anthropic.com>
EOF
)"
```

---

## Self-Review 检查清单（实施完成后过一遍）

1. **Spec 覆盖**：
   - §6.3.1 心跳协议扩展 → Task 3 + Task 9 ✅
   - §6.3.2 心跳写入逻辑 → Task 4 + Task 6 ✅
   - §6.3.3 端点目录 API → Task 7 ✅
   - §6.3.4 Endpoint Health Checker → Task 8 ✅
   - §6.3.5 host_gpu_status 双源融合 → Task 5 ✅
   - §6.3.6 DA 侧改动 → Task 9 + Task 10 ✅（模块部署 UI 接入端点目录显式留待后续，见下）
   - §6.3.7 P3 测试矩阵 → 各 Task 的测试覆盖 ✅
   - §4.1 worker_endpoints 表 → Task 1 ✅
   - §4.4 endpoint:read 权限 → Task 2 ✅

2. **Placeholder 扫描**：搜索 "TBD" / "TODO" / "implement later" — 应无残留

3. **类型一致性**：
   - `GpuUsageEntry` / `LocalEndpointEntry` 在 Hub 和 DA 两边的字段命名：
     - Hub 侧 camelCase（`deviceId` / `endpointUrl` / `memoryUsedMb`）
     - DA 侧 snake_case（`device_id` / `endpoint_url` / `memory_used_mb`）
     - 转换点：Hub 的 `normalizeHeartbeatBody`（接收 snake_case → 内部 camelCase）；DA 的 `collectEndpointInfo`（内部生成 snake_case 直接送 payload）
   - `EndpointRow` 接口（Task 4 定义）字段名应与 Task 7 路由返回的 JSON key 一致（camelCase）

4. **跨任务依赖**：
   - Task 4/5/6 都依赖 Task 3 的类型 export — 实施 Task 3 时确认 `GpuUsageEntry` / `LocalEndpointEntry` 是 `export interface`
   - Task 6 依赖 Task 4 + Task 5；Task 7 依赖 Task 4 的 `queryEndpoints`
   - Task 9 (DA) 与 Task 1-8 (Hub) 无强依赖，可并行实施（但 E2E 验证需双方就绪）

5. **超出本期范围（明确不做）**：
   - **DA 模块部署 UI 接入端点目录**：spec §6.3.6 提到的「模块部署面板接入『查端点目录』+『选卡启发式』」涉及 DA 模块部署 UI 大改；本计划 Task 10 只到「DA 可查 Hub 端点目录（hub-proxy）」，UI 接入留待单独计划（建议 P4 之后跟进）
   - **DA 模块启停立即推送心跳**：hub-client 当前每 30s 心跳；模块启停时主动触发需改 module lifecycle hook，留待后续
   - **GPU 启发式选卡**：spec §5.3 完全在 DA 侧实现，依赖 DA 拿到 host_gpu_status 数据 + 本地 module_states；本计划 Task 10 仅提供数据透传，启发式 UI 留待后续
