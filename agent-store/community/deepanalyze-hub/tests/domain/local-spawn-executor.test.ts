// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { describe, test, expect } from "bun:test";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { LocalSpawnExecutor } from "../../src/domain/local-spawn-executor";
import type { SshExecutor, SshExecResult } from "../../src/domain/ssh-executor";

describe("LocalSpawnExecutor", () => {
  test("实现 SshExecutor 接口", () => {
    const e: SshExecutor = new LocalSpawnExecutor();
    expect(typeof e.exec).toBe("function");
    expect(typeof e.pullFile).toBe("function");
    expect(typeof e.pushFile).toBe("function");
    expect(typeof e.close).toBe("function");
  });

  test("exec 返回 stdout/stderr/exitCode", async () => {
    const e = new LocalSpawnExecutor();
    const isWindows = process.platform === "win32";
    const r: SshExecResult = await e.exec("echo hello");
    expect(r.exitCode).toBe(0);
    expect(r.stdout.trim()).toBe("hello");
    expect(r.stderr).toBe("");
  });

  test("exec 捕获非零退出码 + stderr", async () => {
    const e = new LocalSpawnExecutor();
    const cmd = process.platform === "win32"
      ? "echo err 1>&2 & exit /b 7"
      : "echo err >&2; exit 7";
    const r = await e.exec(cmd);
    expect(r.exitCode).toBe(7);
    expect(r.stderr.trim()).toBe("err");
  });

  test("exec 尊重 timeoutMs（默认 30000）", async () => {
    const e = new LocalSpawnExecutor();
    const cmd = process.platform === "win32" ? "ping -n 5 127.0.0.1 >nul" : "sleep 5";
    await expect(e.exec(cmd, { timeoutMs: 100 } as any)).rejects.toThrow();
  });

  test("pullFile 写入本地 stream", async () => {
    const e = new LocalSpawnExecutor();
    // 写一个 tmp 文件，然后读出来
    const tmpPath = join(tmpdir(), `lse-test-${Date.now()}.txt`);
    await Bun.write(tmpPath, "hello-from-file");
    const { Writable } = await import("stream");
    const chunks: Buffer[] = [];
    const sink = new Writable({
      write(chunk: Buffer, _enc: string, cb: () => void) { chunks.push(chunk); cb(); },
    });
    await e.pullFile(tmpPath, sink);
    expect(Buffer.concat(chunks).toString()).toBe("hello-from-file");
    const fs = await import("fs/promises");
    await fs.unlink(tmpPath);
  });

  test("pushFile 从 stream 写入本地文件", async () => {
    const e = new LocalSpawnExecutor();
    const tmpPath = join(tmpdir(), `lse-push-${Date.now()}.txt`);
    const { Readable } = await import("stream");
    const src = Readable.from(Buffer.from("pushed-content"));
    await e.pushFile(src, tmpPath);
    const content = await Bun.file(tmpPath).text();
    expect(content).toBe("pushed-content");
    const fs = await import("fs/promises");
    await fs.unlink(tmpPath);
  });

  test("close 是 no-op，不抛错", () => {
    const e = new LocalSpawnExecutor();
    expect(() => e.close()).not.toThrow();
  });
});
