// Copyright 2025-2026 钟河东 <zhonghedong@qq.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 合入 923 租户基线：执行/查询契约透传 tenantId；Phase 6.5: Add management API methods (MCP, plugin, hooks)；Phase 7: Full interface coverage (4.1.7 - 4.6.3, 22 missing interfaces)；Phase 9: ASR 与 Provider 测试保留在 TS 模型层，移出 AgentEngine 契约；Phase 9.1: 移除未使用的 KB 预处理专用契约；联调对齐：EngineReadiness 增加 model/media 字段；控制面方法增加可选 sessionId 参数（Java 属主校验）

// =============================================================================
// DeepAnalyze - Remote Agent Engine Abstraction
// =============================================================================
// Unified interface for agent execution, decoupling the TS API layer from the
// RemoteAgentEngine implementation that calls the Java service.
//
// Consumers should depend on this interface and obtain instances via
// agent-engine-factory.getAgentEngine(), never on Orchestrator directly.
// =============================================================================

import type {
  AgentEvent,
  AgentResult,
  AgentRunOptions,
  AgentStatus,
  AgentTask,
} from "../types.js";

/** A single subtask within an orchestrated run. */
export interface SubTask {
  id: string;
  agentType: string;
  input: string;
  status: AgentStatus;
  result: AgentResult | null;
  error: string | null;
}

/** The result of an orchestrated multi-agent run. */
export interface OrchestratorResult {
  /** The parent task ID. */
  taskId: string;
  /** All subtasks that were dispatched. */
  subTasks: SubTask[];
  /** Synthesized summary of all subtask results. */
  synthesis: string;
  /** Overall status: "completed" = all succeeded, "partial" = some failed, "failed" = all failed, "cancelled" = all cancelled. */
  status: "completed" | "partial" | "failed" | "cancelled" | "awaiting_answer";
  /** Aggregated token usage across all subtasks. */
  totalUsage: { inputTokens: number; outputTokens: number };
}

/** Options for a Java team execution routed through the run-stream contract. */
export interface RunCoordinatedOptions {
  sessionId?: string;
  tenantId?: string;
  teamId: string;
  signal?: AbortSignal;
  onEvent?: (event: AgentEvent) => void;
  onTaskStarted?: (taskId: string) => void;
}

/** Result of accepting a checkpoint continuation. */
export interface ResumeTaskResult {
  taskId: string;
  status: "resumed";
  duplicate: boolean;
  streamUrl: string;
}

/** Result of an injectMessage call — whether the task was found and the new queue length. */
export interface InjectMessageResult {
  success: boolean;
  queueLength: number;
}

/** MCP server connection status entry. */
export interface McpServerStatus {
  id: string;
  name: string;
  status: string;
  toolCount: number;
  error?: string;
}

/** Result of an MCP connect operation. */
export interface McpConnectResult {
  success: boolean;
  status?: McpServerStatus;
  verification?: 'unverified';
  effectiveAt?: 'next_task';
}

export type PluginActivationStatus = 'active' | 'inactive' | 'pending_reload' | 'failed' | 'restart_required' | 'not_installed';

/** Result of a plugin reload (enable/disable) operation. */
export interface PluginReloadResult {
  pluginId: string;
  success: boolean;
  enabled: boolean;
  activation?: PluginActivationStatus;
  active?: boolean;
  effectiveAt?: 'next_task';
}

/** Result of a hooks reload operation. */
export interface HooksReloadResult {
  success: boolean;
  hookCount: number;
  status?: 'configured' | 'invalid';
  effectiveAt?: 'next_task';
}


/** Tool definition (4.2.1). */
export interface ToolInfo {
  name: string;
  description: string;
  deferred: boolean;
  readOnly: boolean;
}

/** Plugin manifest (4.2.4). */
export interface PluginManifest {
  id: string;
  name: string;
  version: string;
  description?: string;
  author?: string;
  agents?: unknown[];
  defaultConfig?: Record<string, unknown>;
}

/**
 * Plugin runtime state (4.2.2, 4.2.3).
 *
 * Mirrors the TS-side PluginState so that routing plugin listing through the
 * engine keeps the /api/plugins response contract intact.
 */
export interface AgentPluginState {
  id: string;
  name: string;
  version: string;
  description: string;
  author?: string;
  enabled: boolean;
  loaded: boolean;
  active?: boolean;
  activationStatus?: PluginActivationStatus;
  generation?: number;
  config: Record<string, unknown>;
  toolNames: string[];
  agentTypes: string[];
  loadedAt: string;
  error: string | null;
  /** Java runtime registry observation; enabled remains the TS desired state. */
  runtimeStatus?: 'active' | 'inactive' | 'pending_reload' | 'degraded' | 'unknown' | 'not_installed';
  runtimeToolNames?: string[];
  runtimeObservedAt?: string;
  runtimeError?: string;
}

/** Skill summary (4.3.1). */
export interface SkillInfo {
  id: string;
  name: string;
  version: string;
  loaded: boolean;
}

/** Skill detail (4.3.2). */
export interface SkillDetail {
  id: string;
  name: string;
  prompt: string;
  tools: string[];
  variables: string[];
}

/** Skill resolve result (4.3.3). */
export interface SkillResolveResult {
  skillId: string;
  resolvedPrompt: string;
  tools: string[];
}

/** Skill run options (4.1.11). */
export interface SkillRunOptions {
  sessionId?: string;
  tenantId?: string;
  skillId: string;
  variables?: Record<string, string>;
  input?: string;
  kbId?: string;
  useAgentSkills?: boolean;
}

/** Workflow agent state (4.4.1). */
export interface WorkflowAgentState {
  id: string;
  role: string;
  status: string;
}

/**
 * Workflow state (4.4.1).
 *
 * Carries both the TS frontend-facing fields (workflowId, startTime,
 * durationMs) and the Java AgentEngine fields (id, agents, createdAt,
 * totalDuration) in one response shape.
 */
export interface WorkflowState {
  workflowId: string;
  sessionId: string;
  parentTaskId?: string;
  goal: string;
  teamName?: string;
  mode?: string;
  agentCount?: number;
  status: string;
  startTime: number;
  endTime?: number;
  durationMs?: number;
  agentRoles?: string[];
  error?: string;
  id?: string;
  agents?: WorkflowAgentState[];
  createdAt?: string;
  completedAt?: string | null;
  totalDuration?: number | null;
}

/** Config reload result (4.6.3). */
export interface ConfigReloadResult {
  reloaded: boolean;
  scope: string;
  accepted?: boolean;
  effectiveVersion?: string;
  reason?: string;
}

/** Plugin install result (4.2.9). */
export interface PluginInstallResult {
  pluginId: string;
  installed: boolean;
  activation?: PluginActivationStatus;
  active?: boolean;
  generation?: number;
  toolNames?: string[];
}

/** Plugin discover result (4.2.10). */
export interface PluginDiscoverResult {
  id: string;
  name: string;
  version: string;
}

/** Plugin delete result (4.2.7). */
export interface PluginDeleteResult {
  pluginId: string;
  deleted: boolean;
  activation?: 'pending_reload';
}

/** Plugin config result (4.2.8). */
export interface PluginConfigResult {
  pluginId: string;
  configUpdated: boolean;
  activation?: 'pending_reload';
  effectiveAt?: 'next_task';
}

/** Java service readiness status (plan 4.11). Mirrors /ready response from DaHealthController. */
export interface EngineReadiness {
  ready: boolean;
  db: boolean;
  model: boolean;
  media: boolean;
  toolRegistry: boolean;
}

/**
 * Unified agent execution interface.
 *
 * The TS layer always delegates execution to the remote Java AgentEngine service.
 */
export interface AgentEngine {
  /** Run a single agent task and return the final result. */
  runSingle(options: AgentRunOptions): Promise<AgentResult>;

  /** Run a single agent task, yielding events as they occur (SSE streaming). */
  runSingleGenerator(options: AgentRunOptions): AsyncGenerator<AgentEvent, AgentResult>;

  /** Run a coordinator-driven workflow that plans and dispatches subtasks. */
  runCoordinated(
    input: string,
    options?: RunCoordinatedOptions,
  ): Promise<OrchestratorResult>;

  /** Cancel a running task by ID. Returns true if a controller was found and aborted. */
  cancel(taskId: string, sessionId?: string, tenantId?: string): Promise<boolean>;

  /** Resolve a pending ask_user prompt with the user's answer. */
  resolveUserAnswer(taskId: string, answer: string, sessionId?: string, tenantId?: string, toolCallId?: string): Promise<boolean>;

  /** Resume a task that is waiting for an answer after an execution interruption. */
  resumeTask?(
    taskId: string,
    answer: string,
    idempotencyKey: string,
    sessionId?: string,
    tenantId?: string,
    toolCallId?: string,
  ): Promise<ResumeTaskResult>;

  /** Wait for a user's answer to an ask_user prompt during execution. Resolves with the answer text. */
  waitForUserAnswer(taskId: string): Promise<string>;

  /** Get the status of a task from the database. Returns null if not found. */
  getTaskStatus(taskId: string, sessionId?: string, tenantId?: string): Promise<AgentTask | null>;

  /** List all tasks for a given session, ordered by creation time (newest first). */
  listSessionTasks(sessionId: string, tenantId?: string): Promise<AgentTask[]>;

  /** Inject a follow-up user message into a running task's message queue. */
  injectMessage(taskId: string, message: string, sessionId?: string, tenantId?: string): Promise<InjectMessageResult>;

  /** Connect to an MCP server by ID (discovers tools). */
  connectMcp(serverId: string): Promise<McpConnectResult>;

  /** Get connection status for all MCP servers. */
  getMcpStatus(): Promise<McpServerStatus[]>;

  /** Enable or disable a plugin at runtime. */
  reloadPlugin(
    pluginId: string,
    action: "enable" | "disable",
    tenantId?: string,
  ): Promise<PluginReloadResult>;

  /** Reload hooks from settings into the running engine (plan 4.6.1). */
  reloadHooks(hooks?: unknown[], headers?: Headers): Promise<HooksReloadResult>;

  // -------------------------------------------------------------------------
  // Phase 7: Full interface coverage (4.1.7 - 4.6.3)
  // -------------------------------------------------------------------------

  /** Run a skill (4.1.11). */
  runSkill(options: SkillRunOptions): AsyncGenerator<AgentEvent, AgentResult>;

  /** List tools (4.2.1). */
  listTools(): Promise<ToolInfo[]>;

  /** List plugins (4.2.2). */
  listPlugins(): Promise<AgentPluginState[]>;

  /** Get plugin (4.2.3). */
  getPlugin(pluginId: string): Promise<AgentPluginState | null>;

  /** Register plugin (4.2.4). */
  registerPlugin(manifest: PluginManifest): Promise<AgentPluginState>;

  /** Enable plugin (4.2.5). */
  enablePlugin(pluginId: string, tenantId?: string): Promise<PluginReloadResult>;

  /** Disable plugin (4.2.6). */
  disablePlugin(pluginId: string, tenantId?: string): Promise<PluginReloadResult>;

  /** Unregister plugin (4.2.7). */
  unregisterPlugin(pluginId: string, tenantId?: string): Promise<PluginDeleteResult>;

  /** Update plugin config (4.2.8). */
  updatePluginConfig(pluginId: string, config: Record<string, unknown>): Promise<PluginConfigResult>;

  /** Install plugin (4.2.9). */
  installPlugin(packagePath: string): Promise<PluginInstallResult>;
  /** Install an uploaded ZIP into the shared plugin volume. */
  installPluginZip(zip: Uint8Array, tenantId?: string): Promise<PluginInstallResult>;

  /** Discover plugins in the given search paths (4.2.10). */
  discoverPlugins(searchPaths?: string[]): Promise<PluginDiscoverResult[]>;

  /** List skills, optionally filtered to one plugin (4.3.1). */
  listSkills(pluginId?: string): Promise<SkillInfo[]>;

  /** Get skill (4.3.2). */
  getSkill(skillId: string, tenantId?: string): Promise<SkillDetail | null>;

  /** Resolve skill (4.3.3). */
  resolveSkill(skillId: string, variables: Record<string, string>, tenantId?: string): Promise<SkillResolveResult>;

  /** List workflows (4.4.1). */
  listWorkflows(sessionId: string, tenantId?: string): Promise<WorkflowState[]>;

  /** Reload config (4.6.3). */
  reloadConfig(scope: string, headers?: Headers): Promise<ConfigReloadResult>;
  /** Check Java service readiness (plan 4.11): /ready returns component status. */
  readyCheck(): Promise<EngineReadiness>;

  /** Whether the engine is initialized and ready to accept requests. */
  isReady(): boolean;
}
