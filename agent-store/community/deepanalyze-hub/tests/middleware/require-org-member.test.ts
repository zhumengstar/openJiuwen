// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

// tests/middleware/require-org-member.test.ts
//
// Spec P2 Task 2 — requireOrgMember middleware (5 cases, hermetic)
//
// The middleware prevents cross-org unauthorized access. It extracts the
// target org from :orgId path param / body.organization_id / query.organization_id,
// then checks whether the caller's org is an ancestor of (or equal to) the
// target org via the path-prefix tree check.
//
// Mock strategy: DI (dependency injection). Per project Global Constraints
// ("mock 用 DI 模式，不用 vi.mock/jest.mock"), tests 4-5 inject a fake
// getOrgPath through c.get("_testGetOrgPath") instead of using mock.module.
// This avoids bun:test mock.module's known reset-between-tests issues.

import { describe, test, expect } from "bun:test";
import { requireOrgMember } from "../../src/server/middleware/require-org-member";

/** Type for the test-only injected getOrgPath function. */
type GetOrgPathFn = (orgId: string) => Promise<string | null>;

/**
 * Build a fake Hono Context for testing. The `_testGetOrgPath` key is read
 * by the middleware's DI fallback when present, enabling hermetic tests
 * without mock.module.
 */
function makeCtx(opts: {
  isSuperAdmin: boolean;
  userOrgId: string | null;
  paramOrgId?: string;
  queryOrgId?: string;
  body?: Record<string, unknown>;
  method?: string;
  getOrgPath?: GetOrgPathFn;
}): any {
  const bodyData = opts.body ?? {};
  let bodyConsumed = false;
  return {
    get: (k: string) => {
      if (k === "isSuperAdmin") return opts.isSuperAdmin;
      if (k === "userOrgId") return opts.userOrgId;
      if (k === "_testGetOrgPath") return opts.getOrgPath;
      return undefined;
    },
    req: {
      param: (key?: string) => {
        if (key === "orgId") return opts.paramOrgId;
        return opts.paramOrgId ?? undefined;
      },
      query: (key?: string) => {
        if (key === "organization_id") return opts.queryOrgId;
        return opts.queryOrgId ?? undefined;
      },
      method: opts.method ?? "POST",
      json: async () => {
        if (bodyConsumed) return bodyData; // allow re-read after middleware puts it back
        bodyConsumed = true;
        return bodyData;
      },
    },
    json: (body: unknown, status?: number) => ({ body, status }),
  };
}

describe("requireOrgMember middleware", () => {
  // Test 1: super_admin bypasses all checks
  test("super_admin bypasses all checks", async () => {
    const ctx = makeCtx({ isSuperAdmin: true, userOrgId: null });
    let nextCalled = false;
    await requireOrgMember(ctx as any, async () => {
      nextCalled = true;
    });
    expect(nextCalled).toBe(true);
  });

  // Test 2: no target org parameter -> pass (other middleware handles)
  test("no target org parameter -> pass", async () => {
    const ctx = makeCtx({
      isSuperAdmin: false,
      userOrgId: "org_A",
      method: "POST",
      body: {},
    });
    let nextCalled = false;
    await requireOrgMember(ctx as any, async () => {
      nextCalled = true;
    });
    expect(nextCalled).toBe(true);
  });

  // Test 3: userOrgId is null -> 403
  test("userOrgId is null -> 403", async () => {
    const ctx = makeCtx({
      isSuperAdmin: false,
      userOrgId: null,
      method: "POST",
      body: { organization_id: "org_X" },
    });
    const result: any = await requireOrgMember(ctx as any, async () => {});
    expect(result.status).toBe(403);
  });

  // Test 4: same tree (user org is ancestor of target) -> pass
  test("same tree (user org is ancestor of target) -> pass", async () => {
    const ctx = makeCtx({
      isSuperAdmin: false,
      userOrgId: "org_user",
      method: "POST",
      body: { organization_id: "org_target" },
      getOrgPath: async (id: string) => {
        if (id === "org_user") return "root/org_user";
        if (id === "org_target") return "root/org_user/sub";
        return null;
      },
    });
    let nextCalled = false;
    await requireOrgMember(ctx as any, async () => {
      nextCalled = true;
    });
    expect(nextCalled).toBe(true);
  });

  // Test 5: cross-tree (user org is NOT ancestor of target) -> 403
  test("cross-tree (user org is NOT ancestor of target) -> 403", async () => {
    const ctx = makeCtx({
      isSuperAdmin: false,
      userOrgId: "org_user",
      method: "POST",
      body: { organization_id: "org_target" },
      getOrgPath: async (id: string) => {
        if (id === "org_user") return "root/org_A";
        if (id === "org_target") return "root/org_B";
        return null;
      },
    });
    const result: any = await requireOrgMember(ctx as any, async () => {});
    expect(result.status).toBe(403);
  });
});
