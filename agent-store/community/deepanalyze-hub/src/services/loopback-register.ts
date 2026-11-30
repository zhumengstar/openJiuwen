// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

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

    console.info(`[loopback] auto-registered host_server '${LOOPBACK_HOSTNAME}'`);
  } catch (err) {
    // 不阻塞 Hub 启动
    console.error("[loopback] failed to auto-register:", err);
  }
}
