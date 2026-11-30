// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

// tests/routes/workers-deploy-config-template.test.ts
//
// T8 — config_template_id env injection on POST /deploy
//
// Two test groups:
//   1. Unit tests for `flattenTemplateToEnv` — the pure helper that flattens
//      nested JSONB into ENV_KEY pairs (e.g. llm.api_url → LLM_API_URL).
//   2. Integration test: POST /deploy with config_template_id → 202 response
//      (the route accepts the field and pre-creates the worker row).
//
// We can't easily mock deployWorkerStack (no DI — it's a direct import), so
// per the controller's guidance we take approach (A): unit-test the flatten
// helper thoroughly, and the integration test just verifies HTTP 202 + worker
// row creation. The actual envVar propagation into Docker is covered at the
// domain level (tests/domain/worker-deployment-stack.test.ts).
import { describe, test, expect, beforeEach, afterEach } from "bun:test";
import { Hono } from "hono";
import { getPool } from "../../src/store/pg";
import { issueTokenPair } from "../../src/domain/auth";
import { createWorkerRoutes } from "../../src/server/routes/workers";
import { flattenTemplateToEnv } from "../../src/domain/config-template";
import { encryptString } from "../../src/core/crypto";

// ─── Fixtures (same pattern as workers-deploy.test.ts) ───────────────────

const TEST_USER_ID = "test-ct-deploy-super-admin";
const TEST_ORG_ID = "test-ct-deploy-org";
const TEST_HOST_ID = "test-ct-deploy-host-server";
const TEST_TEMPLATE_ID = "tmpl_test_ct_deploy";

async function seedSuperAdmin(): Promise<void> {
  const pool = getPool();
  await pool.query(
    `INSERT INTO organizations (id, name, code, parent_id, level, path, type, settings)
     VALUES ($1, 'Test CT Deploy Org', 'test_ct_deploy_org', NULL, 0, $1, 'root', '{}'::jsonb)
     ON CONFLICT (id) DO NOTHING`,
    [TEST_ORG_ID],
  );
  await pool.query(
    `INSERT INTO users (id, username, display_name, is_super_admin, status)
     VALUES ($1, 'ct-deploy-admin', 'Test CT Admin', true, 'active')
     ON CONFLICT (id) DO NOTHING`,
    [TEST_USER_ID],
  );
}

async function seedHostServer(): Promise<void> {
  const pool = getPool();
  const encryptedKey = encryptString(
    "-----BEGIN OPENSSH PRIVATE KEY-----\nfake-key-for-ct-route-test-only\n-----END OPENSSH PRIVATE KEY-----\n",
  );
  await pool.query(
    `INSERT INTO host_servers (
       id, hostname, ssh_target_host, ssh_target_port, ssh_user,
       ssh_key_encrypted, port_range_start, port_range_end, port_block_size,
       status
     )
     VALUES ($1, $2, '127.0.0.1', 22, 'root', $3, 31000, 31009, 10, 'active')
     ON CONFLICT (id) DO UPDATE SET
       ssh_key_encrypted = EXCLUDED.ssh_key_encrypted,
       port_range_start  = EXCLUDED.port_range_start,
       port_range_end    = EXCLUDED.port_range_end,
       port_block_size   = EXCLUDED.port_block_size,
       status            = EXCLUDED.status`,
    [TEST_HOST_ID, "test-ct-deploy-host", encryptedKey],
  );
}

async function seedConfigTemplate(): Promise<void> {
  const pool = getPool();
  await pool.query(
    `INSERT INTO config_templates (id, org_id, scope, content, version, updated_by, updated_at)
     VALUES ($1, NULL, 'global', $2::jsonb, 1, $3, now())
     ON CONFLICT (id) DO UPDATE SET
       content = EXCLUDED.content,
       version = config_templates.version + 1,
       updated_by = EXCLUDED.updated_by,
       updated_at = now()`,
    [
      TEST_TEMPLATE_ID,
      JSON.stringify({
        llm: { api_url: "https://api.test.com/v1", api_key: "sk-test" },
        embedding: { api_url: "http://emb.test.com:8000" },
        apiKey: "global-key-123",
      }),
      TEST_USER_ID,
    ],
  );
}

async function cleanupFixture(): Promise<void> {
  const pool = getPool();
  await pool.query(
    `DELETE FROM deploy_jobs WHERE worker_id IN (
       SELECT id FROM workers WHERE organization_id = $1
     )`,
    [TEST_ORG_ID],
  );
  await pool.query(
    `DELETE FROM workers WHERE organization_id = $1`,
    [TEST_ORG_ID],
  );
  await pool.query(
    `DELETE FROM join_tokens WHERE organization_id = $1 OR created_by = $2`,
    [TEST_ORG_ID, TEST_USER_ID],
  );
  await pool.query(`DELETE FROM config_templates WHERE id = $1`, [TEST_TEMPLATE_ID]);
  await pool.query(`DELETE FROM host_servers WHERE id = $1`, [TEST_HOST_ID]);
  await pool.query(`DELETE FROM users WHERE id = $1`, [TEST_USER_ID]);
  await pool.query(`DELETE FROM organizations WHERE id = $1`, [TEST_ORG_ID]);
}

function buildApp(): Hono {
  const app = new Hono();
  app.route("/api/v1/workers", createWorkerRoutes());
  return app;
}

// ─── 1. Unit tests for flattenTemplateToEnv ──────────────────────────────

describe("flattenTemplateToEnv", () => {
  test("flattens nested objects to UPPER_SNAKE_CASE keys", () => {
    const result = flattenTemplateToEnv({
      llm: {
        api_url: "https://api.test.com/v1",
        api_key: "sk-test",
      },
      embedding: {
        api_url: "http://emb.test.com:8000",
      },
    });
    expect(result).toEqual({
      LLM_API_URL: "https://api.test.com/v1",
      LLM_API_KEY: "sk-test",
      EMBEDDING_API_URL: "http://emb.test.com:8000",
    });
  });

  test("handles flat top-level keys", () => {
    const result = flattenTemplateToEnv({
      apiKey: "global-key-123",
      maxTokens: 4096,
    });
    expect(result).toEqual({
      APIKEY: "global-key-123",
      MAXTOKENS: "4096",
    });
  });

  test("stringifies number and boolean values", () => {
    const result = flattenTemplateToEnv({
      config: {
        max_retries: 3,
        enabled: true,
        timeout: false,
      },
    });
    expect(result).toEqual({
      CONFIG_MAX_RETRIES: "3",
      CONFIG_ENABLED: "true",
      CONFIG_TIMEOUT: "false",
    });
  });

  test("skips null values", () => {
    const result = flattenTemplateToEnv({
      llm: {
        api_key: null,
        api_url: "https://keep.com",
      },
      thinking: null,
    });
    expect(result).toEqual({
      LLM_API_URL: "https://keep.com",
    });
  });

  test("skips arrays (not meaningful as env vars)", () => {
    const result = flattenTemplateToEnv({
      models: ["gpt-4", "claude-3"],
      config: {
        providers: ["openai", "anthropic"],
        timeout: 30,
      },
    });
    expect(result).toEqual({
      CONFIG_TIMEOUT: "30",
    });
  });

  test("deeply nested objects (3+ levels)", () => {
    const result = flattenTemplateToEnv({
      level1: {
        level2: {
          level3: {
            deep_key: "deep-value",
          },
        },
      },
    });
    expect(result).toEqual({
      LEVEL1_LEVEL2_LEVEL3_DEEP_KEY: "deep-value",
    });
  });

  test("empty object returns empty record", () => {
    expect(flattenTemplateToEnv({})).toEqual({});
  });

  test("null input returns empty record", () => {
    expect(flattenTemplateToEnv(null)).toEqual({});
  });

  test("array input returns empty record", () => {
    expect(flattenTemplateToEnv([1, 2, 3])).toEqual({});
  });

  test("non-object input returns empty record", () => {
    expect(flattenTemplateToEnv("string")).toEqual({});
    expect(flattenTemplateToEnv(42)).toEqual({});
    expect(flattenTemplateToEnv(true)).toEqual({});
    expect(flattenTemplateToEnv(undefined)).toEqual({});
  });

  test("three-way merge precedence: DA defaults < template < user env_vars", () => {
    // This is a documentation test showing the merge ordering that the
    // route does. The route spreads envVars in this order:
    //   { ...DA_*, ...templateEnvs, ...(body.env_vars || {}) }
    // So later keys win over earlier ones.
    const daDefaults = { DA_AUTH_MODE: "hub", DA_SERVER_URL: "http://hub:3000" };
    const templateEnvs = flattenTemplateToEnv({
      llm: { api_url: "https://template.example.com" },
    });
    const userEnvs = { MY_CUSTOM: "user-value", LLM_API_URL: "https://override.example.com" };

    const merged = { ...daDefaults, ...templateEnvs, ...userEnvs };

    // User env_vars override template envs
    expect(merged.LLM_API_URL).toBe("https://override.example.com");
    // Template envs are present
    expect(merged.MY_CUSTOM).toBe("user-value");
    // DA defaults survive when not overridden
    expect(merged.DA_AUTH_MODE).toBe("hub");
  });
});

// ─── 2. Integration test: POST /deploy with config_template_id ───────────

describe("POST /api/v1/workers/deploy with config_template_id", () => {
  beforeEach(async () => {
    await cleanupFixture();
    await seedSuperAdmin();
    await seedHostServer();
    await seedConfigTemplate();
  });
  afterEach(async () => {
    await cleanupFixture();
  });

  test("accepts config_template_id and returns 202 with worker row created", async () => {
    const { access_token } = issueTokenPair(TEST_USER_ID);
    const app = buildApp();

    const res = await app.request("/api/v1/workers/deploy", {
      method: "POST",
      headers: { Authorization: `Bearer ${access_token}`, "Content-Type": "application/json" },
      body: JSON.stringify({
        organization_id: TEST_ORG_ID,
        host_server_id: TEST_HOST_ID,
        image_tag: "da-base-v1.0.0-amd64",
        config_template_id: TEST_TEMPLATE_ID,
        assigned_user_id: "usr_test_target_user",
      }),
    });

    expect(res.status).toBe(202);
    const body = await res.json();
    expect(body.status).toBe("deploying");
    expect(body.worker_id).toMatch(/^wkr_[0-9a-f]{32}$/);
    expect(body.host_server_id).toBe(TEST_HOST_ID);

    // Worker row was pre-created
    const pool = getPool();
    const { rows } = await pool.query(
      `SELECT id, status, organization_id FROM workers WHERE id = $1`,
      [body.worker_id],
    );
    expect(rows.length).toBe(1);
    expect(rows[0].status).toBe("pending");
    expect(rows[0].organization_id).toBe(TEST_ORG_ID);
  });

  test("accepts config_template_id pointing to non-existent template (no error, just no envs)", async () => {
    const { access_token } = issueTokenPair(TEST_USER_ID);
    const app = buildApp();

    const res = await app.request("/api/v1/workers/deploy", {
      method: "POST",
      headers: { Authorization: `Bearer ${access_token}`, "Content-Type": "application/json" },
      body: JSON.stringify({
        organization_id: TEST_ORG_ID,
        host_server_id: TEST_HOST_ID,
        image_tag: "da-base-v1.0.0-amd64",
        config_template_id: "tmpl_does_not_exist",
      }),
    });

    // Route should still succeed — non-existent template just means no templateEnvs
    expect(res.status).toBe(202);
    const body = await res.json();
    expect(body.status).toBe("deploying");
  });

  test("works without config_template_id (backward compatible)", async () => {
    const { access_token } = issueTokenPair(TEST_USER_ID);
    const app = buildApp();

    const res = await app.request("/api/v1/workers/deploy", {
      method: "POST",
      headers: { Authorization: `Bearer ${access_token}`, "Content-Type": "application/json" },
      body: JSON.stringify({
        organization_id: TEST_ORG_ID,
        host_server_id: TEST_HOST_ID,
        image_tag: "da-base-v1.0.0-amd64",
      }),
    });

    expect(res.status).toBe(202);
    const body = await res.json();
    expect(body.status).toBe("deploying");
  });
});
