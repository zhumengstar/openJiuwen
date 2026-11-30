// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

// deepanalyze-hub/tests/domain/worker-allocations.test.ts
import { describe, test, expect, beforeEach, afterEach } from "bun:test";
import { query } from "../../src/store/pg.js";
import { getWorkerAllocations } from "../../src/domain/worker-allocations.js";
import {
  seedWorker,
  cleanupWorker,
  seedUser,
  cleanupUser,
  seedHost,
  seedOrg,
  cleanupOrg,
} from "../helpers/seed.js";

describe("getWorkerAllocations", () => {
  beforeEach(async () => {
    await query(`DELETE FROM workers WHERE id LIKE 'wkr_alloc_%'`);
    await query(`DELETE FROM users WHERE id LIKE 'u_alloc_%'`);
    await query(`DELETE FROM host_servers WHERE id LIKE 'host_alloc_%'`);
    await query(`DELETE FROM organizations WHERE id LIKE 'org_alloc_%'`);
  });
  afterEach(async () => {
    await query(`DELETE FROM workers WHERE id LIKE 'wkr_alloc_%'`);
    await query(`DELETE FROM users WHERE id LIKE 'u_alloc_%'`);
    await query(`DELETE FROM host_servers WHERE id LIKE 'host_alloc_%'`);
    await query(`DELETE FROM organizations WHERE id LIKE 'org_alloc_%'`);
  });

  test("group_by=user 含无 worker 用户", async () => {
    await seedUser({ userId: "u_alloc_1", username: "alice-u_alloc_1" });
    await seedWorker({ id: "wkr_alloc_1", assignedUserId: "u_alloc_1" });
    await seedUser({ userId: "u_alloc_2", username: "bob-u_alloc_2" }); // 无 worker

    const groups = await getWorkerAllocations("user", { isSuperAdmin: true, userOrgId: null });
    expect(groups.length).toBeGreaterThanOrEqual(2);
    const bobGroup = groups.find((g) => g.key === "u_alloc_2");
    expect(bobGroup).toBeDefined();
    expect(bobGroup!.workerCount).toBe(0);
    expect(bobGroup!.workers).toEqual([]);
    const aliceGroup = groups.find((g) => g.key === "u_alloc_1");
    expect(aliceGroup).toBeDefined();
    expect(aliceGroup!.workerCount).toBe(1);
  });

  test("group_by=host 含无 worker 主机", async () => {
    await seedHost({ id: "host_alloc_empty" });
    await seedHost({ id: "host_alloc_busy" });
    await seedWorker({ id: "wkr_alloc_h1", hostId: "host_alloc_busy" });

    const groups = await getWorkerAllocations("host", { isSuperAdmin: true, userOrgId: null });
    const emptyGroup = groups.find((g) => g.key === "host_alloc_empty");
    expect(emptyGroup).toBeDefined();
    expect(emptyGroup!.workerCount).toBe(0);
    expect(emptyGroup!.workers).toEqual([]);
  });

  test("group_by=org GROUP BY organization_id", async () => {
    await seedOrg({ id: "org_alloc_a", path: "root/org_alloc_a" });
    await seedOrg({ id: "org_alloc_b", path: "root/org_alloc_b" });
    await seedWorker({ id: "wkr_alloc_o1", organizationId: "org_alloc_a" });
    await seedWorker({ id: "wkr_alloc_o2", organizationId: "org_alloc_a" });

    const groups = await getWorkerAllocations("org", { isSuperAdmin: true, userOrgId: null });
    const aGroup = groups.find((g) => g.key === "org_alloc_a");
    expect(aGroup).toBeDefined();
    expect(aGroup!.workerCount).toBe(2);
  });

  test("非 super_admin 仅见本 org 子树", async () => {
    await seedOrg({ id: "org_alloc_mine", path: "root/mine" });
    await seedOrg({ id: "org_alloc_other", path: "root/other" });
    await seedWorker({ id: "wkr_alloc_mine", organizationId: "org_alloc_mine" });
    await seedWorker({ id: "wkr_alloc_other", organizationId: "org_alloc_other" });

    const groups = await getWorkerAllocations("org", {
      isSuperAdmin: false,
      userOrgId: "org_alloc_mine",
    });
    const mineGroup = groups.find((g) => g.key === "org_alloc_mine");
    const otherGroup = groups.find((g) => g.key === "org_alloc_other");
    expect(mineGroup).toBeDefined();
    expect(otherGroup).toBeUndefined();
  });
});
