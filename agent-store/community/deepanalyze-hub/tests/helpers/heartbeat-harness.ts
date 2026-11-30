// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

// tests/helpers/heartbeat-harness.ts
//
// Test harness for heartbeat integration tests.
// Seeds a host_server + an authenticated worker (with a known token),
// provides callHeartbeat() to POST to the heartbeat route.
import { Hono } from "hono";
import { randomUUID } from "node:crypto";
import { seedWorker, cleanupWorker, cleanupHostGpuStatus } from "./seed.js";
import { query } from "../../src/store/pg.js";
import { createWorkerRoutes } from "../../src/server/routes/workers.js";

export interface SeedAuthedWorkerCtx {
  workerId: string;
  token: string;
  hostId: string;
}

/**
 * Seed a host_server + a worker linked to it with a known token.
 * Returns { workerId, token, hostId } for use in test assertions.
 */
export async function seedAuthedWorker(): Promise<SeedAuthedWorkerCtx> {
  const hostId = `hst_test_${randomUUID().slice(0, 13)}`;
  const token = `tok_hb_${randomUUID()}`;
  const workerId = await seedWorker({ hostId, token });
  return { workerId, token, hostId };
}

/**
 * Clean up: delete worker (cascades to worker_endpoints),
 * delete host_gpu_status rows, delete host_server.
 */
export async function cleanupAuthedWorker(ctx: SeedAuthedWorkerCtx): Promise<void> {
  await cleanupWorker(ctx.workerId);
  await cleanupHostGpuStatus(ctx.hostId);
  await query(`DELETE FROM host_servers WHERE id = $1`, [ctx.hostId]);
}

/**
 * Build a Hono app with worker routes mounted at /api/v1/workers.
 */
function buildApp(): Hono {
  const app = new Hono();
  app.route("/api/v1/workers", createWorkerRoutes());
  return app;
}

/**
 * POST to /api/v1/workers/heartbeat with the given token and body.
 */
export async function callHeartbeat(
  token: string,
  body: Record<string, unknown>,
): Promise<Response> {
  const app = buildApp();
  const res = await app.request("/api/v1/workers/heartbeat", {
    method: "POST",
    headers: {
      Authorization: `Bearer ${token}`,
      "Content-Type": "application/json",
    },
    body: JSON.stringify(body),
  });
  return res;
}
