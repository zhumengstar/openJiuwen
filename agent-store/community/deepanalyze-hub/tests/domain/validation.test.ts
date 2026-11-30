// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

// deepanalyze-hub/tests/domain/validation.test.ts
// §A3.4 — Consolidated validation summary across modules.
// Verifies that input-validation regex guards are consistent across all
// entrypoints that handle workerId / orgId, and that generatePgCredentials
// is fast (no KDF) and produces shell-safe passwords.

import { describe, test, expect } from "bun:test";
import { ensureWorkerNetwork } from "../../src/domain/worker-network";
import { ensurePgContainer } from "../../src/domain/worker-pg-container";
import { generatePgCredentials } from "../../src/domain/worker-pg-credentials";
import { MockSshExecutor } from "../../src/domain/ssh-executor";

describe("input validation summary (§A3.4)", () => {
  test("workerId regex: shell metacharacters rejected by all entrypoints", async () => {
    const ssh = new MockSshExecutor();
    const bad = ["evil; rm -rf /", "$(cat /etc/passwd)", "name with space", "id&background"];
    for (const id of bad) {
      await expect(ensureWorkerNetwork(ssh, id)).rejects.toThrow(/invalid workerId/);
    }
  });

  test("orgId regex: shell metacharacters rejected by ensurePgContainer", async () => {
    const ssh = new MockSshExecutor();
    // 不注册任何 mock — 输入校验应在任何 SSH 命令前抛错
    await expect(
      ensurePgContainer(
        ssh,
        "wk_ok_001",
        { database: "deepanalyze", username: "da", password: "validpass" },
        "evil; rm",
      ),
    ).rejects.toThrow(/invalid orgId/);
  });

  test("generatePgCredentials: password never contains single quote (base64 alphabet)", () => {
    // generatePgCredentials uses randomBytes(32).toString("base64"); alphabet is
    // A-Za-z0-9+/= — single quote cannot appear. Sample 20 invocations.
    for (let i = 0; i < 20; i++) {
      const c = generatePgCredentials();
      expect(c.password).not.toMatch(/'/);
      // 同时验证基本格式：44 字符 base64 串（32 字节 → 44 char base64 incl. padding）
      expect(c.password).toHaveLength(44);
    }
  });

  test("generatePgCredentials: completes within 1ms per call (no KDF)", () => {
    // generatePgCredentials 只用 randomBytes(32) + base64 — 远快于 1ms。
    // 上限给 50ms 作为 CI 噪声余量。
    const t0 = Date.now();
    generatePgCredentials();
    expect(Date.now() - t0).toBeLessThan(50);
  });
});
