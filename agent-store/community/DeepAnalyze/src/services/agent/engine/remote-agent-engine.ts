// Copyright 2025-2026 钟河东 <zhonghedong@qq.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — Java API v1.0：适配 /api/agents 契约、维护 TS/Java 任务 ID 映射、插件管理保留 TS 数据层、保留后续 Java 计划接口

import { randomUUID } from 'node:crypto';
import type {
  AgentEngine,
  AgentPluginState,
  ConfigReloadResult,
  EngineReadiness,
  HooksReloadResult,
  InjectMessageResult,
  ResumeTaskResult,
  McpConnectResult,
  McpServerStatus,
  PluginConfigResult,
  PluginDeleteResult,
  PluginDiscoverResult,
  PluginInstallResult,
  PluginManifest,
  PluginReloadResult,
  RunCoordinatedOptions,
  SkillDetail,
  SkillInfo,
  SkillResolveResult,
  SkillRunOptions,
  SubTask,
  ToolInfo,
  WorkflowState,
} from './agent-engine.js';
import type { OrchestratorResult } from './agent-engine.js';
import type {
  AgentEvent,
  AgentResult,
  AgentRunOptions,
  AgentTask,
} from '../types.js';
import { AgentEngineClient } from './agent-engine-client.js';
import { RemotePluginControlPlane } from './remote-plugin-control-plane.js';
import { ConversationRunQueue } from './conversation-run-queue.js';
import { AgentEngineError } from './agent-engine-errors.js';
import {
  persistAgentEngineTaskId,
  rebindAgentEngineTaskId,
  resolveAgentEngineTaskMapping,
  setAgentEngineTaskId,
} from './agent-task-id-mapper.js';
import { getRepos } from '../../../store/repos/index.js';
import { getPool } from '../../../store/pg.js';
import type { Workflow } from '../../../store/repos/interfaces.js';
import { logInfo, logWarn } from '../../../utils/logger.js';
import { projectRemoteTerminal } from './remote-terminal-projection.js';

class TaskPersistenceError extends Error {}

type AgentTaskRepo = Awaited<ReturnType<typeof getRepos>>["agentTask"];

export class RemoteAgentEngine implements AgentEngine {
  private readonly conversations = new ConversationRunQueue();
  private client: AgentEngineClient;
  private ready = false;

  constructor(client?: AgentEngineClient) {
    this.client = client ?? new AgentEngineClient();
  }

  private async persistTaskStart(params: {
    taskId: string;
    agentType: string;
    input: string;
    sessionId?: string;
    tenantId?: string;
    parentTaskId?: string;
  }): Promise<void> {
    try {
      const repos = await getRepos();
      await repos.agentTask.create({
        id: params.taskId,
        agentType: params.agentType,
        input: params.input,
        sessionId: params.sessionId,
        tenantId: params.tenantId ?? 'default-user',
        parentTaskId: params.parentTaskId,
      });
      await repos.agentTask.updateStatus(params.taskId, 'running');
    } catch (err) {
      logWarn('[RemoteAgentEngine] persistTaskStart failed:', err);
      throw new TaskPersistenceError('Failed to persist task start', { cause: err });
    }
  }

  private async persistTaskEnd(
    taskId: string,
    status: string,
    output?: string,
    error?: string,
  ): Promise<void> {
    try {
      const repos = await getRepos();
      await repos.agentTask.updateStatus(taskId, status, output, error);
    } catch (err) {
      logWarn('[RemoteAgentEngine] persistTaskEnd failed:', err);
      throw new TaskPersistenceError('Failed to persist task state', { cause: err });
    }
  }

  private async enqueueRecovery(taskId: string, tenantId = 'default-user', reason: string): Promise<void> {
    const { getPool } = await import('../../../store/pg.js');
    const { RemoteTaskRecoveryRepo } = await import('../../../store/repos/remote-task-recovery.js');
    await new RemoteTaskRecoveryRepo(await getPool()).enqueue(taskId, tenantId, reason);
  }

  private async pluginControlPlane(tenantId?: string): Promise<RemotePluginControlPlane> {
    const repos = await getRepos();
    return new RemotePluginControlPlane(repos.plugin, this.client, {
      skillRepo: tenantId ? repos.forTenant(tenantId).agentSkill : repos.agentSkill,
      reconcileSkills: (tenantId, names) => this.client.reconcileSkills(tenantId, { names }),
    });
  }

  private async readSettingArray(key: string): Promise<unknown[]> {
    const repos = await getRepos();
    const raw = await repos.settings.get(key);
    if (raw === null || raw === '') { return []; }
    const parsed = JSON.parse(raw) as unknown;
    if (!Array.isArray(parsed)) { throw new Error(`${key} must be a JSON array`); }
    return parsed;
  }

  private async readMcpServers(): Promise<Array<Record<string, unknown>>> {
    return (await this.readSettingArray('mcp_servers')) as Array<Record<string, unknown>>;
  }

  private mcpStatus(server: Record<string, unknown>): McpServerStatus {
    const id = typeof server.id === 'string' ? server.id : '';
    const enabled = server.enabled !== false;
    return {
      id,
      name: typeof server.name === 'string' ? server.name : id,
      status: enabled ? 'configured' : 'disabled',
      toolCount: 0,
    };
  }

  private mapRepoTask(row: any): AgentTask {
    return {
      id: row.id,
      agentType: row.agentType ?? row.agent_type ?? 'unknown',
      status: (row.status ?? 'pending') as AgentTask['status'],
      input: typeof row.input === 'string' ? row.input : JSON.stringify(row.input ?? ''),
      output: typeof row.output === 'string' ? row.output : (row.output ? JSON.stringify(row.output) : null),
      error: row.error ?? null,
      parentId: row.parentId ?? row.parentTaskId ?? row.parent_task_id ?? null,
      sessionId: row.sessionId ?? row.session_id ?? null,
      createdAt: row.createdAt ?? (row.created_at instanceof Date ? row.created_at.toISOString() : String(row.created_at ?? new Date().toISOString())),
      completedAt: row.completedAt ?? (row.completed_at instanceof Date ? row.completed_at.toISOString() : (row.completed_at ?? null)),
      progress: [],
    };
  }

  private async bindTask(taskId: string, engineTaskId: string, options: {sessionId?: string; tenantId?: string}): Promise<void> {
    try { await persistAgentEngineTaskId(taskId, engineTaskId, options.sessionId); }
    catch (error) {
      await this.client.cancel(engineTaskId, options.sessionId, options.tenantId).catch(() => false);
      throw new TaskPersistenceError('Failed to persist remote task identity', { cause: error });
    }
  }

  async runSingle(options: AgentRunOptions): Promise<AgentResult> {
    if (options.onEvent) {
      const generator = this.runSingleGenerator(options);
      try {
        while (true) {
          const next = await generator.next();
          if (next.done === true) { return next.value; }
          options.onEvent(next.value);
        }
      } finally { await generator.return(undefined as never); }
    }
    return this.withConversation(options, () => this.runSingleRequest(options));
  }

  private async withConversation<T>(options: {sessionId?: string; tenantId?: string; signal?: AbortSignal}, run: () => Promise<T>): Promise<T> {
    const release = await this.conversations.acquire(options);
    try { return await run(); } finally { release(); }
  }

  private async runSingleRequest(options: AgentRunOptions): Promise<AgentResult> {
    const taskId = options.taskId ?? randomUUID();
    await this.persistTaskStart({ taskId, agentType: options.agentType || 'general', input: options.input, sessionId: options.sessionId, tenantId: options.tenantId, parentTaskId: options.parentTaskId });
    let result: AgentResult;
    let bound = false;
    try {
      result = await this.client.runSingle({ ...options, taskId: undefined });
      await this.bindTask(taskId, result.taskId, options);
      bound = true;
      if (result.status === 'awaiting_answer' && !result.question) {
        const askUser = await this.client.readAskUser(result.taskId, options.sessionId, options.tenantId);
        result.question = askUser.question;
        result.options = askUser.options ?? result.options;
      }
    } catch (error) {
      if (bound) { await this.enqueueRecovery(taskId, options.tenantId, 'response_read_interrupted'); }
      else if (!(error instanceof TaskPersistenceError)) {
        await this.persistTaskEnd(taskId, 'failed', undefined, error instanceof Error ? error.message : String(error));
      }
      throw error;
    }
    result.taskId = taskId;
    await this.persistTaskEnd(taskId, result.status ?? 'completed', result.output || result.question, result.error);
    return result;
  }

  async *runSingleGenerator(options: AgentRunOptions): AsyncGenerator<AgentEvent, AgentResult> {
    return yield* this.runTrackedGenerator(options, () => this.client.runStream({ ...options, taskId: undefined }));
  }

  private async *runTrackedGenerator(options: AgentRunOptions, createGenerator: () => AsyncGenerator<AgentEvent, AgentResult>): AsyncGenerator<AgentEvent, AgentResult> {
    const release = await this.conversations.acquire(options);
    try { return yield* this.runTrackedGeneratorUnlocked(options, createGenerator); }
    finally { release(); }
  }

  private async *runTrackedGeneratorUnlocked(options: AgentRunOptions, createGenerator: () => AsyncGenerator<AgentEvent, AgentResult>): AsyncGenerator<AgentEvent, AgentResult> {
    const taskId = options.taskId ?? randomUUID();
    await this.persistTaskStart({ taskId, agentType: options.agentType || 'general', input: options.input, sessionId: options.sessionId, tenantId: options.tenantId, parentTaskId: options.parentTaskId });
    const generator = createGenerator();
    let result: AgentResult;
    let engineTaskId: string | undefined;
    try {
      while (true) {
        const next = await generator.next();
        if (next.done === true) {
          result = next.value;
          if (!engineTaskId && result.taskId) { await this.bindTask(taskId, result.taskId, options); }
          break;
        }
        const event = next.value;
        if (!engineTaskId && typeof event.taskId === 'string') {
          engineTaskId = event.taskId;
          await this.bindTask(taskId, engineTaskId, options);
        }
        // Copy rather than mutate the client's event object.
        yield { ...event, taskId } as AgentEvent;
      }
    } catch (error) {
      if (engineTaskId && !(error instanceof TaskPersistenceError)) { await this.enqueueRecovery(taskId, options.tenantId, 'stream_interrupted'); }
      // A broken transport does not establish a Java task failure. Query-driven
      // reconciliation will converge the record once Java is reachable again.
      if (!engineTaskId && !(error instanceof TaskPersistenceError)) {
        await this.persistTaskEnd(taskId, 'failed', undefined, error instanceof Error ? error.message : String(error));
      }
      throw error;
    } finally { await generator.return(undefined as never); }
    result.taskId = taskId;
    await this.persistTaskEnd(taskId, result.status ?? 'completed', result.output || result.question, result.error);
    return result;
  }

  async runCoordinated(input: string, options?: RunCoordinatedOptions): Promise<OrchestratorResult> {
    if (!options?.teamId) {
      throw new Error('teamId is required for a coordinated run');
    }
    return this.withConversation(options, () => this.runCoordinatedRequest(input, options));
  }

  private async runCoordinatedRequest(input: string, options: RunCoordinatedOptions): Promise<OrchestratorResult> {
    const taskId = randomUUID();
    await this.persistTaskStart({taskId, agentType: 'coordinator', input, sessionId: options.sessionId, tenantId: options.tenantId});
    options.onTaskStarted?.(taskId);
    const generator = this.client.runStream({
      input,
      sessionId: options.sessionId,
      tenantId: options.tenantId,
      teamId: options.teamId,
      signal: options.signal,
    });
    const eventSubTasks = new Map<string, SubTask>();
    let result: AgentResult;
    let engineTaskId: string | undefined;
    try {
      while (true) {
        const next = await generator.next();
        if (next.done) {
          result = next.value;
          break;
        }
        const event = next.value;
        if (!engineTaskId && typeof event.taskId === 'string' && event.taskId) {
          await this.bindTask(taskId, event.taskId, options);
          engineTaskId = event.taskId;
        }
        const tsEvent = { ...event, taskId } as AgentEvent;
        this.trackCoordinatedSubTask(tsEvent, eventSubTasks);
        options.onEvent?.(tsEvent);
      }
      if (!engineTaskId && result.taskId) {
        await this.bindTask(taskId, result.taskId, options);
        engineTaskId = result.taskId;
      }
    } catch (error) {
      if (engineTaskId && !(error instanceof TaskPersistenceError)) {
        await this.enqueueRecovery(taskId, options.tenantId, 'stream_interrupted');
      }
      if (!engineTaskId && !(error instanceof TaskPersistenceError)) {
        await this.persistTaskEnd(taskId, 'failed', undefined, error instanceof Error ? error.message : String(error));
      }
      throw error;
    } finally {
      await generator.return(undefined as never);
    }

    const outcome = parseTeamOutcome(result.output);
    const coordinatedResult: OrchestratorResult = {
      taskId,
      subTasks: mergeTeamOutcomeSubTasks(outcome, eventSubTasks),
      synthesis: outcome?.finalOutput ?? (result.status === 'awaiting_answer' ? result.question ?? '' : result.output),
      status: mapTeamOutcomeStatus(outcome, result.status),
      totalUsage: result.usage ?? { inputTokens: 0, outputTokens: 0 },
    };
    await this.persistTaskEnd(taskId, coordinatedResult.status, coordinatedResult.synthesis);
    return coordinatedResult;
  }

  private trackCoordinatedSubTask(event: AgentEvent, subTasks: Map<string, SubTask>): void {
    if (event.type === 'workflow_agent_start') {
      subTasks.set(event.agentId, {
        id: event.agentId,
        agentType: event.role || event.agentId,
        input: event.task ?? '',
        status: 'running',
        result: null,
        error: null,
      });
      return;
    }
    if (event.type === 'workflow_agent_complete') {
      const existing = subTasks.get(event.agentId) ?? {
        id: event.agentId,
        agentType: event.role || event.agentId,
        input: '',
        status: 'running' as const,
        result: null,
        error: null,
      };
      subTasks.set(event.agentId, {
        ...existing,
        status: event.status,
        error: event.status === 'failed' ? `Workflow agent ${event.agentId} failed` : existing.error,
      });
    }
  }

  async cancel(taskId: string, sessionId?: string, tenantId?: string): Promise<boolean> {
    const mapping = await resolveAgentEngineTaskMapping(taskId, tenantId);
    if (!mapping) { return false; }
    let cancelled: boolean;
    try { cancelled = await this.client.cancel(mapping.engineTaskId, mapping.sessionId ?? sessionId, tenantId); }
    catch (error) {
      if (error instanceof AgentEngineError && error.responseStatus === 404) { return false; }
      throw error;
    }
    if (cancelled) { await this.persistTaskEnd(taskId, 'cancelled'); }
    return cancelled;
  }

  async resolveUserAnswer(taskId: string, answer: string, sessionId?: string, tenantId?: string, toolCallId?: string): Promise<boolean> {
    const mapping = await resolveAgentEngineTaskMapping(taskId, tenantId);
    if (!mapping) { return false; }
    const resolved = await this.client.resolveUserAnswer(mapping.engineTaskId, answer, mapping.sessionId ?? sessionId, tenantId, toolCallId);
    if (resolved) { await this.persistTaskEnd(taskId, 'running'); }
    return resolved;
  }

  async resumeTask(
    taskId: string,
    answer: string,
    idempotencyKey: string,
    sessionId?: string,
    tenantId?: string,
    toolCallId?: string,
  ): Promise<ResumeTaskResult> {
    const mapping = await resolveAgentEngineTaskMapping(taskId, tenantId);
    if (!mapping) { throw new Error('Remote task identity unavailable'); }
    const result = await this.client.resumeTask(
      mapping.engineTaskId,
      answer,
      idempotencyKey,
      mapping.sessionId ?? sessionId,
      tenantId,
      toolCallId,
    );
    if (result.taskId !== mapping.engineTaskId) {
      await rebindAgentEngineTaskId(taskId, mapping.engineTaskId, result.taskId, mapping.sessionId ?? sessionId);
    } else {
      setAgentEngineTaskId(taskId, result.taskId, mapping.sessionId ?? sessionId);
    }
    await this.persistTaskEnd(taskId, 'running');
    return { ...result, taskId, streamUrl: `/api/agents/stream/${taskId}` };
  }

  async waitForUserAnswer(taskId: string): Promise<string> {
    const mapping = await resolveAgentEngineTaskMapping(taskId);
    if (!mapping) { throw new Error('Remote task identity unavailable'); }
    return this.client.waitForUserAnswer(mapping.engineTaskId, mapping.sessionId);
  }

  async getTaskStatus(taskId: string, sessionId?: string, tenantId?: string): Promise<AgentTask | null> {
    const repos = await getRepos();
    const repo = tenantId ? repos.forTenant(tenantId).agentTask : repos.agentTask;
    const row = await repo.get(taskId);
    if (!row || (sessionId && row.sessionId !== sessionId)) { return null; }
    const task = this.mapRepoTask(row);
    if (row.engineTaskId && !['completed', 'failed', 'cancelled'].includes(task.status)) {
      return this.reconcileTask(task, repo, tenantId, row.engineTaskId);
    }
    return task;
  }

  private async reconcileTask(
    task: AgentTask,
    repo: AgentTaskRepo,
    tenantId?: string,
    engineTaskId = task.id,
  ): Promise<AgentTask> {
    if (['completed', 'failed', 'cancelled'].includes(task.status)) { return task; }
    try {
      const remote = await this.client.getTaskStatus(engineTaskId, task.sessionId ?? undefined, tenantId);
      if (!remote) { return task; }
      const continuation = {
        resumeState: remote.resumeState,
        resumable: remote.resumable,
        lastEventId: remote.lastEventId,
      };
      if (['completed', 'failed', 'cancelled'].includes(remote.status)) {
        await this.persistTaskEnd(task.id, remote.status, remote.output ?? undefined, remote.error ?? undefined);
        // Another TS instance can persist a newer terminal state while this
        // reconciliation write is in flight. The locally persisted state wins.
        const persisted = await repo.get(task.id);
        if (persisted) {
          try {
            await projectRemoteTerminal(await getPool(), persisted, tenantId ?? persisted.tenantId ?? 'default-user');
          } catch (projectionError) {
            logWarn('[RemoteAgentEngine] terminal message projection deferred', projectionError);
            await this.enqueueRecovery(task.id, tenantId ?? persisted.tenantId ?? 'default-user', 'terminal_projection_failed')
              .catch(error => logWarn('[RemoteAgentEngine] failed to enqueue terminal projection recovery', error));
          }
          return this.mapRepoTask(persisted);
        }
        return {
          ...task,
          status: remote.status,
          output: remote.output,
          error: remote.error,
          completedAt: remote.completedAt,
          ...continuation,
        };
      }
      return { ...task, status: remote.status, ...continuation };
    } catch (error) {
      logWarn('[RemoteAgentEngine] task reconciliation deferred', error);
      return task;
    }
  }

  async listSessionTasks(sessionId: string, tenantId?: string): Promise<AgentTask[]> {
    const repos = await getRepos();
    const repo = tenantId ? repos.forTenant(tenantId).agentTask : repos.agentTask;
    const rows = await repo.listBySession(sessionId);
    // Serial queries keep a long session from flooding Java with status requests.
    const tasks: AgentTask[] = [];
    for (const row of rows) { tasks.push((await this.getTaskStatus(row.id, sessionId, tenantId)) ?? this.mapRepoTask(row)); }
    return tasks;
  }

  async injectMessage(taskId: string, message: string, sessionId?: string, tenantId?: string): Promise<InjectMessageResult> {
    const mapping = await resolveAgentEngineTaskMapping(taskId, tenantId);
    if (!mapping) { return { success: false, queueLength: 0 }; }
    return this.client.injectMessage(mapping.engineTaskId, message, mapping.sessionId ?? sessionId, tenantId);
  }

  async connectMcp(serverId: string): Promise<McpConnectResult> {
    const server = (await this.readMcpServers()).find((item) => item.id === serverId);
    if (!server) {
      return {
        success: false,
        status: {
          id: serverId,
          name: serverId,
          status: 'not_found',
          toolCount: 0,
          error: 'MCP server is not configured.',
        },
      };
    }
    // success only means a matching saved server was found; Java receives the
    // settings snapshot in runtimeConfig on the next task and no live connect
    // acknowledgement is available here.
    return {
      success: true,
      status: this.mcpStatus(server),
      verification: 'unverified',
      effectiveAt: 'next_task',
    };
  }

  async getMcpStatus(): Promise<McpServerStatus[]> {
    return (await this.readMcpServers()).map((server) => this.mcpStatus(server));
  }

  async reloadPlugin(
    pluginId: string,
    action: 'enable' | 'disable',
    tenantId?: string,
  ): Promise<PluginReloadResult> {
    const controlPlane = await this.pluginControlPlane(tenantId);
    return controlPlane.setEnabled(pluginId, action === 'enable', { tenantId });
  }

  async reloadHooks(hooks?: unknown[], headers?: Headers): Promise<HooksReloadResult> {
    const values = hooks ?? await this.readSettingArray('agent_hooks');
    return {
      success: Array.isArray(values),
      hookCount: Array.isArray(values) ? values.filter((hook) => (hook as Record<string, unknown>).enabled !== false).length : 0,
      status: Array.isArray(values) ? 'configured' : 'invalid',
      effectiveAt: Array.isArray(values) ? 'next_task' : undefined,
    };
  }

  async readyCheck(): Promise<EngineReadiness> {
    return this.client.readyCheck();
  }

  async *runSkill(options: SkillRunOptions): AsyncGenerator<AgentEvent, AgentResult> {
    const runOptions = await this.client.prepareSkillRun(options);
    return yield* this.runTrackedGenerator(
      { ...runOptions, agentType: 'general' },
      () => this.client.runStream(runOptions),
    );
  }

  async listTools(): Promise<ToolInfo[]> {
    return this.client.listTools();
  }

  async listPlugins(): Promise<AgentPluginState[]> {
    return (await this.pluginControlPlane()).list();
  }

  async getPlugin(pluginId: string): Promise<AgentPluginState | null> {
    return (await this.pluginControlPlane()).get(pluginId);
  }

  async registerPlugin(manifest: PluginManifest): Promise<AgentPluginState> {
    return (await this.pluginControlPlane()).register(manifest);
  }

  async enablePlugin(pluginId: string, tenantId?: string): Promise<PluginReloadResult> {
    return this.reloadPlugin(pluginId, 'enable', tenantId);
  }

  async disablePlugin(pluginId: string, tenantId?: string): Promise<PluginReloadResult> {
    return this.reloadPlugin(pluginId, 'disable', tenantId);
  }

  async unregisterPlugin(pluginId: string, tenantId?: string): Promise<PluginDeleteResult> {
    return (await this.pluginControlPlane(tenantId)).unregister(pluginId, { tenantId });
  }

  async updatePluginConfig(
    pluginId: string,
    config: Record<string, unknown>,
  ): Promise<PluginConfigResult> {
    return (await this.pluginControlPlane()).updateConfig(pluginId, config);
  }

  async installPlugin(packagePath: string): Promise<PluginInstallResult> {
    return (await this.pluginControlPlane()).install(packagePath);
  }

  async installPluginZip(zip: Uint8Array, tenantId?: string): Promise<PluginInstallResult> {
    return (await this.pluginControlPlane(tenantId)).installZip(zip, { tenantId });
  }

  async discoverPlugins(searchPaths?: string[]): Promise<PluginDiscoverResult[]> {
    return (await this.pluginControlPlane()).discover(searchPaths);
  }

  async listSkills(pluginId?: string): Promise<SkillInfo[]> {
    return this.client.listSkills(pluginId);
  }

  async getSkill(skillId: string, tenantId?: string): Promise<SkillDetail | null> {
    return this.client.getSkill(skillId, tenantId);
  }

  async resolveSkill(
    skillId: string,
    variables: Record<string, string>,
    tenantId?: string,
  ): Promise<SkillResolveResult> {
    return this.client.resolveSkill(skillId, variables, tenantId);
  }

  async listWorkflows(sessionId: string, tenantId?: string): Promise<WorkflowState[]> {
    const effectiveTenantId = tenantId ?? 'default-user';
    const repos = await getRepos();
    const session = await repos.forTenant(effectiveTenantId).session.get(sessionId);
    if (!session) { return []; }
    const workflows = await repos.workflow.listBySession(sessionId);
    return workflows.map(mapWorkflowToState);
  }

  async reloadConfig(scope: string, headers?: Headers): Promise<ConfigReloadResult> {
    return headers ? this.client.reloadConfig(scope, headers) : this.client.reloadConfig(scope);
  }

  isReady(): boolean {
    return this.ready;
  }

  async checkHealth(): Promise<boolean> {
    this.ready = await this.client.health();
    if (this.ready) {
      logInfo('[RemoteAgentEngine] Java service is reachable');
    } else {
      logWarn('[RemoteAgentEngine] Java service is NOT reachable');
    }
    return this.ready;
  }
}

interface TeamOutcomeStep {
  member?: string;
  stepId?: string;
  skipped?: boolean;
  output?: string;
  failure?: string;
}

interface TeamOutcome {
  workflowId?: string;
  durationMs?: number;
  finalOutput?: string;
  status?: string;
  steps?: TeamOutcomeStep[];
}

function parseTeamOutcome(output: string | undefined): TeamOutcome | null {
  const text = output?.trim();
  if (!text) { return null; }
  for (let index = text.lastIndexOf('{'); index >= 0; index = text.lastIndexOf('{', index - 1)) {
    try {
      const parsed = JSON.parse(text.slice(index)) as unknown;
      if (parsed && typeof parsed === 'object' && !Array.isArray(parsed)) {
        const candidate = parsed as TeamOutcome;
        if (candidate.workflowId !== undefined || Array.isArray(candidate.steps)) {
          return candidate;
        }
      }
    } catch {
      // Java appends the outcome JSON after member summaries; keep scanning left.
    }
  }
  return null;
}

function mapTeamOutcomeStatus(
  outcome: TeamOutcome | null,
  remoteStatus: string | undefined,
): OrchestratorResult['status'] {
  if (outcome?.status === 'completed_with_failures') { return 'partial'; }
  if (outcome?.status === 'completed' || outcome?.status === 'partial' || outcome?.status === 'failed' || outcome?.status === 'cancelled') {
    return outcome.status;
  }
  if (remoteStatus === 'awaiting_answer' || remoteStatus === 'failed' || remoteStatus === 'cancelled') {
    return remoteStatus;
  }
  return 'completed';
}

function subTaskResult(id: string, output: string): AgentResult {
  return {
    taskId: id,
    output,
    toolCallsCount: 0,
    turnsUsed: 0,
    usage: { inputTokens: 0, outputTokens: 0 },
  };
}

function mergeTeamOutcomeSubTasks(
  outcome: TeamOutcome | null,
  eventSubTasks: Map<string, SubTask>,
): SubTask[] {
  if (!outcome?.steps) { return [...eventSubTasks.values()]; }
  const merged = new Map(eventSubTasks);
  outcome.steps.forEach((step, index) => {
    const id = step.stepId || step.member || `step-${index + 1}`;
    let existing = merged.get(id);
    let existingId = id;
    if (!existing && step.member) {
      for (const [eventKey, subTask] of merged) {
        if (subTask.agentType === step.member) {
          existing = subTask;
          existingId = eventKey;
          break;
        }
      }
    }
    if (existing && existingId !== id) { merged.delete(existingId); }
    const agentType = step.member || existing?.agentType || id;
    const output = step.output ?? existing?.result?.output ?? '';
    merged.set(id, {
      id,
      agentType,
      input: existing?.input ?? '',
      status: step.skipped ? 'cancelled' : step.failure ? 'failed' : 'completed',
      result: subTaskResult(id, output),
      error: step.failure || existing?.error || null,
    });
  });
  return [...merged.values()];
}

function mapWorkflowToState(workflow: Workflow): WorkflowState {
  const startTime = Date.parse(workflow.startedAt);
  const endTime = workflow.completedAt ? Date.parse(workflow.completedAt) : undefined;
  const durationMs = Number.isFinite(startTime) && endTime !== undefined && Number.isFinite(endTime)
    ? endTime - startTime
    : undefined;
  const result = workflow.result;
  const resultAgents = Array.isArray(result?.agents) ? result?.agents : undefined;

  return {
    workflowId: workflow.id,
    id: workflow.id,
    sessionId: workflow.sessionId,
    parentTaskId: workflow.parentTaskId ?? undefined,
    goal: workflow.goal ?? '',
    teamName: workflow.teamName ?? undefined,
    mode: workflow.mode ?? undefined,
    agentCount: workflow.agentCount ?? undefined,
    status: workflow.status,
    startTime,
    endTime,
    durationMs,
    agents: resultAgents,
    error: workflow.error ?? undefined,
    createdAt: workflow.startedAt,
    completedAt: workflow.completedAt ?? null,
    totalDuration: durationMs ?? null,
  };
}
