// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

// =============================================================================
// DeepAnalyze Hub - Server Entry Point
// =============================================================================

import "dotenv/config";
import { HUB_CONFIG } from "./core/config.js";
import { createApp } from "./server/app.js";
import { runMigrations } from "./store/migrations/runner.js";
import { closePool } from "./store/pg.js";

async function main() {
  console.info(`[Hub] Starting ${HUB_CONFIG.appName} v${HUB_CONFIG.version}`);
  console.info(`[Hub] Environment: ${HUB_CONFIG.env}`);

  // Run database migrations
  try {
    await runMigrations();
  } catch (err) {
    console.error("[Hub] Database migration failed. Check your PostgreSQL configuration.");
    console.error(err);
    process.exit(1);
  }

  // Create the Hono app
  const app = await createApp();

  // Start HTTP server
  const port = HUB_CONFIG.port;

  if (typeof Bun !== "undefined") {
    Bun.serve({
      port,
      fetch: app.fetch,
    });
  } else {
    const { serve } = await import("@hono/node-server");
    serve({ fetch: app.fetch, port });
  }

  console.info(`[Hub] Server running on http://localhost:${port}`);

  // ─── Loopback host auto-register (P1) ────────────────────────────
  const { ensureLoopbackHost } = await import("./services/loopback-register.js");
  await ensureLoopbackHost();

  // ─── Probe Agent (P1) ────────────────────────────────────────────
  const { probeAllHosts } = await import("./services/host-probe.js");
  const PROBE_INTERVAL_MS = HUB_CONFIG.probe.intervalSec * 1000;
  setTimeout(() => {
    probeAllHosts().catch((err) => console.error("[probe] initial run failed:", err));
  }, 30_000);  // 启动 30s 后跑一次
  setInterval(() => {
    probeAllHosts().catch((err) => console.error("[probe] periodic run failed:", err));
  }, PROBE_INTERVAL_MS);
  console.info(`[Hub] Probe agent registered: every ${HUB_CONFIG.probe.intervalSec}s`);

  // ─── Backup cleanup cron (Spec §7) ────────────────────────────────
  // 启动后 1 分钟跑一次（清理 Hub 重启期间积累的过期 backup）
  // 周期 24h（默认；可配 HUB_BACKUP_CLEANUP_INTERVAL_HOURS）
  const { cleanupExpiredBackups } = await import("./domain/backup-cleanup.js");
  const CLEANUP_INTERVAL_MS =
    HUB_CONFIG.backup.cleanupIntervalHours * 3600_000;

  setTimeout(() => {
    cleanupExpiredBackups().catch(err =>
      console.error("[backup-cleanup] initial run failed:", err),
    );
  }, 60_000);

  setInterval(() => {
    cleanupExpiredBackups().catch(err =>
      console.error("[backup-cleanup] periodic run failed:", err),
    );
  }, CLEANUP_INTERVAL_MS);

  console.info(
    `[Hub] Backup cleanup cron registered: every ${HUB_CONFIG.backup.cleanupIntervalHours}h`,
  );

  // ─── Endpoint Health Checker (Spec §6.3.4) ────────────────────────
  const { startEndpointHealthChecker } = await import("./services/endpoint-health-checker.js");
  startEndpointHealthChecker();
  console.info(`[endpoint-health-checker] started (interval=${
    process.env.ENDPOINT_HEALTH_CHECK_INTERVAL_SEC ?? "120"
  }s)`);

  console.info(`[Hub] API endpoints:`);
  console.info(`  GET  /api/health                     — Health check`);
  console.info(`  POST /api/v1/workers/register         — Worker registration`);
  console.info(`  POST /api/v1/workers/heartbeat        — Worker heartbeat`);
  console.info(`  GET  /api/v1/workers                  — List workers`);
  console.info(`  GET  /api/v1/config/recommended       — Get recommended config`);
  console.info(`  GET  /api/v1/config/versions          — Config version info`);
  console.info(`  GET  /api/v1/marketplace/skills       — Browse skills`);
  console.info(`  POST /api/v1/marketplace/skills/submit — Submit skill`);
  console.info(`  GET  /api/v1/marketplace/plugins      — Browse plugins`);
}

// Graceful shutdown
process.on("SIGINT", async () => {
  console.info("[Hub] Shutting down...");
  await closePool();
  process.exit(0);
});

process.on("SIGTERM", async () => {
  console.info("[Hub] Shutting down...");
  await closePool();
  process.exit(0);
});

main().catch((err) => {
  console.error("[Hub] Fatal error:", err);
  process.exit(1);
});
