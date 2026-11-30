// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { describe, test, expect } from "bun:test";
import { MockSshExecutor } from "../../src/domain/ssh-executor";
import {
  workerNetworkName,
  ensureWorkerNetwork,
  removeWorkerNetwork,
  networkExists,
} from "../../src/domain/worker-network";

describe("workerNetworkName", () => {
  test("返回 da-net-<workerId>", () => {
    expect(workerNetworkName("abc123")).toBe("da-net-abc123");
  });
});

describe("networkExists", () => {
  test("存在返回 true", async () => {
    const ssh = new MockSshExecutor();
    ssh.when(/docker network inspect/).resolve({
      stdout: '[{"Name":"da-net-abc"}]\n', stderr: "", exitCode: 0,
    });
    expect(await networkExists(ssh, "abc")).toBe(true);
  });

  test("不存在返回 false", async () => {
    const ssh = new MockSshExecutor();
    ssh.when(/docker network inspect/).resolve({
      stdout: "", stderr: "Error: no such network\n", exitCode: 1,
    });
    expect(await networkExists(ssh, "abc")).toBe(false);
  });
});

describe("ensureWorkerNetwork", () => {
  test("已存在则跳过创建", async () => {
    const ssh = new MockSshExecutor();
    ssh.when(/docker network inspect/).resolve({
      stdout: '[{"Name":"da-net-abc"}]\n', stderr: "", exitCode: 0,
    });
    // 不注册 docker network create — 如果调用会抛 "unexpected command"

    await ensureWorkerNetwork(ssh, "abc");
    // 没抛错就过
  });

  test("不存在则 create", async () => {
    const ssh = new MockSshExecutor();
    ssh.when(/docker network inspect/).resolve({ stdout: "", stderr: "no such", exitCode: 1 });
    ssh.when(/docker network create da-net-abc/).resolve({
      stdout: "abc123networkid\n", stderr: "", exitCode: 0,
    });

    await ensureWorkerNetwork(ssh, "abc");
    // 没抛错就过
  });

  test("workerId 含非法字符 → 立即抛错（#6 defense-in-depth）", async () => {
    const ssh = new MockSshExecutor();
    // 不注册任何 mock — 输入校验应在任何 SSH 命令前抛错
    await expect(ensureWorkerNetwork(ssh, "bad;worker")).rejects.toThrow(/invalid workerId/i);
    await expect(ensureWorkerNetwork(ssh, "worker`whoami")).rejects.toThrow(/invalid workerId/i);
  });

  test("docker network create 失败时抛错（#7 error path）", async () => {
    const ssh = new MockSshExecutor();
    // 已存在 = false
    ssh.when(/docker network inspect/).resolve({ stdout: "", stderr: "not found", exitCode: 1 });
    // create 失败
    ssh.when(/docker network create/).resolve({
      stdout: "", stderr: "Error: permission denied\n", exitCode: 1,
    });
    await expect(ensureWorkerNetwork(ssh, "abc")).rejects.toThrow(/failed to create network.*permission denied/i);
  });
});

describe("removeWorkerNetwork", () => {
  test("调用 docker network rm", async () => {
    const ssh = new MockSshExecutor();
    ssh.when(/docker network rm da-net-abc/).resolve({ stdout: "", stderr: "", exitCode: 0 });

    await removeWorkerNetwork(ssh, "abc");
  });

  test("network 不存在不抛错（idempotent）", async () => {
    const ssh = new MockSshExecutor();
    ssh.when(/docker network rm da-net-abc/).resolve({
      stdout: "", stderr: "no such network\n", exitCode: 1,
    });

    // 不应抛错
    await removeWorkerNetwork(ssh, "abc");
  });
});

describe("networkExists / removeWorkerNetwork workerId validation (T3-M)", () => {
  const mockSsh = { exec: async () => ({ exitCode: 0, stdout: "", stderr: "" }) } as any;

  test("networkExists rejects invalid workerId", async () => {
    await expect(networkExists(mockSsh, "evil; rm -rf /")).rejects.toThrow(/invalid workerId/);
  });

  test("removeWorkerNetwork rejects invalid workerId", async () => {
    await expect(removeWorkerNetwork(mockSsh, "$(cat /etc/passwd)")).rejects.toThrow(/invalid workerId/);
  });
});
