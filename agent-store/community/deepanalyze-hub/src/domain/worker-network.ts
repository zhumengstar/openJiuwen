// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

// Worker 专属 docker network 管理
// 命名: da-net-<workerId>
// 用途: 隔离 da-app 和 da-pg 容器，PG 不暴露 host 端口

import type { SshExecutor } from "./ssh-executor.js";

export function workerNetworkName(workerId: string): string {
  return `da-net-${workerId}`;
}

function validateWorkerId(workerId: string): void {
  if (!/^[a-zA-Z0-9_-]+$/.test(workerId)) {
    throw new Error(`invalid workerId: ${workerId}`);
  }
}

export async function networkExists(ssh: SshExecutor, workerId: string): Promise<boolean> {
  validateWorkerId(workerId);
  const name = workerNetworkName(workerId);
  const r = await ssh.exec(`docker network inspect ${name}`);
  return r.exitCode === 0;
}

export async function ensureWorkerNetwork(ssh: SshExecutor, workerId: string): Promise<void> {
  validateWorkerId(workerId);
  if (await networkExists(ssh, workerId)) return;
  const name = workerNetworkName(workerId);
  const r = await ssh.exec(`docker network create ${name}`);
  if (r.exitCode !== 0) {
    throw new Error(`failed to create network ${name}: ${r.stderr}`);
  }
}

export async function removeWorkerNetwork(ssh: SshExecutor, workerId: string): Promise<void> {
  validateWorkerId(workerId);
  const name = workerNetworkName(workerId);
  await ssh.exec(`docker network rm ${name} 2>/dev/null || true`);
  // exitCode 不为 0 也不抛（network 可能已经被删了），idempotent
}
