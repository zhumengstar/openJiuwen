// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 编码规范：为单语句分支补充花括号；日志输出统一收口到 logger

// =============================================================================
// src/setup/web-wizard-routes.ts
// Web-based setup wizard HTTP routes. Mounted at /api/setup.
// Public (bypasses auth) — see PUBLIC_AUTH_PATHS in auth middleware.
// =============================================================================

import { Hono } from "hono";
import { detectEnvironment } from "./environment.js";
import { runWizard, saveConfig, isSetupComplete, type WizardInput } from "./wizard.js";
import { downloadModel, type ModelSource } from "../services/model-downloader.js";
import { hashPassword } from "../services/auth/local-idp.js";
import { getRepos } from "../store/repos/index.js";
import { logErrorOutput, logInfo } from '../utils/logger.js';


export function createSetupRoutes(): Hono {
  const app = new Hono();

  // GET /api/setup/state — current wizard completion flag
  app.get("/state", (c) => c.json({ complete: isSetupComplete() }));

  // GET /api/setup/environment — Phase 1 hardware/network probe
  app.get("/environment", async (c) => {
    const env = await detectEnvironment();
    return c.json(env);
  });

  // POST /api/setup/complete — accept all wizard inputs, apply config
  app.post("/complete", async (c) => {
    if (isSetupComplete()) {
      return c.json({ error: "setup already complete" }, 409);
    }
    const input = await c.req.json<WizardInput>();

    // Validate mode-specific required fields before applying any side effects.
    // Returns 400 with a clear error so the wizard frontend can surface the
    // problem to the user instead of silently writing half-baked config.
    const missing: string[] = [];
    if (input.mode === "personal" && input.authChoice === "local") {
      if (!input.adminUsername) { missing.push("adminUsername"); }
      if (!input.adminPassword) { missing.push("adminPassword"); }
    } else if (input.mode === "enterprise_worker") {
      if (!input.hubUrl) { missing.push("hubUrl"); }
      if (!input.joinToken) { missing.push("joinToken"); }
    }
    if (missing.length > 0) {
      return c.json({
        error: "missing required fields",
        fields: missing,
      }, 400);
    }

    // Phase 3: create admin account (local mode only)
    if (input.mode === "personal" && input.authChoice === "local"
        && input.adminUsername && input.adminPassword) {
      const repo = (await getRepos()).settings;
      const hash = await hashPassword(input.adminPassword);
      await repo.set("auth", JSON.stringify({
        mode: "local",
        username: input.adminUsername,
        passwordHash: hash,
      }));
    }

    const result = runWizard(input);
    await saveConfig(result);

    return c.json({ ok: true, envVars: result.envVars });
  });

  // POST /api/setup/download — trigger a single model download (polled by frontend)
  app.post("/download", async (c) => {
    const body = await c.req.json<{ modelName: string; source: ModelSource }>();
    // Fire-and-forget; frontend polls local model list to track progress
    downloadModel(body.modelName, body.source, (p) => {
      logInfo(`[wizard-download] ${p.fileName}: ${p.percent.toFixed(1)}%`);
    }).catch(err => logErrorOutput("[wizard-download] failed:", err));
    return c.json({ ok: true, message: "download started" }, 202);
  });

  return app;
}
