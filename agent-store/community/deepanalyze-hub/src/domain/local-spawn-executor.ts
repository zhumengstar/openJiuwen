// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { spawn } from "child_process";
import { createReadStream, createWriteStream } from "fs";
import { Readable, Writable } from "stream";
import type { SshExecutor, SshExecResult } from "./ssh-executor.js";

export interface ExecOpts {
  timeoutMs?: number;
}

/**
 * 在 Hub 本机直接 spawn 命令的 SshExecutor 实现。
 * 用于 loopback host_server（hostname='hub-local'），避免 Hub SSH 到自己。
 *
 * 注意：与已删除的 LocalDockerExecutor 不同，本类不耦合 docker，
 * 是通用的本地命令执行器。
 */
export class LocalSpawnExecutor implements SshExecutor {
  async exec(cmd: string, opts?: ExecOpts): Promise<SshExecResult> {
    const isWindows = process.platform === "win32";
    const shell = isWindows ? "cmd.exe" : "bash";
    const shellArgs = isWindows ? ["/d", "/s", "/c", cmd] : ["-c", cmd];

    return new Promise((resolve, reject) => {
      const child = spawn(shell, shellArgs, {
        timeout: opts?.timeoutMs ?? 30_000,
        windowsHide: true,
      });
      let stdout = "";
      let stderr = "";
      child.stdout.on("data", (b: Buffer) => { stdout += b.toString(); });
      child.stderr.on("data", (b: Buffer) => { stderr += b.toString(); });
      child.on("error", reject);
      child.on("close", (code: number | null, signal: NodeJS.Signals | null) => {
        if (signal) {
          // timeout (SIGTERM from spawn's timeout option) or signal kill
          reject(new Error(`LocalSpawnExecutor: process killed by signal ${signal}`));
          return;
        }
        resolve({ stdout, stderr, exitCode: typeof code === "number" ? code : -1 });
      });
    });
  }

  async pullFile(remotePath: string, localStream: Writable): Promise<void> {
    return new Promise((resolve, reject) => {
      const rs = createReadStream(remotePath);
      rs.on("error", reject);
      localStream.on("error", reject);
      localStream.on("finish", resolve);
      rs.pipe(localStream);
    });
  }

  async pushFile(localStream: Readable, remotePath: string): Promise<void> {
    return new Promise((resolve, reject) => {
      const ws = createWriteStream(remotePath);
      ws.on("error", reject);
      ws.on("close", resolve);
      localStream.on("error", reject).pipe(ws);
    });
  }

  close(): void {
    // no-op — 没有持久连接
  }
}
