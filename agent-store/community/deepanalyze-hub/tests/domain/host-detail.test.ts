// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { describe, test, expect, beforeEach, afterEach } from "bun:test";
import { query } from "../../src/store/pg.js";
import { getHostWorkers, getHostEndpoints } from "../../src/domain/host-detail.js";
import { seedWorker, seedHost } from "../helpers/seed.js";

describe("getHostWorkers", () => {
  const hostId = "host_detail_test";
  beforeEach(async () => {
    await query(`DELETE FROM workers WHERE id LIKE 'wkr_detail_%'`);
    await seedHost({ id: hostId });
  });
  afterEach(async () => {
    await query(`DELETE FROM workers WHERE id LIKE 'wkr_detail_%'`);
    await query(`DELETE FROM host_servers WHERE id = $1`, [hostId]);
  });

  test("返回该 host 的所有 worker", async () => {
    await seedWorker({ id: "wkr_detail_1", hostId });
    await seedWorker({ id: "wkr_detail_2", hostId });
    await seedWorker({ id: "wkr_detail_other", hostId: "host_other" });
    const list = await getHostWorkers(hostId);
    expect(list.length).toBe(2);
    expect(list.every((w) => w.hostId === hostId)).toBe(true);
  });

  test("包含 assigned user 名", async () => {
    await query(`INSERT INTO users (id, username) VALUES ('u_detail_1', 'alice')
                 ON CONFLICT (id) DO NOTHING`);
    await seedWorker({ id: "wkr_detail_u", hostId, assignedUserId: "u_detail_1" });
    const list = await getHostWorkers(hostId);
    expect(list[0].assignedUserName).toBe("alice");
    await query(`DELETE FROM users WHERE id = 'u_detail_1'`);
  });

  test("host 不存在返回空数组", async () => {
    const list = await getHostWorkers("host_nonexistent");
    expect(list).toEqual([]);
  });
});

describe("getHostEndpoints", () => {
  const hostId = "host_detail_ep";
  beforeEach(async () => {
    await query(`DELETE FROM worker_endpoints WHERE host_id = $1`, [hostId]);
    await seedHost({ id: hostId });
    await seedWorker({ id: "wkr_detail_ep1", hostId });
  });
  afterEach(async () => {
    await query(`DELETE FROM worker_endpoints WHERE host_id = $1`, [hostId]);
    await query(`DELETE FROM workers WHERE id LIKE 'wkr_detail_%'`);
    await query(`DELETE FROM host_servers WHERE id = $1`, [hostId]);
  });

  test("返回该 host 的所有端点", async () => {
    await query(
      `
      INSERT INTO worker_endpoints (id, worker_id, host_id, module, endpoint_url, is_local_gpu, health_status)
      VALUES
        ('ep_d1', 'wkr_detail_ep1', $1, 'embedding', 'http://x:21010', true, 'healthy'),
        ('ep_d2', 'wkr_detail_ep1', $1, 'asr', 'http://x:21020', true, 'unknown')
    `,
      [hostId],
    );
    const list = await getHostEndpoints(hostId);
    expect(list.length).toBe(2);
    expect(list[0].module).toMatch(/^(embedding|asr)$/);
  });
});
