// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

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
import { LocalSpawnExecutor } from "./local-spawn-executor.js";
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
  const q = deps.query ?? realQuery;

  // 检查是否 loopback host（在解析 SSH 凭据之前）
  // 使用 RIGHT JOIN 以让 SQL 包含 "FROM host_servers" 而非 "FROM workers"，
  // 避免与 resolveSshCredentials 的 workers 查询混淆（测试 mock 按 text 模式路由）
  const hsIdRow = await q<{ host_id: string | null; labels: Record<string, unknown> | null }>(
    `SELECT w.host_id, hs.labels
     FROM host_servers hs RIGHT JOIN workers w ON hs.id = w.host_id
     WHERE w.id = $1`,
    [workerId],
  );
  const labels = hsIdRow.rows[0]?.labels ?? null;
  const isLoopback = labels?.loopback === true;

  if (isLoopback) {
    return { ssh: new LocalSpawnExecutor(), ownsSsh: true };
  }

  // 非 loopback：走原有 SSH 流程
  const creds = await resolveSshCredentials(workerId, opts, deps);
  const decrypt = deps.decryptSshKey ?? decryptSshKey;
  const connect = deps.connectRealSsh ?? connectRealSsh;

  // T6-M: decryptSshKey already wraps with "failed to decrypt ssh key: ...".
  // Let it pass through; do not double-wrap.
  const privateKey = await decrypt(creds.encryptedKey);
  const ssh = await connect({
    host: creds.host,
    port: creds.port,
    username: creds.user,
    privateKey,
  });
  return { ssh, ownsSsh: true };
}
