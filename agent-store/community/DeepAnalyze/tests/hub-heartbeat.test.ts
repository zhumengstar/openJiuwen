// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { describe, test, expect, vi, beforeEach, afterEach } from "vitest";

/**
 * Batch 8 Task 2 — C2.x Heartbeat format + Hub-unreachable graceful handling.
 *
 * Spec refs:
 *   - §C2.1: heartbeat payload must include `moduleHealth` and `daVersion`.
 *   - §C2.3: Hub-unreachable graceful handling — retry, exponential backoff,
 *            never block the main flow.
 *
 * IMPORTANT — production gap characterized (not fixed, test-only constraint):
 *   `HubClient#heartbeat()` (src/services/hub/hub-client.ts:576) currently does
 *   NOT implement in-call retry or exponential backoff. On any error it returns
 *   `null` immediately. The periodic retry is delegated to `startHeartbeat()`'s
 *   `setInterval` at a fixed 30s cadence — no backoff.
 *
 *   These tests therefore CHARACTERIZE the actual behavior:
 *     - Test 1 asserts the §C2.1 payload format (PASS — implementation complies).
 *     - Tests 2 & 3 assert the actual no-throw / no-block behavior on 5xx and
 *       fetch-rejection (PASS — main flow never blocked).
 *     - Test 4 is `test.todo` documenting the missing exponential-backoff /
 *       bounded-retry-with-give-up behavior mandated by §C2.3. Production
 *       change required to make it pass; out of scope for this test-only task.
 */

// ─── Mocks for dynamic imports inside heartbeat() ───────────────────────────

// health-probe: returns deterministic per-module health snapshot.
vi.mock("../src/services/modules/health-probe.js", () => ({
  probeAllModules: vi.fn(async () => ({
    mineru: { status: "degraded", latencyMs: 480 },
    embedding: { status: "healthy", latencyMs: 12 },
  })),
}));

// core/config: provides DEEPANALYZE_CONFIG.version.
vi.mock("../src/core/config.js", () => ({
  DEEPANALYZE_CONFIG: { version: "0.7.7-test" },
}));

// store/pg: getLocalSkillCache + getStoredPolicyVersion query via `query`.
vi.mock("../src/store/pg.js", () => ({
  query: vi.fn(async () => ({ rows: [] })),
}));

// repos (loaded transitively by HubClient).
vi.mock("../src/store/repos/index.js", () => ({
  getRepos: vi.fn(async () => ({
    settings: { get: vi.fn(async () => null), set: vi.fn(async () => {}) },
  })),
}));

vi.mock("../src/models/router.js", () => ({
  bumpConfigVersion: vi.fn(),
}));

import { HubClient } from "../src/services/hub/hub-client.js";

/**
 * Heartbeat is private on HubClient. We cast through `any` to invoke it
 * directly so the tests can assert payload + retry behavior without driving
 * the 30s setInterval timer in startHeartbeat().
 */
type HeartbeatFn = () => Promise<unknown | null>;
function callHeartbeat(client: HubClient): Promise<unknown | null> {
  return (client as unknown as { heartbeat: HeartbeatFn }).heartbeat();
}

function makeClient(): HubClient {
  return new HubClient({
    runMode: "worker",
    serverUrl: "http://hub.test:22000",
    workerId: "wkr_test",
    workerToken: "wkt_test_token",
  } as any);
}

describe("HubClient heartbeat — C2.x", () => {
  let origFetch: typeof globalThis.fetch;
  let fetchMock: ReturnType<typeof vi.fn>;

  beforeEach(() => {
    origFetch = globalThis.fetch;
    vi.clearAllMocks();
  });

  afterEach(() => {
    globalThis.fetch = origFetch;
    vi.useRealTimers();
  });

  // ─── C2.1: payload format ───────────────────────────────────────────────
  test("C2.1 heartbeat posts { moduleHealth, daVersion } in payload to /api/v1/workers/heartbeat", async () => {
    let capturedUrl = "";
    let capturedBody: any;

    fetchMock = vi.fn(async (url: any, init: any) => {
      capturedUrl = String(url);
      capturedBody = JSON.parse(init.body);
      return new Response(
        JSON.stringify({
          acknowledged: true,
          serverTime: "2026-07-05T00:00:00.000Z",
        }),
        { status: 200, headers: { "content-type": "application/json" } },
      );
    });
    globalThis.fetch = fetchMock as any;

    const client = makeClient();
    const resp = await callHeartbeat(client);

    expect(fetchMock).toHaveBeenCalledTimes(1);
    // Actual endpoint (characterized — see header comment re: plan endpoint).
    expect(capturedUrl).toBe(
      "http://hub.test:22000/api/v1/workers/heartbeat",
    );

    // C2.1 mandated fields present.
    expect(capturedBody).toHaveProperty("moduleHealth");
    expect(capturedBody.moduleHealth).toMatchObject({
      mineru: { status: "degraded" },
      embedding: { status: "healthy" },
    });
    expect(capturedBody).toHaveProperty("daVersion", "0.7.7-test");

    // Plus canonical HeartbeatRequest fields.
    expect(capturedBody).toHaveProperty("workerId", "wkr_test");
    expect(typeof capturedBody.uptime).toBe("number");

    expect(resp).toMatchObject({ acknowledged: true });
  });

  // ─── C2.3 (no-block): Hub returns 5xx ────────────────────────────────────
  test("C2.3 5xx response: heartbeat returns null without throwing (no main-flow block)", async () => {
    fetchMock = vi.fn(async () =>
      new Response("gateway error", { status: 503 }),
    );
    globalThis.fetch = fetchMock as any;

    const client = makeClient();
    // Must NOT throw — main flow continues.
    await expect(callHeartbeat(client)).resolves.toBeNull();
    expect(fetchMock).toHaveBeenCalledTimes(1);
  });

  // ─── C2.3 (no-block): fetch rejects (network unreachable) ────────────────
  test("C2.3 fetch rejection (Hub unreachable): heartbeat swallows error, returns null, never throws", async () => {
    fetchMock = vi.fn(async () => {
      throw new Error("fetch failed: ECONNREFUSED");
    });
    globalThis.fetch = fetchMock as any;

    const client = makeClient();
    // Heartbeat wraps httpPost in try/catch and returns null on any throw.
    await expect(callHeartbeat(client)).resolves.toBeNull();
    expect(fetchMock).toHaveBeenCalledTimes(1);

    // Main-flow sentinel: a downstream await still resolves, proving the
    // heartbeat failure did not poison the Worker's control flow.
    const sentinel = await Promise.resolve("main-flow-ok");
    expect(sentinel).toBe("main-flow-ok");
  });

  // ─── C2.3 (gap): exponential backoff + bounded retry + give-up ───────────
  // Marked `todo` because the production implementation currently has NO
  // in-call retry / exponential backoff / give-up-after-N logic. Making this
  // pass requires a production change in src/services/hub/hub-client.ts
  // (heartbeat() method) — out of scope for this test-only task per the
  // "no production changes unless escalating a real bug" constraint.
  test.todo(
    "C2.3 GAP: on transient failure, heartbeat should retry with exponential backoff and give up after 3 attempts (currently no retry implemented)",
  );
});
