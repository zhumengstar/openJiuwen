// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 编码规范：日志输出统一收口到 logger

// =============================================================================
// src/setup/emergency-reset.ts
// =============================================================================
// Emergency recovery: when Hub is unreachable and admins need access.
// Validates recovery.key (proving filesystem access), then creates a
// temporary 24h emergency-admin account in local auth mode.
//
// Usage: bun run src/setup/emergency-reset.ts
//   or:  da-admin (if installed via npm install -g)
// =============================================================================

import { existsSync } from "node:fs";
import { resolve } from "node:path";
import { randomBytes } from "node:crypto";
import { hashPassword } from "../services/auth/local-idp.js";
import { getRepos } from "../store/repos/index.js";
import { logErrorOutput, logInfo } from '../utils/logger.js';


export async function emergencyReset(): Promise<void> {
  logInfo("=== DeepAnalyze Emergency Reset ===");

  // Step 1: validate recovery.key exists (proves filesystem access to the server)
  const recoveryKeyPath = process.env.DA_RECOVERY_KEY || resolve(process.cwd(), "data/auth/recovery.key");
  if (!existsSync(recoveryKeyPath)) {
    logErrorOutput(`Recovery key not found: ${recoveryKeyPath}`);
    logErrorOutput("This command must be run on the DA server itself.");
    process.exit(1);
  }

  // Step 2: temporarily switch to local mode for this session
  process.env.DA_AUTH_MODE = "local";

  // Step 3: create emergency-admin account (24h expiry)
  const tempPassword = randomBytes(8).toString("hex");
  const username = "emergency-admin";
  const hash = await hashPassword(tempPassword);

  const repo = (await getRepos()).settings;
  await repo.set("auth", JSON.stringify({
    mode: "local",
    username,
    passwordHash: hash,
    expiresAt: new Date(Date.now() + 24 * 3600 * 1000).toISOString(),
    emergency: true,
  }));

  // Step 4: output credentials
  logInfo("\n========================================");
  logInfo("Emergency admin credentials (24h):");
  logInfo(`  Username: ${username}`);
  logInfo(`  Password: ${tempPassword}`);
  logInfo("========================================\n");
  logInfo("Once Hub is restored, switch back:");
  logInfo("  1. Set DA_AUTH_MODE=hub");
  logInfo("  2. Restart DA");
}

// Entry point when run directly
if (import.meta.main) {
  emergencyReset().catch(err => {
    logErrorOutput(err);
    process.exit(1);
  });
}
