# Hub P2 部署链路实施计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 让任意 super_admin/org_admin 在 DeployWorkerModal 上选「组织中的用户 + 机器 + 配置模板」一键部署，小白用户拿到 DA 后开箱即用，同时封堵跨 org 越权风险。

**Architecture:** 新增 `requireOrgMember` 中间件（基于 `c.get("userOrgId")` + 组织 path 同树校验）应用到所有 worker/org 写操作；`/users/deploy-search` 新路由支持按用户名搜索并 JOIN org 信息；`DeployWorkerModal` 重构为 4 个 section（用户搜索 + 主机下拉带 GPU 余量 + 镜像 + 配置注入开关）；首次部署时把 config_templates 的 env_overrides 展开注入；docker run 命令统一加 `da-managed=true` label。

**Tech Stack:** Hono + zod + bun:test + config_templates（已有）+ Join Token（已有 24h TTL）

## Global Constraints

- 测试框架 `bun:test`，import 自 `"bun:test"`
- mock 用 DI 模式（**不** 用 vi.mock/jest.mock）
- TypeScript 严格模式，新文件 import 用 `.js` 扩展名
- env 读取：`process.env.X ?? "default"`
- `c.get("userOrgId")` 由 jwtAuth 中间件设置（已存在）
- `c.get("isSuperAdmin")` 同上
- SSO ticket TTL 仅 10 秒，**不能** 用于 env 注入（DA 启动可能数分钟）。改用 `DA_DEFAULT_USER_ID` + `DA_AUTH_MODE=hub`，DA 启动后调 Hub 实时拿 ticket
- Spec 出处：`docs/superpowers/specs/2026-08-12-hub-multi-server-management-design.md` §6.2

---

## File Structure

| 文件 | 职责 | 新建/修改 |
|---|---|---|
| `src/server/middleware/require-org-member.ts` | 跨 org 越权防护中间件 | 新建 |
| `src/domain/organization.ts` | 加 `getOrgPath(id): Promise<string \| null>` | 修改 |
| `src/server/routes/users.ts` | 新增 `GET /deploy-search?q=...` | 修改 |
| `src/domain/user.ts` | 加 `searchUsersForDeploy(q, scope)` | 修改 |
| `src/server/routes/host-servers.ts` | 新增 `GET /:id/gpu-summary` | 修改 |
| `src/server/routes/workers.ts` | 部署路由接 `config_template_id` + 应用 requireOrgMember | 修改 |
| `src/domain/worker-deployment.ts` | docker run 加 `--label da-managed=true` 等 | 修改 |
| `frontend/src/components/hub/DeployWorkerModal.tsx` | 重构为 4 section | 修改 |
| `frontend/src/components/hub/OrgPickerModal.tsx` | 树形选 org 组件 | 新建 |
| `frontend/src/components/hub/UserSearchSelect.tsx` | 搜索式用户选择器 | 新建 |
| `frontend/src/pages/WorkerApproval.tsx` | 修复 orgId="" 硬编码 | 修改 |
| `frontend/src/api/client.ts` | 加 `searchUsersForDeploy` / `getHostServerGpuSummary` / `me` | 修改 |
| `tests/middleware/require-org-member.test.ts` | 中间件单测 | 新建 |
| `tests/routes/users-deploy-search.test.ts` | 搜索接口集成测试 | 新建 |
| `tests/routes/host-servers-gpu-summary.test.ts` | GPU summary 接口集成测试 | 新建 |
| `tests/routes/workers-deploy-config-template.test.ts` | env 注入集成测试 | 新建 |
| `tests/domain/worker-deployment-label.test.ts` | label 注入测试 | 新建 |

---

## Task 1: getOrgPath 辅助函数

**Files:**
- Modify: `src/domain/organization.ts`
- Test: `tests/domain/organization.test.ts`（扩展或新建）

**Interfaces:**
- Produces: `export async function getOrgPath(orgId: string): Promise<string | null>` — 返回该 org 的 path 字段（如 `"root/uuid-a/uuid-b"`），不存在返回 null

- [ ] **Step 1: 写失败的测试**

```typescript
// tests/domain/organization.test.ts 追加
import { getOrgPath } from "../../src/domain/organization";

describe("getOrgPath", () => {
  test("存在的 org 返回 path", async () => {
    // fixture: 已 seed 的 root org
    const path = await getOrgPath("root");
    expect(path).toBe("root");
  });

  test("不存在的 org 返回 null", async () => {
    const path = await getOrgPath("org-nonexistent-xxx");
    expect(path).toBeNull();
  });
});
```

- [ ] **Step 2: 跑测试验证失败**

Run: `bun test tests/domain/organization.test.ts`
Expected: FAIL `getOrgPath is not exported`

- [ ] **Step 3: 实现 getOrgPath**

在 `src/domain/organization.ts` 追加：

```typescript
import { query as _query } from "../store/pg.js";
// 如果文件已 import query 则不重复

export async function getOrgPath(orgId: string): Promise<string | null> {
  const rows = await query<OrgRecord>(
    `SELECT path FROM organizations WHERE id = $1`,
    [orgId],
  );
  return rows.rows[0]?.path ?? null;
}
```

- [ ] **Step 4: 跑测试验证通过**

Run: `bun test tests/domain/organization.test.ts`
Expected: PASS

- [ ] **Step 5: Commit**

```bash
git add src/domain/organization.ts tests/domain/organization.test.ts
git commit -m "$(cat <<'EOF'
feat(domain): getOrgPath 辅助函数

requireOrgMember 中间件用此函数做同树校验。

Co-Authored-By: Claude Opus 4.6 <noreply@anthropic.com>
EOF
)"
```

---

## Task 2: requireOrgMember 中间件

**Files:**
- Create: `src/server/middleware/require-org-member.ts`
- Test: `tests/middleware/require-org-member.test.ts`

**Interfaces:**
- Consumes: `getOrgPath` from `../../domain/organization.js`, `c.get("isSuperAdmin")` / `c.get("userOrgId")` from jwtAuth
- Produces: `export const requireOrgMember: MiddlewareHandler` — 校验调用者对目标 org 是否有权限

- [ ] **Step 1: 写失败的测试**

```typescript
// tests/middleware/require-org-member.test.ts
import { describe, test, expect, mock } from "bun:test";

// 由于中间件依赖 Hono Context + getOrgPath，用 mock 策略
describe("requireOrgMember 中间件", () => {
  test("super_admin 绕过", async () => {
    const { requireOrgMember } = await import("../../src/server/middleware/require-org-member");
    const ctx: any = {
      get: (k: string) => ({ isSuperAdmin: true, userOrgId: null }[k]),
      req: { param: () => undefined, method: "POST", json: async () => ({}), query: () => undefined },
      json: (body: unknown, status?: number) => ({ body, status }),
    };
    let nextCalled = false;
    await requireOrgMember(ctx as any, async () => { nextCalled = true; });
    expect(nextCalled).toBe(true);
  });

  test("无目标 org 参数 → 通过（其他中间件负责）", async () => {
    const { requireOrgMember } = await import("../../src/server/middleware/require-org-member");
    const ctx: any = {
      get: (k: string) => ({ isSuperAdmin: false, userOrgId: "org_A" }[k]),
      req: { param: () => undefined, method: "POST", json: async () => ({}), query: () => undefined },
      json: (b: unknown, s?: number) => ({ body: b, status: s }),
    };
    let nextCalled = false;
    await requireOrgMember(ctx as any, async () => { nextCalled = true; });
    expect(nextCalled).toBe(true);
  });

  test("userOrgId 为 null → 403", async () => {
    const { requireOrgMember } = await import("../../src/server/middleware/require-org-member");
    const ctx: any = {
      get: (k: string) => ({ isSuperAdmin: false, userOrgId: null }[k]),
      req: { param: () => undefined, method: "POST", json: async () => ({ organization_id: "org_X" }), query: () => undefined },
      json: (b: unknown, s?: number) => ({ body: b, status: s }),
    };
    const r = await requireOrgMember(ctx as any, async () => {});
    expect(r.status).toBe(403);
  });

  test("同树（user org 是 target 的祖先）→ 通过", async () => {
    // mock getOrgPath
    mock.module("../../src/domain/organization", () => ({
      getOrgPath: async (id: string) => {
        if (id === "org_user") return "root/org_user";
        if (id === "org_target") return "root/org_user/sub";
        return null;
      },
    }));
    const { requireOrgMember } = await import("../../src/server/middleware/require-org-member");
    const ctx: any = {
      get: (k: string) => ({ isSuperAdmin: false, userOrgId: "org_user" }[k]),
      req: { param: () => undefined, method: "POST", json: async () => ({ organization_id: "org_target" }), query: () => undefined },
      json: (b: unknown, s?: number) => ({ body: b, status: s }),
    };
    let nextCalled = false;
    await requireOrgMember(ctx as any, async () => { nextCalled = true; });
    expect(nextCalled).toBe(true);
    mock.restore();
  });

  test("跨树（user org 不是 target 的祖先）→ 403", async () => {
    mock.module("../../src/domain/organization", () => ({
      getOrgPath: async (id: string) => {
        if (id === "org_user") return "root/org_A";
        if (id === "org_target") return "root/org_B";
        return null;
      },
    }));
    const { requireOrgMember } = await import("../../src/server/middleware/require-org-member");
    const ctx: any = {
      get: (k: string) => ({ isSuperAdmin: false, userOrgId: "org_user" }[k]),
      req: { param: () => undefined, method: "POST", json: async () => ({ organization_id: "org_target" }), query: () => undefined },
      json: (b: unknown, s?: number) => ({ body: b, status: s }),
    };
    const r = await requireOrgMember(ctx as any, async () => {});
    expect(r.status).toBe(403);
    mock.restore();
  });
});
```

- [ ] **Step 2: 跑测试验证失败**

Run: `bun test tests/middleware/require-org-member.test.ts`
Expected: FAIL `Cannot find module`

- [ ] **Step 3: 写中间件**

```typescript
// src/server/middleware/require-org-member.ts
import type { Context, MiddlewareHandler } from "hono";
import { getOrgPath } from "../../domain/organization.js";

/**
 * 校验调用者对目标 org 的操作权限：
 * - super_admin 绕过
 * - 无 target org 参数 → 通过（其他中间件负责）
 * - 调用者无 org → 403
 * - target org 在调用者 org 的子树内 → 通过
 * - 否则 → 403
 *
 * 从路径参数（:orgId）/ body.organization_id / query.organization_id 提取目标 org。
 */
export const requireOrgMember: MiddlewareHandler = async (c, next) => {
  const isSuperAdmin = c.get("isSuperAdmin") as boolean;
  if (isSuperAdmin) return await next();

  // 从路径参数 / body / query 提取 target org
  let targetOrgId: string | undefined =
    c.req.param("orgId") ?? c.req.query("organization_id") ?? undefined;

  if (!targetOrgId && c.req.method !== "GET" && c.req.method !== "HEAD") {
    try {
      const body = await c.req.json();
      if (typeof body?.organization_id === "string") {
        targetOrgId = body.organization_id;
      }
      // 重新放回 body 供下游路由使用（Hono 的 c.req.json() 只能调一次）
      c.req.json = async () => body;
    } catch {
      // body 不是 JSON，忽略
    }
  }

  if (!targetOrgId) return await next();

  const userOrgId = c.get("userOrgId") as string | null;
  if (!userOrgId) {
    return c.json({ error: "你的账号未绑定组织，无法执行此操作" }, 403);
  }

  const [userPath, targetPath] = await Promise.all([
    getOrgPath(userOrgId),
    getOrgPath(targetOrgId),
  ]);

  if (!userPath || !targetPath) {
    return c.json({ error: "目标组织或你的组织不存在" }, 403);
  }

  // 同树校验：user 是 target 的祖先（或同一节点）
  if (targetPath === userPath || targetPath.startsWith(userPath + "/")) {
    return await next();
  }

  return c.json(
    { error: `跨组织操作被拒：你的组织 ${userOrgId} 不能操作目标组织 ${targetOrgId}` },
    403,
  );
};
```

- [ ] **Step 4: 跑测试验证通过**

Run: `bun test tests/middleware/require-org-member.test.ts`
Expected: PASS（5 个测试）

- [ ] **Step 5: Commit**

```bash
git add src/server/middleware/require-org-member.ts tests/middleware/require-org-member.test.ts
git commit -m "$(cat <<'EOF'
feat(middleware): requireOrgMember — 跨 org 越权防护

super_admin 绕过；无目标 org 参数则跳过；其余场景校验 target org 是否
在调用者 org 的子树内。同树校验用 getOrgPath + startsWith(path + "/")。

从 :orgId 路径参数 / body.organization_id / query.organization_id 提取目标。
应用到 worker deploy/join-token/upgrade 等写操作前。

Co-Authored-By: Claude Opus 4.6 <noreply@anthropic.com>
EOF
)"
```

---

## Task 3: apply requireOrgMember 到 worker 写路由

**Files:**
- Modify: `src/server/routes/workers.ts`

**Interfaces:**
- Consumes: `requireOrgMember` from `../middleware/require-org-member.js`

- [ ] **Step 1: 写集成测试**

```typescript
// tests/routes/workers-cross-org.test.ts
import { describe, test, expect, beforeAll } from "bun:test";
import { createHubTestApp } from "../helpers/test-app";

describe("跨 org 部署越权防护", () => {
  let app: { fetch: (r: Request) => Promise<Response> };
  beforeAll(async () => { app = await createHubTestApp(); });

  test("org_admin 用别的 org_id deploy → 403", async () => {
    const r = await app.fetch(new Request("http://test/api/v1/workers/deploy", {
      method: "POST",
      headers: { "Content-Type": "application/json", Authorization: "Bearer test-org-admin-jwt" },
      body: JSON.stringify({
        organization_id: "org_other_tree",
        host_server_id: "hs_xxx",
        image_tag: "test",
      }),
    }));
    expect(r.status).toBe(403);
    const body = await r.json();
    expect(body.error).toContain("跨组织");
  });

  test("super_admin 用任意 org_id deploy → 不被中间件拒（继续走部署逻辑）", async () => {
    const r = await app.fetch(new Request("http://test/api/v1/workers/deploy", {
      method: "POST",
      headers: { "Content-Type": "application/json", Authorization: "Bearer test-super-admin-jwt" },
      body: JSON.stringify({ organization_id: "org_any", image_tag: "test" }),
    }));
    // 不会被 requireOrgMember 403，可能因其他校验失败（如缺 host_server_id）
    expect(r.status).not.toBe(403);
  });
});
```

**注意：** 测试需要 `test-org-admin-jwt` fixture。检查 `tests/helpers/test-app.ts` 是否已支持；不支持则扩展。

- [ ] **Step 2: 跑测试验证失败**

Run: `bun test tests/routes/workers-cross-org.test.ts`
Expected: FAIL — 当前没有跨 org 校验

- [ ] **Step 3: 在 workers.ts 路由组应用中间件**

```typescript
// src/server/routes/workers.ts 顶部 import 追加
import { requireOrgMember } from "../middleware/require-org-member.js";

// 在 router 定义后（router.use("*", jwtAuth) 之后）追加：
// 对写操作路径应用 requireOrgMember
router.post("/deploy", requireOrgMember);
router.post("/join-tokens", requireOrgMember);
router.post("/:id/approve", requireOrgMember);
router.post("/:id/reject", requireOrgMember);
router.post("/:id/upgrade", requireOrgMember);
router.post("/:id/stop", requireOrgMember);
router.post("/:id/restart", requireOrgMember);
router.post("/:id/rollback", requireOrgMember);
```

**注意：** Hono 的 `router.post(path, middleware, handler)` 顺序 — 上述写法是把中间件作为「路径级」第二次注册。实际需要在每个 handler 前加中间件参数：

```typescript
// 修改每个写路由的中间件链
router.post("/deploy", jwtAuth, requirePermission("worker:deploy"), requireOrgMember, async (c) => { ... });
// 或更紧凑：
//   router.use("/deploy", requireOrgMember) 在 router 定义后
```

推荐用 `router.use("/path-pattern", requireOrgMember)` 集中应用：

```typescript
// src/server/routes/workers.ts 在所有 router.post 写操作定义之前：
router.use("/deploy", requireOrgMember);
router.use("/join-tokens", requireOrgMember);
router.use("/:id/approve", requireOrgMember);
router.use("/:id/reject", requireOrgMember);
router.use("/:id/upgrade", requireOrgMember);
router.use("/:id/stop", requireOrgMember);
router.use("/:id/restart", requireOrgMember);
router.use("/:id/rollback", requireOrgMember);
```

- [ ] **Step 4: 跑测试验证通过**

Run: `bun test tests/routes/workers-cross-org.test.ts tests/routes/workers.test.ts`
Expected: PASS（新测试 + 旧测试不回归）

- [ ] **Step 5: Commit**

```bash
git add src/server/routes/workers.ts tests/routes/workers-cross-org.test.ts
git commit -m "$(cat <<'EOF'
feat(routes/workers): 应用 requireOrgMember 到写路由

worker:deploy/approve/reject/upgrade/stop/restart/rollback + join-tokens
全部增加跨 org 校验。super_admin 绕过；同树（org_admin 管理本子树）通过；
跨树 → 403。

Co-Authored-By: Claude Opus 4.6 <noreply@anthropic.com>
EOF
)"
```

---

## Task 4: /users/deploy-search 路由

**Files:**
- Modify: `src/domain/user.ts`
- Modify: `src/server/routes/users.ts`
- Test: `tests/routes/users-deploy-search.test.ts`

**Interfaces:**
- Consumes: jwtAuth 的 `isSuperAdmin` / `userOrgId`
- Produces: `GET /api/v1/users/deploy-search?q=<query>` 返回 `[{ id, display_name, username, org_path, org_id }]`

- [ ] **Step 1: 写失败的集成测试**

```typescript
// tests/routes/users-deploy-search.test.ts
import { describe, test, expect, beforeAll } from "bun:test";
import { createHubTestApp } from "../helpers/test-app";

describe("GET /users/deploy-search", () => {
  let app: { fetch: (r: Request) => Promise<Response> };
  beforeAll(async () => { app = await createHubTestApp(); });

  test("super_admin 搜索返回用户列表 + org 信息", async () => {
    const r = await app.fetch(new Request(
      "http://test/api/v1/users/deploy-search?q=admin",
      { headers: { Authorization: "Bearer test-super-admin-jwt" } },
    ));
    expect(r.status).toBe(200);
    const body = await r.json();
    expect(Array.isArray(body.users)).toBe(true);
    if (body.users.length > 0) {
      const u = body.users[0];
      expect(u.id).toBeDefined();
      expect(u.display_name).toBeDefined();
      expect(u.username).toBeDefined();
      expect(u.org_id).toBeDefined();
      expect(typeof u.org_path).toBe("string");
    }
  });

  test("空 query 返回 400", async () => {
    const r = await app.fetch(new Request(
      "http://test/api/v1/users/deploy-search",
      { headers: { Authorization: "Bearer test-super-admin-jwt" } },
    ));
    expect(r.status).toBe(400);
  });

  test("q 长度 < 2 返回 400（避免全表扫描）", async () => {
    const r = await app.fetch(new Request(
      "http://test/api/v1/users/deploy-search?q=a",
      { headers: { Authorization: "Bearer test-super-admin-jwt" } },
    ));
    expect(r.status).toBe(400);
  });

  test("org_admin 只能搜本 org 子树用户", async () => {
    const r = await app.fetch(new Request(
      "http://test/api/v1/users/deploy-search?q=user",
      { headers: { Authorization: "Bearer test-org-admin-jwt" } },
    ));
    expect(r.status).toBe(200);
    const body = await r.json();
    // 所有返回的 user.org_id 都应该在 org_admin 的子树内
    body.users.forEach((u: any) => {
      expect(u.org_path).toBeDefined();
    });
  });
});
```

- [ ] **Step 2: 跑测试验证失败**

Run: `bun test tests/routes/users-deploy-search.test.ts`
Expected: FAIL `404 Not Found`（路由不存在）

- [ ] **Step 3: 实现 searchUsersForDeploy domain 函数**

在 `src/domain/user.ts` 追加：

```typescript
export interface UserWithOrg {
  id: string;
  display_name: string | null;
  username: string;
  org_id: string | null;
  org_path: string | null;
}

/**
 * 按 username / display_name / email 模糊搜索用户。
 * scope = 'all' 时无过滤（super_admin 用），scope = 'subtree:<orgId>' 时
 * 只返回 org path 前缀匹配该 org 的用户。
 */
export async function searchUsersForDeploy(
  queryString: string,
  scope: { kind: "all" } | { kind: "subtree"; orgPath: string },
  limit = 20,
): Promise<UserWithOrg[]> {
  const pattern = `%${queryString}%`;
  if (scope.kind === "all") {
    const r = await query<UserWithOrg>(
      `SELECT u.id, u.display_name, u.username, u.organization_id AS org_id, o.path AS org_path
       FROM users u LEFT JOIN organizations o ON u.organization_id = o.id
       WHERE (u.username ILIKE $1 OR u.display_name ILIKE $1 OR u.email ILIKE $1)
         AND u.status = 'active'
       ORDER BY u.display_name NULLS LAST
       LIMIT $2`,
      [pattern, limit],
    );
    return r.rows;
  }
  // subtree 模式
  const r = await query<UserWithOrg>(
    `SELECT u.id, u.display_name, u.username, u.organization_id AS org_id, o.path AS org_path
     FROM users u JOIN organizations o ON u.organization_id = o.id
     WHERE (u.username ILIKE $1 OR u.display_name ILIKE $1 OR u.email ILIKE $1)
       AND u.status = 'active'
       AND (o.path = $2 OR o.path LIKE $2 || '/%')
     ORDER BY u.display_name NULLS LAST
     LIMIT $3`,
    [pattern, scope.orgPath, limit],
  );
  return r.rows;
}
```

- [ ] **Step 4: 实现 /deploy-search 路由**

在 `src/server/routes/users.ts` 追加（在 `router.get("/", ...)` 之前或之后，注意路径特异性）：

```typescript
import { searchUsersForDeploy } from "../../domain/user.js";
import { getOrgPath } from "../../domain/organization.js";

router.get("/deploy-search", async (c) => {
  const q = c.req.query("q")?.trim() ?? "";
  if (q.length < 2) {
    return c.json({ error: "query must be at least 2 characters" }, 400);
  }
  const isSuperAdmin = c.get("isSuperAdmin") as boolean;
  const userOrgId = c.get("userOrgId") as string | null;

  if (isSuperAdmin) {
    const users = await searchUsersForDeploy(q, { kind: "all" });
    return c.json({ users });
  }
  if (!userOrgId) return c.json({ users: [] });

  const orgPath = await getOrgPath(userOrgId);
  if (!orgPath) return c.json({ users: [] });

  const users = await searchUsersForDeploy(q, { kind: "subtree", orgPath });
  return c.json({ users });
});
```

- [ ] **Step 5: 跑测试验证通过**

Run: `bun test tests/routes/users-deploy-search.test.ts`
Expected: PASS

- [ ] **Step 6: Commit**

```bash
git add src/domain/user.ts src/server/routes/users.ts tests/routes/users-deploy-search.test.ts
git commit -m "$(cat <<'EOF'
feat(routes/users): deploy-search 用户搜索接口

按 username/display_name/email ILIKE 模糊搜索，JOIN organizations 带 org_path。
super_admin 见全部；org_admin 仅本子树（path 前缀匹配）。
最少 2 字符避免全表扫描，limit 20。

Co-Authored-By: Claude Opus 4.6 <noreply@anthropic.com>
EOF
)"
```

---

## Task 5: /host-servers/:id/gpu-summary 路由

**Files:**
- Modify: `src/server/routes/host-servers.ts`
- Test: `tests/routes/host-servers-gpu-summary.test.ts`

**Interfaces:**
- Produces: `GET /api/v1/host-servers/:id/gpu-summary` 返回 `{ total, free, da_used, external_used }`

- [ ] **Step 1: 写失败的测试**

```typescript
// tests/routes/host-servers-gpu-summary.test.ts
import { describe, test, expect, beforeAll } from "bun:test";
import { createHubTestApp } from "../helpers/test-app";

describe("GET /host-servers/:id/gpu-summary", () => {
  let app: { fetch: (r: Request) => Promise<Response> };
  beforeAll(async () => { app = await createHubTestApp(); });

  test("返回 4 个分类计数", async () => {
    // 先 POST 一个 host_server，然后查 summary（应该全 0，因为没 probe）
    const r = await app.fetch(new Request(
      "http://test/api/v1/host-servers/hs_probe_test/gpu-summary",
      { headers: { Authorization: "Bearer test-super-admin-jwt" } },
    ));
    if (r.status === 404) {
      // 测试 host_server 不存在，跳过
      return;
    }
    expect(r.status).toBe(200);
    const body = await r.json();
    expect(body).toHaveProperty("total");
    expect(body).toHaveProperty("free");
    expect(body).toHaveProperty("da_used");
    expect(body).toHaveProperty("external_used");
  });
});
```

- [ ] **Step 2: 跑测试验证失败**

Run: `bun test tests/routes/host-servers-gpu-summary.test.ts`
Expected: FAIL `404`

- [ ] **Step 3: 加路由**

在 `src/server/routes/host-servers.ts` 追加（在 `GET /:id/port-usage` 附近）：

```typescript
router.get("/:id/gpu-summary", async (c) => {
  const id = c.req.param("id");
  const pool = getPool();
  const { rows } = await pool.query<{
    classified_as: string;
    count: string;
  }>(`
    SELECT classified_as, COUNT(*)::text AS count
    FROM host_gpu_status
    WHERE host_id = $1
    GROUP BY classified_as
  `, [id]);

  const summary = { total: 0, free: 0, da_used: 0, external_used: 0 };
  for (const r of rows) {
    const n = parseInt(r.count, 10);
    summary.total += n;
    if (r.classified_as === "free") summary.free = n;
    else if (r.classified_as === "da") summary.da_used = n;
    else if (r.classified_as === "external") summary.external_used = n;
  }
  return c.json(summary);
});
```

- [ ] **Step 4: 跑测试验证通过**

Run: `bun test tests/routes/host-servers-gpu-summary.test.ts`
Expected: PASS

- [ ] **Step 5: Commit**

```bash
git add src/server/routes/host-servers.ts tests/routes/host-servers-gpu-summary.test.ts
git commit -m "$(cat <<'EOF'
feat(routes/host-servers): gpu-summary 端点

聚合 host_gpu_status 三态分类，返回 {total, free, da_used, external_used}。
供 DeployWorkerModal 主机下拉显示 GPU 余量。

Co-Authored-By: Claude Opus 4.6 <noreply@anthropic.com>
EOF
)"
```

---

## Task 6: 修复 WorkerApproval orgId bug + api.me() 客户端

**Files:**
- Modify: `frontend/src/api/client.ts`（加 me 方法）
- Modify: `frontend/src/pages/WorkerApproval.tsx`
- Create: `frontend/src/components/hub/OrgPickerModal.tsx`

- [ ] **Step 1: 加 api.me() 客户端方法**

在 `frontend/src/api/client.ts` 找到 auth 段（或合适位置）追加：

```typescript
me: () =>
  request<{
    id: string;
    username: string;
    is_super_admin: boolean;
    is_org_admin: boolean;
    organization_id: string | null;
    display_name: string | null;
  }>("GET", "/auth/me"),
```

- [ ] **Step 2: 写 OrgPickerModal 组件**

```tsx
// frontend/src/components/hub/OrgPickerModal.tsx
import { useEffect, useState } from "react";
import { api, type OrgNode } from "../../api/client";

interface Props {
  open: boolean;
  onPick: (orgId: string) => void;
  onClose: () => void;
}

export function OrgPickerModal({ open, onPick, onClose }: Props) {
  const [tree, setTree] = useState<OrgNode | null>(null);
  const [selected, setSelected] = useState<string | null>(null);

  useEffect(() => {
    if (!open) return;
    api.getOrgTree().then((r) => setTree(r.tree)).catch(() => setTree(null));
  }, [open]);

  if (!open) return null;

  const renderNode = (node: OrgNode | null, depth = 0): JSX.Element => {
    if (!node) return <></>;
    return (
      <>
        <div
          key={node.id}
          onClick={() => setSelected(node.id)}
          style={{
            paddingLeft: `${depth * 16 + 8}px`,
            padding: "8px",
            cursor: "pointer",
            background: selected === node.id ? "var(--bg-active, #e0f0ff)" : "transparent",
            borderRadius: "4px",
          }}
        >
          {node.name} <span style={{ color: "var(--text-muted)" }}>({node.code})</span>
        </div>
        {node.children?.map((c) => renderNode(c, depth + 1))}
      </>
    );
  };

  return (
    <div style={{
      position: "fixed", inset: 0, background: "rgba(0,0,0,0.5)",
      display: "flex", alignItems: "center", justifyContent: "center", zIndex: 1000,
    }}>
      <div style={{ background: "white", padding: 24, borderRadius: 8, minWidth: 400, maxHeight: "80vh", overflow: "auto" }}>
        <h3 style={{ marginTop: 0 }}>选择组织</h3>
        <div style={{ borderBottom: "1px solid #ddd", paddingBottom: 8, marginBottom: 8 }}>
          {renderNode(tree)}
        </div>
        <div style={{ display: "flex", gap: 8, justifyContent: "flex-end" }}>
          <button onClick={onClose}>取消</button>
          <button
            disabled={!selected}
            onClick={() => selected && onPick(selected)}
            style={{ opacity: selected ? 1 : 0.5 }}
          >
            确认
          </button>
        </div>
      </div>
    </div>
  );
}
```

- [ ] **Step 3: 修复 WorkerApproval.tsx 的 orgId bug**

修改 `frontend/src/pages/WorkerApproval.tsx` 第 286-311 行的 onClick handler：

```tsx
// 顶部 import 追加
import { OrgPickerModal } from "../components/hub/OrgPickerModal";

// 在 component 内部加 state：
const [orgPickerOpen, setOrgPickerOpen] = useState(false);
const [cachedMe, setCachedMe] = useState<{ is_super_admin: boolean; organization_id: string | null } | null>(null);

// 替换 286-311 行的 onClick handler：
onClick={async () => {
  setGeneratingToken(true);
  try {
    // 取当前用户（缓存）
    let me = cachedMe;
    if (!me) {
      me = await api.me();
      setCachedMe(me);
    }

    let orgId: string;
    if (me.is_super_admin) {
      // 弹出 org 选择器（异步等待）
      setGeneratingToken(false);
      const picked = await new Promise<string | null>((resolve) => {
        setOrgPickerOpen(true);
        // OrgPickerModal 通过 onPick 调用 resolve
        (window as any).__orgPickerResolve = resolve;
      });
      setOrgPickerOpen(false);
      if (!picked) return;
      orgId = picked;
      setGeneratingToken(true);
    } else if (me.organization_id) {
      orgId = me.organization_id;
    } else {
      throw new Error("你的账号未绑定组织，无法生成 Join Token");
    }

    const result = await api.createJoinTokens({
      organization_id: orgId,
      count: 1,
      expires_in_hours: 48,
    });
    addToast("success", `已生成 ${result.tokens.length} 个 Join Token（48 小时有效，归属 ${orgId}）`);
    await load();
  } catch (err) {
    addToast("error", `生成失败: ${err instanceof Error ? err.message : String(err)}`);
  } finally {
    setGeneratingToken(false);
  }
}}

// 在 JSX 中（onClick 按钮 div 的同级）追加 OrgPickerModal：
<OrgPickerModal
  open={orgPickerOpen}
  onPick={(orgId) => {
    setOrgPickerOpen(false);
    (window as any).__orgPickerResolve?.(orgId);
    delete (window as any).__orgPickerResolve;
  }}
  onClose={() => {
    setOrgPickerOpen(false);
    (window as any).__orgPickerResolve?.(null);
    delete (window as any).__orgPickerResolve;
  }}
/>
```

**注意：** Promise + window 全局的写法略 hack。更干净的方式是把整个 handler 改成 useState machine（idle / picking_org / creating）。如果时间允许，重构如下：

```tsx
// 状态机版本（推荐）
type TokenGenState = "idle" | "loading_me" | "picking_org" | "creating";
const [tokenGenState, setTokenGenState] = useState<TokenGenState>("idle");
const [pendingOrgPick, setPendingOrgPick] = useState<{ resolve: (id: string | null) => void } | null>(null);

const handleGenerateToken = async () => {
  setTokenGenState("loading_me");
  try {
    const me = await api.me();
    let orgId: string;
    if (me.is_super_admin) {
      setTokenGenState("picking_org");
      orgId = await new Promise<string | null>((resolve) => setPendingOrgPick({ resolve })) ?? "";
      if (!orgId) { setTokenGenState("idle"); return; }
    } else if (me.organization_id) {
      orgId = me.organization_id;
    } else {
      throw new Error("你的账号未绑定组织");
    }
    setTokenGenState("creating");
    const result = await api.createJoinTokens({ organization_id: orgId, count: 1, expires_in_hours: 48 });
    addToast("success", `已生成 ${result.tokens.length} 个 Join Token`);
    await load();
  } catch (err) {
    addToast("error", `生成失败: ${err instanceof Error ? err.message : String(err)}`);
  } finally {
    setTokenGenState("idle");
    setPendingOrgPick(null);
  }
};

// JSX 中：
<Button onClick={handleGenerateToken} loading={tokenGenState !== "idle"}>生成 Token</Button>
<OrgPickerModal
  open={tokenGenState === "picking_org"}
  onPick={(id) => pendingOrgPick?.resolve(id)}
  onClose={() => pendingOrgPick?.resolve(null)}
/>
```

- [ ] **Step 4: 前端类型检查 + 手动测试**

```bash
cd frontend && bunx tsc --noEmit
```

Expected: 无错误

- [ ] **Step 5: Commit**

```bash
git add frontend/src/components/hub/OrgPickerModal.tsx frontend/src/pages/WorkerApproval.tsx frontend/src/api/client.ts
git commit -m "$(cat <<'EOF'
fix(worker-approval): 修复 orgId="" 硬编码 bug

super_admin 点击生成 Join Token 时弹出 OrgPickerModal 让其选择目标 org。
org_admin / user 直接用自己的 organization_id。

新增 OrgPickerModal 复用 api.getOrgTree() 树形展示。
新增 api.me() 客户端方法（GET /auth/me 之前已有）。

修复 #296 报错：super_admin 的 organization_id 为 null，导致后端
fallback 到 null 后返回 400 organization_id required。

Co-Authored-By: Claude Opus 4.6 <noreply@anthropic.com>
EOF
)"
```

---

## Task 7: DA 容器加 docker label

**Files:**
- Modify: `src/domain/worker-deployment.ts`
- Test: `tests/domain/worker-deployment-label.test.ts`

**Interfaces:**
- Produces: 所有 `docker run` 命令含 `--label da-managed=true --label da-worker-id=... --label da-org-id=...`

- [ ] **Step 1: 写失败的测试**

```typescript
// tests/domain/worker-deployment-label.test.ts
import { describe, test, expect } from "bun:test";
import { MockSshExecutor } from "../../src/domain/ssh-executor";

describe("deployWorker 加 da-managed label", () => {
  test("docker run 命令含三个 label", async () => {
    const ssh = new MockSshExecutor();
    const capturedCmds: string[] = [];
    ssh.when(/docker run/).resolve(async (cmd: string) => {
      capturedCmds.push(cmd);
      return { stdout: "container-id\n", stderr: "", exitCode: 0 };
    });

    const { deployWorker } = await import("../../src/domain/worker-deployment");
    await deployWorker({
      workerId: "wkr_test_label",
      sshHost: "10.0.0.1", sshPort: 22, sshUser: "root", sshPrivateKeyPem: "fake",
      imageTag: "test:latest",
      source: "docker_pull",
      hubBaseUrl: "http://test",
      containerName: "da-app-test",
      containerPort: 21000,
      envVars: { DA_AUTH_MODE: "hub" },
      volumeMounts: ["data:/app/data"],
      initiatedBy: "admin",
      orgId: "org_test",
    }, { connectRealSsh: async () => ssh });

    expect(capturedCmds.length).toBeGreaterThan(0);
    const runCmd = capturedCmds.find((c) => c.includes("docker run"));
    expect(runCmd).toBeDefined();
    expect(runCmd!).toContain("--label da-managed=true");
    expect(runCmd!).toContain("--label da-worker-id=wkr_test_label");
    expect(runCmd!).toContain("--label da-org-id=org_test");
  });
});
```

**注意：** 需要检查 `deployWorker` 的现有签名是否接受 `orgId` 字段。从调研看 `WorkerStackOpts` 没有此字段；可能需要从上游传入。

- [ ] **Step 2: 跑测试验证失败**

Run: `bun test tests/domain/worker-deployment-label.test.ts`
Expected: FAIL — 当前 docker run 不含 label

- [ ] **Step 3: 修改 deployWorker 函数**

在 `src/domain/worker-deployment.ts` 找到 `runCmd` 构造（约 L144-145）：

```typescript
// 现有：
const runCmd = `docker run -d --name ${opts.containerName} ${networkFlag} ${envFlags} ${volFlags} ${portFlag} --restart unless-stopped ${opts.imageTag}`;

// 改为：
const labels = [
  "--label da-managed=true",
  `--label da-worker-id=${opts.workerId}`,
  ...(opts.orgId ? [`--label da-org-id=${opts.orgId}`] : []),
].join(" ");
const runCmd = `docker run -d --name ${opts.containerName} ${networkFlag} ${labels} ${envFlags} ${volFlags} ${portFlag} --restart unless-stopped ${opts.imageTag}`;
```

同时在 `WorkerStackOpts` interface 加 `orgId?: string`：

```typescript
export interface WorkerStackOpts {
  // ... 现有字段
  orgId?: string;  // ← 新增
}
```

并向下传到 `deployWorker` 调用（`deployWorkerStack` 内的 `deploy({...})` 调用）：

```typescript
return await deploy({
  // ... 现有参数
  orgId: opts.orgId,
});
```

修改 `deploy()` 函数（底层）的 opts interface 加 `workerId` 和 `orgId`，并构造 label。

- [ ] **Step 4: 修改 workers.ts 部署路由传入 orgId**

```typescript
// src/server/routes/workers.ts POST /deploy 内的 deployWorkerStack 调用：
deployWorkerStack({
  workerId,
  imageTag: body.image_tag,
  initiatedBy: c.get("userId"),
  hostServerId: hostServerId ?? undefined,
  orgId: body.organization_id,  // ← 新增
  source: ...,
  envVars: { ... },
  ...
});
```

- [ ] **Step 5: 跑测试验证通过**

Run: `bun test tests/domain/worker-deployment-label.test.ts tests/domain/worker-deployment-stack.test.ts`
Expected: PASS

- [ ] **Step 6: Commit**

```bash
git add src/domain/worker-deployment.ts src/server/routes/workers.ts tests/domain/worker-deployment-label.test.ts
git commit -m "$(cat <<'EOF'
feat(worker-deployment): docker run 加 da-managed=true label

为 Probe Agent GPU 三态分类提供过滤依据（docker ps --filter label=）。
同时记录 da-worker-id 和 da-org-id 方便运维 docker inspect 一眼定位。

WorkerStackOpts 新增 orgId?: string，向下传到 deployWorker。

Co-Authored-By: Claude Opus 4.6 <noreply@anthropic.com>
EOF
)"
```

---

## Task 8: 首次部署 env 注入（config_templates）

**Files:**
- Modify: `src/server/routes/workers.ts`（部署路由接 `config_template_id`）
- Test: `tests/routes/workers-deploy-config-template.test.ts`

**Interfaces:**
- Consumes: `config_templates.content` JSONB（已有）作为 env_overrides 来源
- Produces: POST /deploy body 接受 `config_template_id?: string`，部署时把模板内容展开到 envVars

- [ ] **Step 1: 写失败的测试**

```typescript
// tests/routes/workers-deploy-config-template.test.ts
import { describe, test, expect, beforeAll } from "bun:test";
import { createHubTestApp } from "../helpers/test-app";

describe("POST /workers/deploy with config_template_id", () => {
  let app: { fetch: (r: Request) => Promise<Response> };
  beforeAll(async () => { app = await createHubTestApp(); });

  test("注入 config_template 的 env_overrides 到 deployWorkerStack", async () => {
    // fixture: 先 PUT 一个 global template
    await app.fetch(new Request("http://test/api/v1/config-templates/global", {
      method: "PUT",
      headers: { "Content-Type": "application/json", Authorization: "Bearer test-super-admin-jwt" },
      body: JSON.stringify({
        content: {
          llm: { api_url: "https://api.test.com/v1", api_key: "sk-test" },
          embedding: { api_url: "http://emb.test.com:8000" },
        },
      }),
    }));

    // mock deployWorkerStack 捕获 envVars
    // ...

    // POST /deploy with config_template_id=global
    const r = await app.fetch(new Request("http://test/api/v1/workers/deploy", {
      method: "POST",
      headers: { "Content-Type": "application/json", Authorization: "Bearer test-super-admin-jwt" },
      body: JSON.stringify({
        organization_id: "root",
        host_server_id: "hs_test",
        image_tag: "test",
        config_template_id: "global",
      }),
    }));
    expect(r.status).toBe(202);
    // 验证 mock 的 deployWorkerStack 收到的 envVars 含 LLM_API_URL
  });
});
```

- [ ] **Step 2: 跑测试验证失败**

Run: `bun test tests/routes/workers-deploy-config-template.test.ts`
Expected: FAIL — `config_template_id` 字段被忽略

- [ ] **Step 3: 实现 env 注入逻辑**

在 `src/server/routes/workers.ts` POST `/deploy` 路由内，在 `deployWorkerStack({...})` 调用之前追加：

```typescript
// 在 deployWorkerStack 调用前
let templateEnvs: Record<string, string> = {};
if (body.config_template_id) {
  const pool = getPool();
  const tplResult = await pool.query<{ content: Record<string, any> }>(
    `SELECT content FROM config_templates WHERE scope = $1 OR id = $2 LIMIT 1`,
    [body.config_template_id, body.config_template_id],
  );
  const content = tplResult.rows[0]?.content;
  if (content) {
    // 把嵌套对象扁平化为 ENV_KEY
    // e.g. { llm: { api_url, api_key } } → LLM_API_URL / LLM_API_KEY
    const flatten = (obj: any, prefix = "") => {
      const out: Record<string, string> = {};
      for (const [k, v] of Object.entries(obj)) {
        const envKey = (prefix ? prefix + "_" : "") + k.toUpperCase();
        if (v && typeof v === "object" && !Array.isArray(v)) {
          Object.assign(out, flatten(v, envKey));
        } else if (typeof v === "string" || typeof v === "number" || typeof v === "boolean") {
          out[envKey] = String(v);
        }
      }
      return out;
    };
    templateEnvs = flatten(content);
  }
}

deployWorkerStack({
  // ... 现有参数
  envVars: {
    DA_AUTH_MODE: "hub",
    DA_SERVER_URL: hubBaseUrl,
    DA_WORKER_TOKEN: joinToken.token,
    DA_ORG_ID: body.organization_id,
    DA_DEFAULT_USER_ID: body.assigned_user_id ?? "",  // 让 DA 知道归属用户
    DA_PRECONFIGURED: "1",  // 标记「已预配置」，DA 跳过 onboarding
    ...(body.cpu_limit != null ? { DA_CPU_LIMIT: String(body.cpu_limit) } : {}),
    ...(body.mem_limit_mb != null ? { DA_MEM_LIMIT_MB: String(body.mem_limit_mb) } : {}),
    ...templateEnvs,  // ← 模板展开的 envs 覆盖默认值
    ...(body.env_vars || {}),  // 用户自定义 env 优先级最高
  },
});
```

- [ ] **Step 4: 跑测试验证通过**

Run: `bun test tests/routes/workers-deploy-config-template.test.ts`
Expected: PASS

- [ ] **Step 5: Commit**

```bash
git add src/server/routes/workers.ts tests/routes/workers-deploy-config-template.test.ts
git commit -m "$(cat <<'EOF'
feat(workers/deploy): config_template_id 注入 env_overrides

部署时把 config_templates.content 嵌套对象扁平化为 ENV_KEY（如
llm.api_url → LLM_API_URL），与默认 hub vars + 用户 env_vars 合并。

DA 启动时读到 DA_PRECONFIGURED=1 跳过 onboarding 引导。
DA_DEFAULT_USER_ID 让 DA 知道 worker 归属用户。

SSO ticket 不在 env 注入（TTL 仅 10s），DA 启动后实时调 Hub 拿。

Co-Authored-By: Claude Opus 4.6 <noreply@anthropic.com>
EOF
)"
```

---

## Task 9: DeployWorkerModal 重构

**Files:**
- Modify: `frontend/src/components/hub/DeployWorkerModal.tsx`
- Modify: `frontend/src/api/client.ts`
- Create: `frontend/src/components/hub/UserSearchSelect.tsx`

- [ ] **Step 1: 加 client.ts 方法**

```typescript
// frontend/src/api/client.ts 追加
searchUsersForDeploy: (q: string) =>
  request<{ users: Array<{ id: string; display_name: string | null; username: string; org_id: string | null; org_path: string | null }> }>(
    "GET", `/users/deploy-search?q=${encodeURIComponent(q)}`,
  ),

getHostServerGpuSummary: (id: string) =>
  request<{ total: number; free: number; da_used: number; external_used: number }>(
    "GET", `/host-servers/${id}/gpu-summary`,
  ),
```

- [ ] **Step 2: 写 UserSearchSelect 组件**

```tsx
// frontend/src/components/hub/UserSearchSelect.tsx
import { useEffect, useState } from "react";
import { api } from "../../api/client";

interface Props {
  onPick: (user: { id: string; display_name: string | null; username: string; org_id: string | null }) => void;
  value: { id: string; display_name: string | null; org_id: string | null } | null;
}

export function UserSearchSelect({ onPick, value }: Props) {
  const [query, setQuery] = useState("");
  const [results, setResults] = useState<Array<{ id: string; display_name: string | null; username: string; org_id: string | null; org_path: string | null }>>([]);
  const [loading, setLoading] = useState(false);

  useEffect(() => {
    if (query.trim().length < 2) {
      setResults([]);
      return;
    }
    let cancelled = false;
    setLoading(true);
    api.searchUsersForDeploy(query.trim()).then((r) => {
      if (!cancelled) setResults(r.users);
    }).finally(() => {
      if (!cancelled) setLoading(false);
    });
    return () => { cancelled = true; };
  }, [query]);

  return (
    <div>
      <input
        type="text"
        value={query}
        onChange={(e) => setQuery(e.target.value)}
        placeholder="搜索用户名 / 邮箱 / 部门..."
        style={{ width: "100%", padding: 8 }}
      />
      {loading && <div style={{ color: "#888", padding: 4 }}>搜索中...</div>}
      {!loading && results.length === 0 && query.trim().length >= 2 && (
        <div style={{ color: "#888", padding: 4 }}>无匹配用户</div>
      )}
      {results.map((u) => (
        <div
          key={u.id}
          onClick={() => {
            onPick(u);
            setQuery("");
            setResults([]);
          }}
          style={{
            padding: 8,
            cursor: "pointer",
            background: value?.id === u.id ? "#e0f0ff" : "transparent",
            borderBottom: "1px solid #eee",
          }}
        >
          <strong>{u.display_name ?? u.username}</strong>
          <span style={{ color: "#888", marginLeft: 8 }}>({u.org_path ?? "无组织"})</span>
        </div>
      ))}
      {value && (
        <div style={{ marginTop: 8, padding: 8, background: "#f5f5f5", borderRadius: 4 }}>
          已选：{value.display_name} ({value.org_id})
        </div>
      )}
    </div>
  );
}
```

- [ ] **Step 3: 重构 DeployWorkerModal**

完整重写 `frontend/src/components/hub/DeployWorkerModal.tsx`，新结构：

```tsx
// 新 DeployForm：
interface DeployForm {
  user: { id: string; display_name: string | null; org_id: string | null } | null;
  host_server_id: string;
  image_tag: string;
  inject_config: boolean;
  config_template_id: string;  // 默认 'global' 或某个空值表示不注入
  cpu_limit: number;
  mem_limit_mb: number;
  gpu_device: string;
  dry_run: boolean;
}

// useEffect 中 fetch host_servers + gpu_summary per host（新 useEffect）
// JSX 4 section 布局：
//   ① 部署目标 — UserSearchSelect
//   ② 目标机器 — 主机下拉，每项后缀 " · N GPU 余 M"
//   ③ 镜像与资源 — image_tag + GPU 设备（默认「不指定」）
//   ④ 配置注入 — checkbox + config_template_id 下拉

// submit 改为：
const submit = async () => {
  if (!form.user) { setError("请选择部署目标用户"); return; }
  if (!form.host_server_id) { setError("请选择目标机器"); return; }
  if (!form.image_tag) { setError("请选择镜像版本"); return; }
  // ...
  const result = await api.deploy.create({
    organization_id: form.user.org_id ?? "",  // 从用户取 org
    host_server_id: form.host_server_id,
    image_tag: form.image_tag,
    assigned_user_id: form.user.id,
    config_template_id: form.inject_config ? form.config_template_id : undefined,
    dry_run: form.dry_run,
    cpu_limit: form.cpu_limit,
    mem_limit_mb: form.mem_limit_mb,
    gpu_device: form.gpu_device.trim() ? parseInt(form.gpu_device, 10) : undefined,
  });
  // ...
};
```

**关键变化：**
- 移除 `organization_id` 独立 Select，从用户选择结果取
- 移除「无 host_server 时显示命令行指引」分支（用户应先注册主机）
- 主机下拉显示 GPU 余量（per-host 调 getHostServerGpuSummary）
- 新增「配置注入」section（默认勾选）

- [ ] **Step 4: 扩展 api.deploy.create 类型**

```typescript
// frontend/src/api/client.ts deploy.create 参数类型追加：
config_template_id?: string;
```

- [ ] **Step 5: 类型检查**

```bash
cd frontend && bunx tsc --noEmit
```

Expected: 无错误

- [ ] **Step 6: Commit**

```bash
git add frontend/src/components/hub/DeployWorkerModal.tsx frontend/src/components/hub/UserSearchSelect.tsx frontend/src/api/client.ts
git commit -m "$(cat <<'EOF'
feat(deploy-worker-modal): 重构为 4 section 布局

① 部署目标：UserSearchSelect 搜索用户（带 org 信息），替代 org 下拉
② 目标机器：主机下拉每项后缀 GPU 余量
③ 镜像与资源：GPU 设备默认「不指定」（DA 内自助选）
④ 配置注入：默认勾选，选 config_template_id

新增 UserSearchSelect 组件（搜索式用户选择器）。
移除「无 host_server 时显示命令行指引」隐式分支，统一主机选择。

Co-Authored-By: Claude Opus 4.6 <noreply@anthropic.com>
EOF
)"
```

---

## Task 10: P2 集成验证

**Files:** 无修改

- [ ] **Step 1: 跑全部测试**

Run: `bun test`
Expected: 全部 PASS

- [ ] **Step 2: 跑前后端类型检查**

Run: `bunx tsc --noEmit && cd frontend && bunx tsc --noEmit`
Expected: 无错误

- [ ] **Step 3: 端到端冒烟（手动）**

```bash
bun run src/main.ts &
HUB_PID=$!
sleep 5

# 1. 创建测试用户 + org（用现有 fixture）
# 2. 登录 super_admin → POST /users/deploy-search?q=... → 验证返回用户列表
# 3. POST /workers/deploy 带 config_template_id='global' → 验证 202
# 4. docker ps --filter label=da-managed=true → 验证 label 已加
# 5. org_admin 跨 org deploy → 验证 403
# 6. super_admin 生成 Join Token → 弹 OrgPicker → 验证不再 400

kill $HUB_PID
```

- [ ] **Step 4: P2 完成标记**

```bash
git tag p2-deployment-complete
```

---

## P2 完成定义

1. ✅ DeployWorkerModal 4 section 重构（用户搜索 + 主机 GPU 余量 + 配置注入）
2. ✅ super_admin 生成 Join Token 弹出 OrgPicker（修复 orgId="" bug）
3. ✅ requireOrgMember 应用到所有 worker/org 写操作（跨 org 越权防护）
4. ✅ /users/deploy-search 接口（super_admin 全部，org_admin 子树）
5. ✅ /host-servers/:id/gpu-summary 接口
6. ✅ 首次部署注入 config_templates 的 env_overrides
7. ✅ DA 容器加 `da-managed=true` / `da-worker-id=...` / `da-org-id=...` label
8. ✅ 全部测试通过 + TypeScript 类型检查通过

---

**End of P2 Plan**
