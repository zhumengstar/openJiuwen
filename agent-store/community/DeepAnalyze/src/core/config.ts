/** Tool-platform polling tenants, matching the source branch deployment contract. */
export function parseCronTenantIds(value: string | undefined): string[] {
  const tenants = (value ?? '').split(',').map(value => value.trim()).filter(Boolean);
  return tenants.length > 0 ? [...new Set(tenants)] : ['default-user'];
}

// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 编码规范：为单语句分支补充花括号；Agent执行层 remote-only 重构：保留远程 Java AgentEngine 配置；engineUrl 默认端口为 Java 侧 8192，engineSecret 默认空（Java auth.enabled=false）

// =============================================================================
// DeepAnalyze - Central Configuration
// =============================================================================
//
// Single source of truth for all runtime configuration knobs.  Environment
// variables take precedence over the defaults below.
// =============================================================================

import { readFileSync } from "node:fs";
import { join } from "node:path";
import { PROJECT_ROOT } from "./paths.js";

function readPackageVersion(): string {
  // Single source of truth for the runtime version is package.json. Avoids
  // the recurring drift where a `chore: bump to vX` commit forgets to update
  // a hardcoded string here (and in MCP clientInfo). Read once at startup.
  try {
    const pkg = JSON.parse(readFileSync(join(PROJECT_ROOT, "package.json"), "utf-8"));
    if (pkg && typeof pkg.version === "string" && pkg.version) { return pkg.version; }
  } catch {
    // package.json unreadable — fall through to fallback below.
  }
  return "0.0.0-unknown";
}

export const DEEPANALYZE_CONFIG = {
  /** Human-readable application name (used in logs, prompts, etc.) */
  appName: "DeepAnalyze",

  /** Semantic version of the application (read from package.json). */
  version: readPackageVersion(),

  /** Name of the context / system-instructions template file.
   *  Replaces the upstream CLAUDE.md convention. */
  systemFile: "SYSTEM.md",

  /** Permission mode.  "bypassPermissions" means every tool call is
   *  auto-approved (see src/core/auto-approve.ts). */
  permissionMode: "bypassPermissions" as const,

  /** Whether to inject git context into the system prompt. */
  includeGitContext: false,

  /** Whether to load and inject CLAUDE.md files from the working tree. */
  includeClaudeMd: false,

  /** Root data directory (knowledge base, uploads, etc.). */
  dataDir: process.env.DATA_DIR || "data",

  /** HTTP server port for the API layer. */
  port: parseInt(process.env.PORT || "21000", 10),

  /** Path to the YAML model configuration file. */
  modelConfigPath: process.env.MODEL_CONFIG || "config/default.yaml",

  /** Run mode: "standalone" (default) or "worker" (when DA_SERVER_URL is set). */
  runMode: (process.env.DA_SERVER_URL ? "worker" : "standalone") as "standalone" | "worker",

  /** Server URL for Worker mode. Empty in standalone mode. */
  serverUrl: process.env.DA_SERVER_URL || "",

  /** Worker ID. "auto" generates and persists a UUID in dataDir/.worker-id. */
  workerId: process.env.DA_WORKER_ID || "auto",

  /** Authentication token issued by the Server during registration. */
  workerToken: process.env.DA_WORKER_TOKEN || "",

  /** Agent engine configuration for the remote Java service. */
  knowledgeServiceUrl: process.env.KNOWLEDGE_SERVICE_URL || "",
  toolPlatformUrl: process.env.TOOL_PLATFORM_URL || "",
  cronTenantIds: parseCronTenantIds(process.env.CRON_TENANT_IDS),

  /** Optional Prometheus-compatible query backend for exported OTel metrics. */
  telemetry: {
    metricsQueryUrl: process.env.OTEL_METRICS_QUERY_URL || "",
  },

  agent: {
    /** Remote-only execution: the TS layer always delegates to the Java service. */
    engineMode: "remote" as const,
    /** Remote Java AgentEngine service URL. */
    engineUrl: process.env.AGENT_ENGINE_URL || "http://localhost:8192",
    /** HTTP request timeout for remote engine calls (milliseconds). */
    engineTimeoutMs: parseInt(process.env.AGENT_ENGINE_TIMEOUT || "300000", 10),
    /** Shared secret for TS-to-Java auth (X-Engine-Secret header, plan 4.0). */
    engineSecret: process.env.AGENT_ENGINE_SECRET || "",
  },
} as const

/** Type helper: extracts the type of DEEPANALYZE_CONFIG for downstream consumers. */
export type DeepAnalyzeConfig = typeof DEEPANALYZE_CONFIG
