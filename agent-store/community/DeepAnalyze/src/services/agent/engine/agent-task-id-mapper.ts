// Copyright 2025-2026 钟河东 <zhonghedong@qq.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { getRepos } from '../../../store/repos/index.js';

export interface AgentEngineTaskMapping {
  engineTaskId: string;
  sessionId?: string;
}

const engineTaskMappings = new Map<string, AgentEngineTaskMapping>();

export function setAgentEngineTaskId(
  tsTaskId: string,
  engineTaskId: string,
  sessionId?: string,
): void {
  engineTaskMappings.set(tsTaskId, { engineTaskId, sessionId });
}

export function getAgentEngineTaskId(tsTaskId: string): string | undefined {
  return engineTaskMappings.get(tsTaskId)?.engineTaskId;
}

export function getAgentEngineTaskSessionId(tsTaskId: string): string | undefined {
  return engineTaskMappings.get(tsTaskId)?.sessionId;
}

export function clearAgentEngineTaskIds(): void {
  engineTaskMappings.clear();
}

/** Persist before publishing an event so a TS restart cannot lose task identity. */
export async function persistAgentEngineTaskId(taskId: string, engineTaskId: string, sessionId?: string): Promise<void> {
  const repos = await getRepos();
  await repos.agentTask.bindEngineTaskId(taskId, engineTaskId);
  setAgentEngineTaskId(taskId, engineTaskId, sessionId);
}

/** Resume may create a new Java task; only replace the identity observed before resume. */
export async function rebindAgentEngineTaskId(
  taskId: string,
  previousEngineTaskId: string,
  engineTaskId: string,
  sessionId?: string,
): Promise<void> {
  const repos = await getRepos();
  await repos.agentTask.rebindEngineTaskId(taskId, previousEngineTaskId, engineTaskId);
  setAgentEngineTaskId(taskId, engineTaskId, sessionId);
}

/** Tenant-aware lookups always consult the owned row; the cache is never authorization. */
export async function resolveAgentEngineTaskMapping(taskId: string, tenantId?: string): Promise<AgentEngineTaskMapping | undefined> {
  if (!tenantId && engineTaskMappings.has(taskId)) { return engineTaskMappings.get(taskId); }
  const repos = await getRepos();
  const repo = tenantId ? repos.forTenant(tenantId).agentTask : repos.agentTask;
  const task = await repo.get(taskId);
  if (!task?.engineTaskId) { return undefined; }
  return { engineTaskId: task.engineTaskId, sessionId: task.sessionId ?? undefined };
}
