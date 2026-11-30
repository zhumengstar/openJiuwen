// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

// deepanalyze-hub/tests/routes/host-servers-ssh-key.test.ts
import { describe, test, expect, beforeAll } from "bun:test";
import { createHubTestApp } from "../helpers/test-app";

describe("POST /api/v1/host-servers with ssh_private_key_pem", () => {
  let app: { request: (r: string, init?: RequestInit) => Promise<Response> };
  let accessToken: string;

  beforeAll(async () => {
    const ctx = await createHubTestApp({ role: "super_admin" });
    app = ctx.app;
    accessToken = ctx.accessToken;
  });

  test("ssh_private_key_pem 在 POST 时被加密存储", async () => {
    const pem =
      "-----BEGIN OPENSSH PRIVATE KEY-----\nfake-key-for-test\n-----END OPENSSH PRIVATE KEY-----\n";
    const r = await app.request("/api/v1/host-servers", {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        Authorization: `Bearer ${accessToken}`,
      },
      body: JSON.stringify({
        hostname: `hs-ssh-test-${Date.now()}`,
        ssh_target_host: "10.0.99.99",
        ssh_private_key_pem: pem,
      }),
    });
    expect(r.status).toBe(201);
    const body = await r.json();
    expect(body.id).toBeDefined();

    // 验证响应不返回明文 PEM
    expect(JSON.stringify(body)).not.toContain("BEGIN OPENSSH");

    // 验证响应不返回 ssh_key_encrypted 内容（应为 undefined 或 null）
    expect(body.ssh_key_encrypted).toBeUndefined();

    // 验证 DB 中有加密后的 ssh_key_encrypted
    const { getPool } = await import("../../src/store/pg");
    const { rows } = await getPool().query(
      "SELECT ssh_key_encrypted FROM host_servers WHERE id=$1",
      [body.id],
    );
    expect(rows[0].ssh_key_encrypted).toBeTruthy();
    expect(rows[0].ssh_key_encrypted).not.toContain("BEGIN OPENSSH");

    // Cleanup
    await app.request(`/api/v1/host-servers/${body.id}`, {
      method: "DELETE",
      headers: { Authorization: `Bearer ${accessToken}` },
    });
  });

  test("GET 响应不含明文 PEM", async () => {
    // First seed a host with SSH key
    const pem =
      "-----BEGIN OPENSSH PRIVATE KEY-----\nfake-key-for-get-test\n-----END OPENSSH PRIVATE KEY-----\n";
    const createRes = await app.request("/api/v1/host-servers", {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        Authorization: `Bearer ${accessToken}`,
      },
      body: JSON.stringify({
        hostname: `hs-ssh-get-${Date.now()}`,
        ssh_target_host: "10.0.99.100",
        ssh_private_key_pem: pem,
      }),
    });
    const created = await createRes.json();

    try {
      // GET list
      const r = await app.request("/api/v1/host-servers", {
        headers: { Authorization: `Bearer ${accessToken}` },
      });
      const body = await r.json();
      expect(JSON.stringify(body)).not.toContain("BEGIN OPENSSH");
      expect(JSON.stringify(body)).not.toContain("ssh_key_encrypted");

      // GET by id
      const r2 = await app.request(`/api/v1/host-servers/${created.id}`, {
        headers: { Authorization: `Bearer ${accessToken}` },
      });
      const body2 = await r2.json();
      expect(JSON.stringify(body2)).not.toContain("BEGIN OPENSSH");
      expect(body2.ssh_key_encrypted).toBeUndefined();
    } finally {
      // Cleanup
      await app.request(`/api/v1/host-servers/${created.id}`, {
        method: "DELETE",
        headers: { Authorization: `Bearer ${accessToken}` },
      });
    }
  });
});
