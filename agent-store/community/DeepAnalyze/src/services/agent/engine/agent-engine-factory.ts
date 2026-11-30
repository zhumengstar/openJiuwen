// Copyright 2025-2026 钟河东 <zhonghedong@qq.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — Remote-only 重构：仅保留 Java AgentEngine 调用路径

// =============================================================================
// DeepAnalyze - Remote Agent Engine Factory
// =============================================================================
// Lazily-initialized singleton factory for AgentEngine instances.
// It always creates RemoteAgentEngine and delegates execution to the Java service.
//
// Uses a cached instance, an initialization promise for concurrent callers,
// and reset support for tests / reconfiguration.
// =============================================================================

import type { AgentEngine } from "./agent-engine.js";
import { logInfo } from '../../../utils/logger.js';


/** Singleton engine instance. */
let engineInstance: AgentEngine | null = null;

/** Initialization promise so concurrent callers don't duplicate work. */
let initPromise: Promise<AgentEngine> | null = null;

/**
 * Get (or lazily initialize) the singleton AgentEngine instance.
 *
 */
export async function getAgentEngine(): Promise<AgentEngine> {
  if (engineInstance) {
    return engineInstance;
  }

  if (initPromise) {
    return initPromise;
  }

  initPromise = createEngine();

  try {
    engineInstance = await initPromise;
    return engineInstance;
  } catch (err) {
    // Reset so a future call can retry
    initPromise = null;
    throw err;
  }
}

/** Check if the agent engine has been initialized. */
export function isAgentEngineReady(): boolean {
  return engineInstance !== null;
}

/** Reset the singleton (useful for tests or reconfiguration). */
export function resetAgentEngine(): void {
  engineInstance = null;
  initPromise = null;
}

async function createEngine(): Promise<AgentEngine> {
  const { RemoteAgentEngine } = await import("./remote-agent-engine.js");
  const engine = new RemoteAgentEngine();
  if (!await engine.checkHealth()) {
    throw new Error('Remote AgentEngine is not ready; no local execution fallback is available');
  }
  logInfo("[AgentEngine] RemoteAgentEngine initialized");
  return engine;
}
