// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { describe, test, expect, mock } from "bun:test";
import { ensureLoopbackHost } from "../../src/services/loopback-register";

describe("ensureLoopbackHost", () => {
  test("首次调用 INSERT 一行 hostname='hub-local'", async () => {
    const listCalls: string[] = [];
    const created: any[] = [];
    const mockRepo = {
      async list() { listCalls.push("list"); return []; },
      async create(input: any) { created.push(input); return { id: "hs_loopback_1", ...input }; },
    };
    await ensureLoopbackHost({ repo: mockRepo as any });
    expect(listCalls).toEqual(["list"]);
    expect(created).toHaveLength(1);
    expect(created[0].hostname).toBe("hub-local");
    expect(created[0].ssh_target_host).toBe("127.0.0.1");
    expect(created[0].labels).toEqual({ auto_registered: true, loopback: true });
  });

  test("已存在时幂等跳过（hostname='hub-local' 已存在）", async () => {
    const mockRepo = {
      async list() { return [{ hostname: "hub-local", id: "hs_old" }]; },
      async create() { throw new Error("should not be called"); },
    };
    await ensureLoopbackHost({ repo: mockRepo as any });
    // 不抛错即成功
  });

  test("config 覆盖 SSH 端口与用户", async () => {
    const created: any[] = [];
    const mockRepo = {
      async list() { return []; },
      async create(input: any) { created.push(input); return input; },
    };
    process.env.HUB_LOCAL_SSH_PORT = "2222";
    process.env.HUB_LOCAL_SSH_USER = "hubuser";
    try {
      await ensureLoopbackHost({ repo: mockRepo as any });
      expect(created[0].ssh_target_port).toBe(2222);
      expect(created[0].ssh_user).toBe("hubuser");
    } finally {
      delete process.env.HUB_LOCAL_SSH_PORT;
      delete process.env.HUB_LOCAL_SSH_USER;
    }
  });

  test("create 失败不抛错（避免阻塞 Hub 启动）", async () => {
    const mockRepo = {
      async list() { return []; },
      async create() { throw new Error("DB down"); },
    };
    // 应该 log + 静默返回
    await expect(ensureLoopbackHost({ repo: mockRepo as any })).resolves.toBeUndefined();
  });
});
