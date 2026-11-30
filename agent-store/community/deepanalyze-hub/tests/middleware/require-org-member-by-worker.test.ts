// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

// tests/middleware/require-org-member-by-worker.test.ts
//
// Spec P2 Task 10 (Final Review Fix) — requireOrgMemberByWorker middleware
//
// Closes the cross-org bypass on /:id/* worker routes (approve, reject, upgrade,
// stop, restart, rollback). These routes use path param :id (worker ID), not
// :orgId, so the original requireOrgMember middleware silently passed through
// without any cross-org check.
//
// 5 cases:
//   1. org_admin operates on worker in foreign org tree -> 403
//   2. org_admin operates on worker in own subtree -> pass (next called)
//   3. super_admin bypasses all checks -> pass
//   4. worker not found in DB -> 404
//   5. same-org worker whose org IS in admin's subtree -> pass
//
// Mock strategy: DI (dependency injection). Per project Global Constraints
// ("mock 用 DI 模式，不用 vi.mock/jest.mock"), tests inject fake getOrgPath
// and getWorkerOrg through c.get("_testGetOrgPath") / c.get("_testGetWorkerOrg").

import { describe, test, expect } from "bun:test";
import { requireOrgMemberByWorker } from "../../src/server/middleware/require-org-member";

/** Type for the test-only injected functions. */
type GetOrgPathFn = (orgId: string) => Promise<string | null>;
type GetWorkerOrgFn = (workerId: string) => Promise<string | null>;

/**
 * Build a fake Hono Context for testing. The DI keys `_testGetOrgPath` and
 * `_testGetWorkerOrg` are read by the middleware's DI fallback when present,
 * enabling hermetic tests without mock.module.
 */
function makeCtx(opts: {
  isSuperAdmin: boolean;
  userOrgId: string | null;
  paramId?: string;
  getOrgPath?: GetOrgPathFn;
  getWorkerOrg?: GetWorkerOrgFn;
}): any {
  return {
    get: (k: string) => {
      if (k === "isSuperAdmin") return opts.isSuperAdmin;
      if (k === "userOrgId") return opts.userOrgId;
      if (k === "_testGetOrgPath") return opts.getOrgPath;
      if (k === "_testGetWorkerOrg") return opts.getWorkerOrg;
      return undefined;
    },
    req: {
      param: (key?: string) => {
        if (key === "id") return opts.paramId;
        return opts.paramId ?? undefined;
      },
      method: "POST",
    },
    json: (body: unknown, status?: number) => ({ body, status }),
  };
}

describe("requireOrgMemberByWorker middleware", () => {
  // Test 1: org_admin operates on a worker in a foreign org tree -> 403
  test("org_admin approves worker in foreign org -> 403 跨组织拒绝", async () => {
    const ctx = makeCtx({
      isSuperAdmin: false,
      userOrgId: "org_admin_tree",
      paramId: "wkr_foreign",
      getWorkerOrg: async (wid: string) => {
        if (wid === "wkr_foreign") return "org_foreign_tree";
        return null;
      },
      getOrgPath: async (id: string) => {
        if (id === "org_admin_tree") return "org_admin_tree";
        if (id === "org_foreign_tree") return "org_foreign_tree";
        return null;
      },
    });
    const result: any = await requireOrgMemberByWorker(ctx as any, async () => {});
    expect(result.status).toBe(403);
    expect(result.body.error).toContain("跨组织");
  });

  // Test 2: org_admin operates on a worker in own subtree -> pass (next called)
  test("org_admin operates on worker in own subtree -> pass", async () => {
    const ctx = makeCtx({
      isSuperAdmin: false,
      userOrgId: "org_admin_tree",
      paramId: "wkr_own_subtree",
      getWorkerOrg: async (wid: string) => {
        if (wid === "wkr_own_subtree") return "org_child";
        return null;
      },
      getOrgPath: async (id: string) => {
        if (id === "org_admin_tree") return "org_admin_tree";
        if (id === "org_child") return "org_admin_tree/org_child";
        return null;
      },
    });
    let nextCalled = false;
    await requireOrgMemberByWorker(ctx as any, async () => {
      nextCalled = true;
    });
    expect(nextCalled).toBe(true);
  });

  // Test 3: super_admin bypasses all checks -> pass
  test("super_admin approves any worker -> bypass", async () => {
    const ctx = makeCtx({
      isSuperAdmin: true,
      userOrgId: null,
      paramId: "wkr_any",
      // Even if getWorkerOrg would resolve to a foreign org, super_admin bypasses
      getWorkerOrg: async () => "org_foreign",
      getOrgPath: async () => "foreign_path",
    });
    let nextCalled = false;
    await requireOrgMemberByWorker(ctx as any, async () => {
      nextCalled = true;
    });
    expect(nextCalled).toBe(true);
  });

  // Test 4: worker not found in DB -> 404
  test("worker not found -> 404", async () => {
    const ctx = makeCtx({
      isSuperAdmin: false,
      userOrgId: "org_admin_tree",
      paramId: "wkr_nonexistent",
      getWorkerOrg: async () => null, // worker not found
      getOrgPath: async (id: string) => {
        if (id === "org_admin_tree") return "org_admin_tree";
        return null;
      },
    });
    const result: any = await requireOrgMemberByWorker(ctx as any, async () => {});
    expect(result.status).toBe(404);
    expect(result.body.error).toContain("Worker not found");
  });

  // Test 5: same-org worker (worker's org === admin's org, equal path) -> pass
  test("same-org worker (worker org equals admin org) -> pass", async () => {
    const ctx = makeCtx({
      isSuperAdmin: false,
      userOrgId: "org_admin_tree",
      paramId: "wkr_same_org",
      getWorkerOrg: async (wid: string) => {
        if (wid === "wkr_same_org") return "org_admin_tree"; // same org
        return null;
      },
      getOrgPath: async (id: string) => {
        if (id === "org_admin_tree") return "org_admin_tree";
        return null;
      },
    });
    let nextCalled = false;
    await requireOrgMemberByWorker(ctx as any, async () => {
      nextCalled = true;
    });
    expect(nextCalled).toBe(true);
  });
});
