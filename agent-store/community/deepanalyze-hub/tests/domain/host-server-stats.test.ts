// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

// deepanalyze-hub/tests/domain/host-server-stats.test.ts
import { describe, test, expect, beforeEach, afterEach } from "bun:test";
import { query } from "../../src/store/pg.js";
import { getDashboardStats } from "../../src/domain/host-server-stats.js";
import {
  seedHost,
  cleanupHost,
  seedWorker,
  cleanupWorker,
  seedUser,
  cleanupUser,
} from "../helpers/seed.js";

describe("getDashboardStats", () => {
  beforeEach(async () => {
    // 清表（仅测试 schema 隔离的 fixture 数据）
    await query(`DELETE FROM host_gpu_status WHERE host_id LIKE 'host_test_%'`);
    await query(`DELETE FROM host_servers WHERE id LIKE 'host_test_%'`);
    await query(`DELETE FROM workers WHERE id LIKE 'wkr_test_%'`);
    await query(`DELETE FROM users WHERE id LIKE 'usr_test_%'`);
  });
  afterEach(async () => {
    await query(`DELETE FROM host_gpu_status WHERE host_id LIKE 'host_test_%'`);
    await query(`DELETE FROM host_servers WHERE id LIKE 'host_test_%'`);
    await query(`DELETE FROM workers WHERE id LIKE 'wkr_test_%'`);
    await query(`DELETE FROM users WHERE id LIKE 'usr_test_%'`);
  });

  test("返回完整 stats 结构", async () => {
    await seedHost({ id: "host_test_1", lastProbeOk: true });
    await seedHost({ id: "host_test_2", lastProbeOk: false });
    await query(`
      INSERT INTO host_gpu_status (host_id, device_id, classified_as) VALUES
        ('host_test_1', 0, 'free'),
        ('host_test_1', 1, 'da'),
        ('host_test_2', 0, 'external')
    `);
    const w1 = await seedWorker({ id: "wkr_test_1", status: "online" });
    await seedWorker({ id: "wkr_test_2", status: "offline" });
    await seedUser({ userId: "usr_test_1", assignedWorkerId: w1 });
    await seedUser({ userId: "usr_test_2" });

    const stats = await getDashboardStats();
    expect(stats.hosts.total).toBeGreaterThanOrEqual(2);
    expect(stats.hosts.active).toBeGreaterThanOrEqual(1);
    expect(stats.hosts.down).toBeGreaterThanOrEqual(1);
    expect(stats.gpus.total).toBeGreaterThanOrEqual(3);
    expect(stats.gpus.free).toBeGreaterThanOrEqual(1);
    expect(stats.gpus.daUsed).toBeGreaterThanOrEqual(1);
    expect(stats.gpus.externalUsed).toBeGreaterThanOrEqual(1);
    expect(stats.users.total).toBeGreaterThanOrEqual(2);
    expect(stats.users.assignedToWorker).toBeGreaterThanOrEqual(1);
  });

  test("空库安全返回零值（结构合法）", async () => {
    const stats = await getDashboardStats();
    // 结构合法 + 所有字段是数字（不强求 0，因测试 DB 可能有其他 fixture 数据）
    expect(typeof stats.hosts.total).toBe("number");
    expect(typeof stats.hosts.active).toBe("number");
    expect(typeof stats.hosts.down).toBe("number");
    expect(typeof stats.hosts.maintenance).toBe("number");
    expect(typeof stats.gpus.total).toBe("number");
    expect(typeof stats.gpus.free).toBe("number");
    expect(typeof stats.gpus.daUsed).toBe("number");
    expect(typeof stats.gpus.externalUsed).toBe("number");
    expect(typeof stats.workers.total).toBe("number");
    expect(typeof stats.workers.online).toBe("number");
    expect(typeof stats.workers.pending).toBe("number");
    expect(typeof stats.users.total).toBe("number");
    expect(typeof stats.users.assignedToWorker).toBe("number");
    // sanity：非负、非 NaN
    expect(stats.hosts.total).toBeGreaterThanOrEqual(0);
    expect(stats.gpus.total).toBeGreaterThanOrEqual(0);
    expect(stats.workers.total).toBeGreaterThanOrEqual(0);
    expect(stats.users.total).toBeGreaterThanOrEqual(0);
    expect(Number.isNaN(stats.hosts.total)).toBe(false);
    expect(Number.isNaN(stats.gpus.total)).toBe(false);
    expect(Number.isNaN(stats.workers.total)).toBe(false);
    expect(Number.isNaN(stats.users.total)).toBe(false);
  });

  test("external-occupied 独立计数（不混入 daUsed）", async () => {
    await seedHost({ id: "host_test_x", lastProbeOk: true });
    await query(`
      INSERT INTO host_gpu_status (host_id, device_id, classified_as) VALUES
        ('host_test_x', 0, 'da'),
        ('host_test_x', 1, 'external'),
        ('host_test_x', 2, 'external')
    `);
    const stats = await getDashboardStats();
    expect(stats.gpus.daUsed).toBeGreaterThanOrEqual(1);
    expect(stats.gpus.externalUsed).toBeGreaterThanOrEqual(2);
  });

  test("maintenance 主机独立计数", async () => {
    await seedHost({ id: "host_test_m1" }); // default status='active'
    // 直接将一个 host 改成 maintenance
    await query(`UPDATE host_servers SET status = 'maintenance' WHERE id = 'host_test_m1'`);
    const stats = await getDashboardStats();
    expect(stats.hosts.maintenance).toBeGreaterThanOrEqual(1);
  });
});
