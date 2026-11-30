// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 编码规范：为单语句分支补充花括号；编码规范：日志输出统一收口到 logger；移除 Docling 自动安装标记

// =============================================================================
// DeepAnalyze - Docker Compose Service Auto-Detection
// =============================================================================
// In Docker Compose deployment, embedding/whisper/mineru run as separate
// containers and never go through DA's module-supervisor lifecycle — so
// module_states stays at the seeded not_installed+disabled and ASR/embedding
// auto-configuration never kicks in (#245).
//
// This module detects Docker Compose mode at startup, probes each service's
// health endpoint (using Docker service hostnames from env vars), and
// transitions module_states to running so the rest of the startup sequence
// (autoConfigureEmbedding / autoConfigureASR) works normally.
// =============================================================================

import { existsSync } from "node:fs";
import { logInfo } from '../utils/logger.js';
import { checkMinerUHealth } from '../services/document-processors/mineru-health.js';


type ModuleId = "embedding" | "asr" | "mineru";

interface ServiceProbe {
  moduleId: ModuleId;
  url: string;
  /** Whether this service has an HTTP health endpoint to probe. */
  hasHealth: boolean;
}

/**
 * Detect Docker Compose mode. Signals (any one):
 *   - DA_DEPLOYMENT_MODE=docker-compose (explicit)
 *   - /.dockerenv exists (running inside a container)
 *   - EMBEDDING_HOST set to a non-loopback value (Dockerfile.offline sets "embedding")
 */
export function isDockerComposeMode(): boolean {
  if (process.env.DA_DEPLOYMENT_MODE === "docker-compose") { return true; }
  if (existsSync("/.dockerenv")) { return true; }
  const embeddingHost = process.env.EMBEDDING_HOST ?? "";
  return embeddingHost !== "" && !["127.0.0.1", "localhost", "0.0.0.0", ""].includes(embeddingHost);
}

function buildProbes(): ServiceProbe[] {
  const embeddingHost = process.env.EMBEDDING_HOST ?? "embedding";
  const embeddingPort = process.env.EMBEDDING_PORT ?? "11435";
  const whisperHost = process.env.WHISPER_HOST ?? "whisper";
  const whisperPort = process.env.WHISPER_HTTP_PORT ?? "9877";
  const mineruHost = process.env.MINERU_HOST ?? "mineru";
  const mineruPort = process.env.MINERU_PORT ?? "8001";

  return [
    { moduleId: "embedding", url: `http://${embeddingHost}:${embeddingPort}/health`, hasHealth: true },
    { moduleId: "asr", url: `http://${whisperHost}:${whisperPort}/health`, hasHealth: true },
    { moduleId: "mineru", url: `http://${mineruHost}:${mineruPort}`, hasHealth: true },
  ];
}

/**
 * Probe Docker Compose services and transition module_states to running.
 * Called at startup before autoConfigureEmbedding / autoConfigureASR.
 *
 * Safe to call in non-Docker mode (returns immediately).
 * Does NOT override user-configured modules (only transitions disabled/not_installed).
 */
export async function autoConfigureDockerServices(): Promise<void> {
  if (!isDockerComposeMode()) { return; }

  const { getPool } = await import("../store/pg.ts");
  const { PgModuleStatesRepo } = await import("../store/repos/module-states.ts");
  const repo = new PgModuleStatesRepo(await getPool());

  logInfo("[DockerDetector] Docker Compose mode detected — probing containerized services");

  for (const probe of buildProbes()) {
    try {
      let healthy = false;
      let healthUrl = probe.url;
      if (probe.moduleId === "mineru") {
        const health = await checkMinerUHealth(probe.url, 3000);
        healthy = health.healthy;
        healthUrl = health.endpoint ?? probe.url;
      } else {
        const resp = await fetch(probe.url, { signal: AbortSignal.timeout(3000) });
        healthy = resp.ok;
      }
      if (!healthy) { continue; }

      const existing = await repo.get(probe.moduleId);
      // Only transition modules that are still in the seeded/disabled state —
      // don't clobber a user's explicit remote/disabled configuration.
      if (existing && (existing.mode === "disabled" || existing.status === "not_installed")) {
        await repo.upsert({
          moduleId: probe.moduleId,
          status: "running",
          mode: "local",
          processType: "docker",
          startedAt: new Date(),
          lastError: null,
        });
        logInfo(`[DockerDetector] ${probe.moduleId}: healthy at ${healthUrl} → module_states = running/local/docker`);
      }
    } catch {
      // Service not reachable yet — skip silently (container may still be starting)
    }
  }

}
