// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 编码规范：为单语句分支补充花括号

/**
 * Centralized path resolution for compiled and dev modes.
 *
 * In dev mode (tsx): process.cwd() is the project root.
 * In compiled mode (bun run dist/main.js): process.cwd() is the project root
 * (the binary runs from /app in Docker or from the project dir in bare metal).
 * Override with DA_PROJECT_ROOT env var for non-standard deployments.
 */
import { resolve } from "node:path";

function resolveProjectRoot(): string {
  if (process.env.DA_PROJECT_ROOT) { return resolve(process.env.DA_PROJECT_ROOT); }
  return resolve(process.cwd());
}

export const PROJECT_ROOT = resolveProjectRoot();
export const FRONTEND_DIST = resolve(PROJECT_ROOT, "frontend", "dist");
export const DA_ASSETS_DIR = resolve(PROJECT_ROOT, "da-assets");
export const CONFIG_DIR = resolve(PROJECT_ROOT, "config");
export const COMPOSE_DEV_FILE = resolve(PROJECT_ROOT, "docker-compose.dev.yml");
