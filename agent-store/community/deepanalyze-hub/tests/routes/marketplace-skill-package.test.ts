// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

// Skill 包传输协议（M3，与 DA v1.0.5 hub-client 联动）：
// - POST /skills/submit 与 /skills/submit-hub 接受可选的
//   packageTarGzBase64 + packageFileCount，校验后落 package_tar_gz /
//   package_file_count 列
// - GET /skills/:slug/download 返回 camelCase 的 packageTarGzBase64 /
//   packageFileCount；无包技能字段不出现（legacy 兼容，DA 侧零变化）

import { describe, test, expect, beforeAll, afterAll } from "bun:test";
import { Hono } from "hono";
import { randomUUID } from "node:crypto";
import { gzipSync } from "node:zlib";
import { createMarketplaceRoutes } from "../../src/server/routes/marketplace";
import { issueTokenPair } from "../../src/domain/auth";
import { getPool } from "../../src/store/pg";

// ─── Inline fixtures (same shape as sso.test.ts / auth-me.test.ts) ────────

const label = randomUUID().replace(/-/g, "").slice(0, 10);

async function seedFixture(): Promise<{
  userId: string;
  workerToken: string;
}> {
  const pool = getPool();
  const orgId = `org_test_${label}`;
  const userId = `usr_test_${label}`;
  const hostServerId = `hst_test_${label}`;
  const workerId = `wkr_test_${label}`;
  const workerToken = `wkt_test_${label}_${randomUUID().replace(/-/g, "")}`;

  await pool.query(
    `INSERT INTO organizations (id, name, code, parent_id, level, path, type, settings)
     VALUES ($1, $2, $2, NULL, 0, $1, 'root', '{}'::jsonb)
     ON CONFLICT (id) DO NOTHING`,
    [orgId, `Test Org ${label}`],
  );
  await pool.query(
    `INSERT INTO users (id, username, display_name, organization_id, status)
     VALUES ($1, $2, $3, $4, 'active')
     ON CONFLICT (id) DO NOTHING`,
    [userId, userId, `Test User ${label}`, orgId],
  );
  await pool.query(
    `INSERT INTO host_servers (id, hostname, ssh_target_host, status)
     VALUES ($1, $2, '127.0.0.1', 'active')
     ON CONFLICT (id) DO NOTHING`,
    [hostServerId, `test-host-${label}`],
  );
  await pool.query(
    `INSERT INTO workers (id, hostname, status, worker_token, host_id, host_port, assigned_user_id)
     VALUES ($1, $2, 'approved', $3, $4, 21000, $5)
     ON CONFLICT (id) DO NOTHING`,
    [workerId, `test-worker-${label}`, workerToken, hostServerId, userId],
  );

  return { userId, workerToken };
}

async function cleanupFixture(): Promise<void> {
  const pool = getPool();
  await pool.query(
    `DELETE FROM marketplace_skills WHERE slug LIKE 'da-pkg-${label}%'`,
  );
  await pool.query(`DELETE FROM workers WHERE id = $1`, [`wkr_test_${label}`]);
  await pool.query(`DELETE FROM host_servers WHERE id = $1`, [`hst_test_${label}`]);
  await pool.query(`DELETE FROM users WHERE id = $1`, [`usr_test_${label}`]);
  await pool.query(`DELETE FROM organizations WHERE id = $1`, [`org_test_${label}`]);
}

function buildApp(): Hono {
  const app = new Hono();
  app.route("/api/v1/marketplace", createMarketplaceRoutes());
  return app;
}

// 与 marketplace.ts 的 slug 生成规则保持一致
function slugify(name: string): string {
  return name
    .toLowerCase()
    .replace(/[^a-z0-9\u4e00-\u9fff]+/g, "-")
    .replace(/^-|-$/g, "");
}

function makePackage(): { bytes: Buffer; base64: string } {
  const bytes = gzipSync(Buffer.from(`skill package fixture ${label}`, "utf-8"));
  return { bytes, base64: bytes.toString("base64") };
}

function baseBody(name: string) {
  return {
    name,
    description: "package transport test skill",
    prompt: "You are a test skill.",
    tools: ["*"],
    modelRole: "main",
    tags: ["test"],
  };
}

// ─── Tests ────────────────────────────────────────────────────────────────

describe("skill package transport (M3)", () => {
  const app = buildApp();
  let userId = "";
  let workerToken = "";

  beforeAll(async () => {
    const fx = await seedFixture();
    userId = fx.userId;
    workerToken = fx.workerToken;
  });
  afterAll(async () => {
    await cleanupFixture();
  });

  test("带包提交：落库 + download 返回 camelCase 包字段且字节一致", async () => {
    const pkg = makePackage();
    const name = `da-pkg-${label}-full`;
    const slug = slugify(name);

    const res = await app.request("/api/v1/marketplace/skills/submit", {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        Authorization: `Bearer ${workerToken}`,
      },
      body: JSON.stringify({
        ...baseBody(name),
        packageTarGzBase64: pkg.base64,
        packageFileCount: 3,
      }),
    });
    expect(res.status).toBe(200);
    const submitted = (await res.json()) as { submissionId: string };
    expect(submitted.submissionId).toBeTruthy();

    // 包列已持久化
    const pool = getPool();
    const { rows } = await pool.query<{
      package_tar_gz: string | null;
      package_file_count: number | null;
    }>(
      `SELECT package_tar_gz, package_file_count FROM marketplace_skills WHERE slug = $1`,
      [slug],
    );
    expect(rows.length).toBe(1);
    expect(rows[0].package_tar_gz).toBe(pkg.base64);
    expect(rows[0].package_file_count).toBe(3);

    // 审批后 download 返回 camelCase 字段，字节级一致，不泄漏 snake 列
    await pool.query(
      `UPDATE marketplace_skills SET review_status = 'approved', published_at = now() WHERE slug = $1`,
      [slug],
    );
    const dl = await app.request(
      `/api/v1/marketplace/skills/${encodeURIComponent(slug)}/download`,
      { headers: { Authorization: `Bearer ${workerToken}` } },
    );
    expect(dl.status).toBe(200);
    const body = (await dl.json()) as Record<string, unknown>;
    expect(body.packageTarGzBase64).toBe(pkg.base64);
    expect(body.packageFileCount).toBe(3);
    expect("package_tar_gz" in body).toBe(false);
    expect("package_file_count" in body).toBe(false);
    expect(
      Buffer.from(body.packageTarGzBase64 as string, "base64").equals(pkg.bytes),
    ).toBe(true);
  });

  test("无包提交（legacy）：包列为 NULL，download 响应不含包字段", async () => {
    const name = `da-pkg-${label}-legacy`;
    const slug = slugify(name);

    const res = await app.request("/api/v1/marketplace/skills/submit", {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        Authorization: `Bearer ${workerToken}`,
      },
      body: JSON.stringify(baseBody(name)),
    });
    expect(res.status).toBe(200);

    const pool = getPool();
    await pool.query(
      `UPDATE marketplace_skills SET review_status = 'approved', published_at = now() WHERE slug = $1`,
      [slug],
    );
    const dl = await app.request(
      `/api/v1/marketplace/skills/${encodeURIComponent(slug)}/download`,
      { headers: { Authorization: `Bearer ${workerToken}` } },
    );
    expect(dl.status).toBe(200);
    const body = (await dl.json()) as Record<string, unknown>;
    expect("packageTarGzBase64" in body).toBe(false);
    expect("packageFileCount" in body).toBe(false);
  });

  test("非法 base64 → 400 且不入库", async () => {
    const name = `da-pkg-${label}-badb64`;
    const res = await app.request("/api/v1/marketplace/skills/submit", {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        Authorization: `Bearer ${workerToken}`,
      },
      body: JSON.stringify({
        ...baseBody(name),
        packageTarGzBase64: "!!!not-base64!!!",
        packageFileCount: 1,
      }),
    });
    expect(res.status).toBe(400);
    const pool = getPool();
    const { rows } = await pool.query(
      `SELECT id FROM marketplace_skills WHERE slug = $1`,
      [slugify(name)],
    );
    expect(rows.length).toBe(0);
  });

  test("字段不齐全 / fileCount 非法 → 400", async () => {
    const pool = getPool();

    // 只带 packageFileCount，缺 packageTarGzBase64
    const r1 = await app.request("/api/v1/marketplace/skills/submit", {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        Authorization: `Bearer ${workerToken}`,
      },
      body: JSON.stringify({ ...baseBody(`da-pkg-${label}-half`), packageFileCount: 2 }),
    });
    expect(r1.status).toBe(400);

    // 只带 packageTarGzBase64，缺 packageFileCount
    const pkg = makePackage();
    const r2 = await app.request("/api/v1/marketplace/skills/submit", {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        Authorization: `Bearer ${workerToken}`,
      },
      body: JSON.stringify({
        ...baseBody(`da-pkg-${label}-half2`),
        packageTarGzBase64: pkg.base64,
      }),
    });
    expect(r2.status).toBe(400);

    // 空包（fileCount=0）：DA 发布侧拒绝发空包，Hub 侧同样拒绝
    const r3 = await app.request("/api/v1/marketplace/skills/submit", {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        Authorization: `Bearer ${workerToken}`,
      },
      body: JSON.stringify({
        ...baseBody(`da-pkg-${label}-empty`),
        packageTarGzBase64: pkg.base64,
        packageFileCount: 0,
      }),
    });
    expect(r3.status).toBe(400);

    const { rows } = await pool.query(
      `SELECT id FROM marketplace_skills WHERE slug LIKE 'da-pkg-${label}-h%' OR slug LIKE 'da-pkg-${label}-e%'`,
    );
    expect(rows.length).toBe(0);
  });

  test("超传输帽 → 413（HUB_PKG_TRANSPORT_MAX_MB 显式 0 = 0 字节帽）", async () => {
    const pkg = makePackage();
    const prev = process.env.HUB_PKG_TRANSPORT_MAX_MB;
    process.env.HUB_PKG_TRANSPORT_MAX_MB = "0";
    try {
      const res = await app.request("/api/v1/marketplace/skills/submit", {
        method: "POST",
        headers: {
          "Content-Type": "application/json",
          Authorization: `Bearer ${workerToken}`,
        },
        body: JSON.stringify({
          ...baseBody(`da-pkg-${label}-toobig`),
          packageTarGzBase64: pkg.base64,
          packageFileCount: 1,
        }),
      });
      expect(res.status).toBe(413);
      const errBody = (await res.json()) as { error?: string };
      expect(errBody.error).toContain("HUB_PKG_TRANSPORT_MAX_MB");
    } finally {
      if (prev === undefined) delete process.env.HUB_PKG_TRANSPORT_MAX_MB;
      else process.env.HUB_PKG_TRANSPORT_MAX_MB = prev;
    }
  });

  test("submit-hub（JWT 路径）共享同一校验：非法 base64 → 400", async () => {
    const { access_token } = issueTokenPair(userId);
    const res = await app.request("/api/v1/marketplace/skills/submit-hub", {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        Authorization: `Bearer ${access_token}`,
      },
      body: JSON.stringify({
        ...baseBody(`da-pkg-${label}-ui`),
        packageTarGzBase64: "###",
        packageFileCount: 1,
      }),
    });
    expect(res.status).toBe(400);
  });
});
