import type { WorkflowEvent } from './remote-workflow-types.js';
// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 合入 923 租户基线：AgentRunOptions 增加 tenantId

// =============================================================================
// DeepAnalyze - Agent Type Definitions
// =============================================================================
// Core types for the standalone agent execution system.
// =============================================================================

import type { ChatMessage } from "../../models/provider.js";

// ---------------------------------------------------------------------------
// Agent definition
// ---------------------------------------------------------------------------

/**
 * Defines a type of agent with its capabilities, system prompt, and tool access.
 */
export interface AgentDefinition {
  /** Unique identifier for this agent type */
  agentType: string;
  /** Human-readable description of when to use this agent */
  description: string;
  /** System prompt for this agent */
  systemPrompt: string;
  /** Tools this agent can use (tool names). Use ["*"] for all tools. */
  tools: string[];
  /** Model role to use (defaults to "main") */
  modelRole?: "main" | "summarizer" | "embedding" | "vlm";
  /** Maximum turns before stopping (default 20) */
  maxTurns?: number;
  /** Whether this agent runs in read-only mode */
  readOnly?: boolean;
  /**
   * C3.4: Maximum output tokens for this agent type.
   * Overrides the default maxTokens calculation.
   * - Analysis/report agents: 32768+ (detailed reports need more space)
   * - Simple Q&A agents: 8192 (concise answers)
   * - Undefined: use system default (16384)
   */
  outputTokenBudget?: number;
}

// ---------------------------------------------------------------------------
// Tool interface
// ---------------------------------------------------------------------------

/**
 * A tool that can be used by an agent.
 * Follows the same pattern as the existing DeepAnalyze tools (KBSearchTool, etc.).
 */
export interface AgentTool {
  readonly name: string;
  readonly description: string;
  execute(input: Record<string, unknown>): Promise<unknown>;
  /** Optional JSON schema for input validation */
  inputSchema?: Record<string, unknown>;

  /**
   * Whether this tool is read-only for the given input. Read-only tools
   * don't modify state and can safely run in parallel.
   * Default: false
   */
  isReadOnly?(input: Record<string, unknown>): boolean;

  /**
   * Whether this tool can run concurrently with other tools for the given input.
   * Default: same as isReadOnly
   */
  isConcurrencySafe?(input: Record<string, unknown>): boolean;

  /**
   * Whether this tool performs destructive operations (delete, overwrite, send).
   * Default: false
   */
  isDestructive?(input: Record<string, unknown>): boolean;

  /**
   * Max chars before tool result gets persisted to disk.
   * Infinity = never persist. Default: 50_000
   */
  maxResultSizeChars?: number;

  /**
   * Default timeout in ms for a single tool execution.
   * Framework wraps execution in Promise.race — on timeout, returns
   * an error tool result to the agent so it can retry or finish.
   * Default: 120_000 (2 min). Set to 0 for no timeout.
   */
  defaultTimeoutMs?: number;

  /**
   * Whether this tool should be deferred (not sent in initial tool definitions).
   * Discovered via tool_discover at runtime.
   * Default: false
   */
  shouldDefer?: boolean;

  /**
   * Whether this tool requires KB scope to be useful.
   * If true, the tool is excluded from LLM tool definitions when no KB is
   * associated with the current session (no scopeKbIds in execution context).
   * Saves ~2000-3000 tokens/request in non-KB sessions.
   */
  requiresKbScope?: boolean;

  /**
   * Whether this tool requires web search scope (scope.webSearch === true).
   * If true, the tool is excluded from LLM tool definitions when the user
   * has disabled web search in the analysis scope. This lets users control
   * whether the agent can access the internet (KB-only mode vs KB+web mode).
   */
  requiresWebScope?: boolean;
}

// ---------------------------------------------------------------------------
// Execution status
// ---------------------------------------------------------------------------

/** Status of an agent task */
export type AgentStatus =
  | "pending"
  | "running"
  | "awaiting_answer"
  | "completed"
  | "failed"
  | "cancelled";

// ---------------------------------------------------------------------------
// Task tracking
// ---------------------------------------------------------------------------

/**
 * An instance of an agent execution. Tracks the full lifecycle of a task
 * from creation through completion.
 */
export interface AgentTask {
  id: string;
  agentType: string;
  status: AgentStatus;
  /** The original prompt/task input */
  input: string;
  /** Final result text */
  output: string | null;
  /** Error message if failed */
  error: string | null;
  /** Parent task ID for sub-agents */
  parentId: string | null;
  /** Associated chat session */
  sessionId: string | null;
  createdAt: string;
  completedAt: string | null;
  /** Remote continuation state; absent for local-only task records. */
  resumeState?: "none" | "awaiting_answer" | "resume_in_flight";
  resumable?: boolean;
  lastEventId?: string | null;
  /** Turn-by-turn progress messages */
  progress: AgentProgressEntry[];
}

/**
 * A single progress entry recording activity during an agent turn.
 */
export interface AgentProgressEntry {
  turn: number;
  timestamp: string;
  type: "thinking" | "tool_call" | "tool_result" | "text" | "error";
  content: string;
  toolName?: string;
  toolInput?: Record<string, unknown>;
  toolOutput?: unknown;
}

// ---------------------------------------------------------------------------
// Events
// ---------------------------------------------------------------------------

/**
 * Events emitted during agent execution. Used for real-time progress
 * reporting via callbacks and WebSocket.
 *
 * v0.9.4+ 扩展：补齐 start/end 边界事件，让前端可以精确知道
 * 「这一段思考结束了」「这个工具执行了多久」，而不依赖下一个事件
 * 反推。新增事件类型是可选的——老的 emitter 不发，前端也能降级
 * 处理（依靠 delta 流）。
 */
type BaseAgentEvent =
  | { type: "start"; taskId: string; agentType: string }
  // 思考段生命周期（reasoning / thinking content）
  | { type: "thinking_start"; taskId: string; turn: number }
  | { type: "text_delta"; taskId: string; turn: number; delta: string }
  | { type: "thinking_delta"; taskId: string; turn: number; delta: string }
  | { type: "thinking_end"; taskId: string; turn: number; durationMs?: number }
  // 正文段生命周期（visible content）
  | { type: "content_start"; taskId: string; turn: number }
  | { type: "content_end"; taskId: string; turn: number; durationMs?: number }
  | { type: "content_reset"; taskId: string; turn: number; reason: string }
  | { type: "turn"; taskId: string; turn: number; content: string }
  | { type: "turn_start"; taskId: string; turn: number }
  | { type: "turn_end"; taskId: string; turn: number; durationMs?: number }
  | { type: "turn_usage"; taskId: string; turn: number; usage: { inputTokens: number; outputTokens: number; cachedTokens?: number; cacheCreationTokens?: number; cacheReadTokens?: number; estimatedCostUsd?: number } }
  // 工具调用全生命周期
  | { type: "tool_call"; taskId: string; turn: number; toolName: string; input: Record<string, unknown>; id?: string }
  | { type: "tool_call_start"; taskId: string; turn: number; callId: string; toolName: string }
  | { type: "tool_call_delta"; taskId: string; turn: number; callId: string; argsDelta: string }
  | { type: "tool_call_end"; taskId: string; turn: number; callId: string; argsFull?: unknown }
  | { type: "tool_exec_start"; taskId: string; turn: number; callId: string; toolName: string }
  | { type: "tool_exec_progress"; taskId: string; turn: number; callId: string; message: string; percent?: number }
  | { type: "tool_exec_end"; taskId: string; turn: number; callId: string; durationMs?: number; status: "completed" | "error" }
  | { type: "tool_result"; taskId: string; turn: number; toolName: string; result: unknown; id?: string; status?: string; isError?: boolean }
  | { type: "tool_result_start"; taskId: string; turn: number; callId: string; contentType?: string }
  | { type: "tool_result_delta"; taskId: string; turn: number; callId: string; text: string }
  | { type: "tool_result_end"; taskId: string; turn: number; callId: string; length?: number }
  // 推送内容（报告 / 卡片 / 文件）
  | AgentPushContentEvent
  | { type: "push_content_chunk"; taskId: string; turn: number; itemId: string; chunkIndex: number; chunkCount: number; chunk: string; totalSize?: number }
  | AgentTodoUpdateEvent
  // 中途消息队列
  | { type: "message_queued"; taskId: string; messageId: string; aheadOf: string }
  | { type: "message_accepted"; taskId: string; messageId: string; willStartTurnId?: string }
  | { type: "ask_user"; taskId: string; question: string; options?: AgentAskUserOption[]; toolCallId?: string; kind?: string; toolName?: string; questions?: AgentAskUserQuestion[]; commandSummary?: string; matchedRules?: string[]; fileGuardHits?: string[]; riskHint?: string; decision?: string; actions?: string[] }
  | { type: "ask_user_answered"; taskId: string; answer: string; toolCallId?: string }
  // 子 Agent 时间线（多 Agent 并行场景）
  // subagent_start: 开启一个子 Agent 上下文，后续同 parentTaskId + subAgentId 的事件都属于该子 Agent
  | { type: "subagent_start"; taskId: string; turn: number; subAgentId: string; subAgentType: string; parentTaskId: string; goal?: string }
  | { type: "subagent_end"; taskId: string; turn: number; subAgentId: string; status: "completed" | "failed" | "cancelled"; durationMs?: number; summary?: string }
  | { type: "progress"; taskId: string; progress: AgentProgressEntry }
  | { type: "complete"; taskId: string; output: string }
  | { type: "done"; taskId: string; status: string; output?: string; error?: string; code?: string }
  | { type: "error"; taskId: string; error: string; recoverable?: boolean; code?: string }
  | { type: "cancelled"; taskId: string }
  | { type: "compaction"; taskId: string; turn: number; method: string; tokensSaved: number }
  | { type: "advisory_limit_reached"; taskId: string; turn: number }
  | { type: "budget_state"; taskId: string; turn: number; previousState: string; newState: string; info: unknown }
  | WorkflowEvent;

/** AgentEvent carries the Java SSE id when the event comes from a remote engine. */
export type AgentEvent = BaseAgentEvent & { sseId?: string; taskId?: string };

export interface AgentPushContentEvent {
  type: "push_content";
  taskId?: string;
  turn?: number;
  push?: PushContentPayload;
  pushType?: string;
  title?: string;
  data?: string;
  dataLength?: number;
  format?: string;
  timestamp?: string;
  filePath?: string;
  fileName?: string;
  fileSize?: number;
  mimeType?: string;
  downloadUrl?: string;
  autoPushed?: boolean;
  [key: string]: unknown;
}

export interface AgentTodoUpdateEvent {
  type: "todo_update";
  taskId?: string;
  turn?: number;
  todo?: unknown;
  todos?: unknown;
  action?: string;
  [key: string]: unknown;
}

export type AgentAskUserOption = string | { label?: string; description?: string };

export interface AgentAskUserQuestion {
  title?: string;
  question: string;
  options?: AgentAskUserOption[];
}

/**
 * 推送内容载荷。对应 push_content / push_file 工具产生的结构化输出。
 * 大体量（>4KB）的内容改用 push_content_chunk 分片发送。
 */
export interface PushContentPayload {
  /** 子类型：报告 / 表格 / 代码 / 文件 / 图片 / wiki / 任务等 */
  pushType: "report" | "table" | "code" | "file" | "image" | "markdown" | "text" | "chart" | "audio" | "video" | "wiki" | "task" | string;
  /** 卡片唯一 ID（用于分片聚合）*/
  itemId: string;
  title?: string;
  summary?: string;
  /** 内容类型（影响渲染方式）*/
  contentType?: "markdown" | "json" | "text" | "url";
  /** 小体量内容直接内联（< 4KB）*/
  content?: string;
  /** 标记是否分片 */
  chunked?: boolean;
  metadata?: {
    fileName?: string;
    fileSize?: number;
    mimeType?: string;
    downloadUrl?: string;
    format?: string;
    [k: string]: unknown;
  };
  timestamp?: string;
}

/**
 * SSE 事件 ID 格式：`{turnId}-{seq}`，便于人类调试。
 * turnId 等价于 taskId（一次 agent run）；seq 是该 run 内的单调递增序号。
 */
export type SseEventId = string;

/**
 * 带元数据的 SSE 帧，由 EventStream 序列化输出。
 */
export interface SseFrame {
  id: SseEventId;
  event: string;
  data: unknown;
  ts: number;
}

// ---------------------------------------------------------------------------
// Result
// ---------------------------------------------------------------------------

/**
 * The result of a completed agent execution.
 */
export interface AgentResult {
  taskId: string;
  /** Final or pause status reported by the engine. */
  status?: AgentStatus;
  output: string;
  /** Engine error message when the final status is failed. */
  error?: string;
  /** Engine error code when the final status is failed. */
  code?: string;
  /** Question shown to the user when status is awaiting_answer. */
  question?: string;
  /** Preset answers for an awaiting_answer question. */
  options?: AgentAskUserOption[];
  questions?: AgentAskUserQuestion[];
  kind?: string;
  toolName?: string;
  toolCallId?: string;
  toolCallsCount: number;
  turnsUsed: number;
  usage: {
    inputTokens: number;
    outputTokens: number;
    /** Tokens served from prompt cache (Anthropic cache_read_input_tokens). */
    cachedTokens?: number;
    /** Explicit alias for cachedTokens — same value, kept for naming clarity. */
    cacheReadTokens?: number;
    /** Tokens written into the prompt cache (Anthropic cache_creation_input_tokens). */
    cacheCreationTokens?: number;
  };
  compactionEvents?: Array<{ turn: number; method: string; tokensSaved: number }>;
  /** Path to transcript file for sub-agent debugging (absolute path on disk) */
  transcriptPath?: string;
  /** Estimated total cost in USD for this run */
  estimatedCostUsd?: number;
  /** Summary from the agent's finish tool call — the agent's own concise summary of its work */
  finishSummary?: string;
  /** File paths written by the agent via write_file tool calls */
  filesWritten?: string[];
  /** Per-tool-call details for frontend display (tool call bars). */
  toolCalls?: ToolCallDetail[];
}

/**
 * A single tool call's execution details, surfaced in AgentResult for consumers
 * that need to display or log individual tool calls (e.g., frontend tool call bars).
 */
export interface ToolCallDetail {
  id: string;
  toolName: string;
  input: unknown;
  output?: string;
  status: string;
}

// ---------------------------------------------------------------------------
// Run options
// ---------------------------------------------------------------------------

/**
 * Options accepted by the remote-only AgentEngine contract.
 */
export interface AgentRunOptions {
  /** Pre-generated task ID (used for persistence/reconnect). If omitted, a random UUID is used. */
  taskId?: string;
  /** The task/prompt for the agent */
  input: string;
  /** Media attachment IDs to include with the request */
  mediaIds?: string[];
  /** Agent type to use (default: "general") */
  agentType?: string;
  /** Parent task ID for sub-agents */
  parentTaskId?: string;
  /** Session ID for context */
  sessionId?: string;
  /** Tenant ID derived from the server-side auth context. */
  tenantId?: string;
  /** Maximum turns override */
  maxTurns?: number;
  /** Abort signal for cancellation */
  signal?: AbortSignal;
  /** Event callback for real-time progress */
  onEvent?: (event: AgentEvent) => void;
  /** Analysis scope to constrain agent to specific knowledge bases or documents. */
  scope?: Record<string, unknown>;
  /** Java execution references; runtime configuration is assembled server-side. */
  teamId?: string;
  settingsRef?: string;
  sessionMemoryRef?: string;
  /** Resolved KB ID list for tool filtering (plan 4.1.1). */
  scopeKbIds?: string[];
}

/**
 * Internal options retained by the legacy TS agent runner. These fields are not
 * part of the remote AgentEngine wire contract.
 */
export interface AgentRunnerRunOptions extends AgentRunOptions {
  /** Additional context messages to prepend before the user input */
  contextMessages?: Array<{ role: "user" | "assistant"; content: string }>;
  /** Model role override */
  modelRole?: "main" | "summarizer" | "embedding" | "vlm";
  /** Optional system prompt override (used for skill execution). */
  systemPromptOverride?: string;
  /** Whether this run is a skill invocation (allows workflow_run and agent_todo access). */
  isSkillInvocation?: boolean;
  /** Enable continuous running mode (default: true). When true, uses while(true) loop. */
  continuous?: boolean;
  /** Knowledge base ID for auto-compounding results after task completion. */
  kbId?: string;
  /** Optional session memory text for sub-agent inheritance (plan 4.1.1). */
  sessionMemory?: string;
  /** Agent runtime settings: contextWindow, compactionBuffer, outputTokenBudget, etc. (plan 4.1.1). */
  settings?: Record<string, unknown>;
}

// ---------------------------------------------------------------------------
// Re-export provider types needed by the agent system
// ---------------------------------------------------------------------------

// These are imported from our provider module but also re-exported here
// for convenience of agent consumers.

export type { ToolCall } from "../../models/provider.js";
export type { ChatMessage, ChatResponse } from "../../models/provider.js";

// ---------------------------------------------------------------------------
// Compact Boundary
// ---------------------------------------------------------------------------

/**
 * Metadata stored in a compact boundary message.
 * Compact boundaries mark where context was compressed, allowing the
 * context loader to skip pre-boundary messages on subsequent requests.
 */
export interface CompactBoundaryMeta {
  type: "compact_boundary";
  method: "sm-compact" | "legacy-compact" | "hierarchical-compact" | "emergency-sm-compact" | "emergency-legacy-compact" | "proactive-sm-compact" | "proactive-legacy-compact" | "proactive-hierarchical-compact";
  preCompactTokens: number;
  turnNumber: number;
  timestamp: string;
}

/** SM-compact token budget configuration */
export interface SMCompactConfig {
  /** Minimum tokens of recent context to keep. Default: 10_000 */
  minTokens: number;
  /** Maximum tokens of recent context to keep. Default: 40_000 */
  maxTokens: number;
}

// ---------------------------------------------------------------------------
// Session Memory
// ---------------------------------------------------------------------------

/**
 * A structured memory note extracted from a conversation session.
 * Stored in the session_memory table and injected into the system prompt.
 */
export interface SessionMemoryNote {
  id: string;
  sessionId: string;
  content: string;
  tokenCount: number;
  lastTokenPosition: number;
  searchIndexJson?: string;
  createdAt: string;
  updatedAt: string;
}

// ---------------------------------------------------------------------------
// Agent Settings (configurable via frontend)
// ---------------------------------------------------------------------------

/**
 * Runtime-configurable agent parameters.
 * Stored in the settings table under the 'agent_settings' key.
 */
export interface AgentSettings {
  /** Maximum turns per agent task. -1 = unlimited (default). */
  maxTurns: number;
  /** Context window size in tokens. Default: 200000 */
  contextWindow: number;
  /** Compaction buffer in tokens. Default: 13000 */
  compactionBuffer: number;
  /** Token threshold to initialize session memory. Default: 10000 */
  sessionMemoryInitThreshold: number;
  /** Token increment between session memory updates. Default: 5000 */
  sessionMemoryUpdateInterval: number;
  /** Number of recent assistant turns to keep tool results for. Default: 10 */
  microcompactKeepTurns: number;
  /** Minimum hours between auto-dream runs. Default: 24 */
  autoDreamIntervalHours: number;
  /** Minimum sessions before auto-dream triggers. Default: 5 */
  autoDreamSessionThreshold: number;
  /** Maximum fraction of context window usable for loaded history. Default: 0.5 */
  contextLoadRatio: number;
  /** Maximum tokens per individual tool result in context. Default: 8000 */
  toolResultMaxTokens: number;
  /** Number of recent tool results to keep at full size. Default: 10 */
  toolResultKeepRecent: number;
  /** SM-compact minimum tokens of recent context to keep. Default: 10000 */
  smCompactMinTokens: number;
  /** SM-compact maximum tokens of recent context to keep. Default: 40000 */
  smCompactMaxTokens: number;
  /** Same-tool call count before stuck detection triggers. Default: 5 */
  stuckDetectionThreshold: number;
  /** Consecutive tool errors before error intervention triggers. Default: 3 */
  consecutiveErrorThreshold: number;
  /** Maximum turns for sub-agents (workflow_run / skill_invoke). Default: 200 */
  subAgentMaxTurns: number;
  /**
   * C3.4: Default maximum output tokens for agent responses.
   * Can be overridden per agent type via AgentDefinition.outputTokenBudget.
   * Analysis/report tasks benefit from 32768+, simple Q&A from 8192.
   * Default: 32768
   */
  outputTokenBudget: number;
  /** Reserved output tokens deducted from context window. Auto-detected from model registry. Default: 20000 */
  reservedOutputTokens?: number;
  /** Proactive compaction trigger lower ratio. Default: 0.70 */
  proactiveCompactLowerRatio?: number;
  /** Proactive compaction trigger upper ratio. Default: 0.85 */
  proactiveCompactUpperRatio?: number;

  // -- Feature flags (undefined = use flag default) --

  /** Enable concurrent tool execution. Default: true */
  concurrentToolExecution?: boolean;
  /** Enable prompt caching optimization. Default: true */
  promptCaching?: boolean;
  /** Enable cache editing (truncate old tool results for context management). Default: true */
  cacheEditing?: boolean;
  /** Enable streaming tool execution. Default: false (not yet fully integrated) */
  streamingToolExecution?: boolean;
  /** Enable hierarchical context compression. Default: true */
  hierarchicalCompression?: boolean;
  /** Enable long output continuation for truncated responses. Default: true */
  longOutputContinuation?: boolean;
  /** Knowledge base ID for cross-session project memory. Set at runtime from AgentRunnerRunOptions. */
  kbId?: string;

  // -- Post-compact file re-injection settings --

  /** Maximum number of files to re-inject after compaction. Default: 5 */
  postCompactMaxFiles?: number;
  /** Maximum tokens per re-injected file. Default: 5000 */
  postCompactMaxTokensPerFile?: number;
  /** Total token budget for re-injected files. Default: 25000 */
  postCompactTokenBudget?: number;

  // -- Post-compact skill re-injection settings --

  /** Maximum number of inline skills to re-inject after compaction. Default: 3 */
  postCompactMaxSkills?: number;
  /** Maximum tokens per re-injected skill. Default: 5000 */
  postCompactMaxTokensPerSkill?: number;
  /** Total token budget for re-injected skills. Default: 15000 */
  postCompactSkillTokenBudget?: number;
}

/** Read file state entry tracked during agent execution for post-compact re-injection. */
export interface ReadFileStateEntry {
  /** File content (may be truncated for large files) */
  content: string;
  /** Timestamp of last access */
  timestamp: number;
  /** Token estimate for content */
  tokenEstimate: number;
}

/** An invoked skill entry tracked during agent execution for post-compact re-injection. */
export interface InvokedSkillEntry {
  /** Skill name */
  name: string;
  /** Skill full prompt content */
  content: string;
  /** The user input that triggered the skill */
  input: string;
  /** Timestamp of invocation */
  timestamp: number;
  /** Estimated token count for content */
  tokenEstimate: number;
  /** Invocation mode */
  mode: "inline" | "fork" | "sub_agent";
}

export const DEFAULT_AGENT_SETTINGS: AgentSettings = {
  maxTurns: -1,
  contextWindow: 200_000,
  compactionBuffer: 13_000,
  sessionMemoryInitThreshold: 10_000,
  sessionMemoryUpdateInterval: 5_000,
  microcompactKeepTurns: 10,
  autoDreamIntervalHours: 24,
  autoDreamSessionThreshold: 5,
  contextLoadRatio: 0.5,
  toolResultMaxTokens: 8_000,
  toolResultKeepRecent: 10,
  smCompactMinTokens: 10_000,
  smCompactMaxTokens: 40_000,
  stuckDetectionThreshold: 5,
  consecutiveErrorThreshold: 3,
  subAgentMaxTurns: 200,
  outputTokenBudget: 32_768,
  reservedOutputTokens: 20_000,
  proactiveCompactLowerRatio: 0.70,
  proactiveCompactUpperRatio: 0.85,
};

// ---------------------------------------------------------------------------
// Context Collapse (Read-time semantic projection)
// ---------------------------------------------------------------------------

/**
 * Method used to create a collapse entry.
 * Mirrors CompactBoundaryMeta methods.
 */
export type CollapseMethod =
  | "micro-collapse"
  | "sm-collapse"
  | "legacy-collapse"
  | "hierarchical-collapse"
  | "emergency-collapse"
  | "truncation-fallback"
  | "proactive-collapse";

/**
 * A single collapse entry representing a range of original messages
 * that have been semantically projected to a summary.
 *
 * Invariants:
 * - Original messages in [startIndex, endIndex) are NEVER deleted from the messages array
 * - The summary replaces those messages ONLY in the projected array sent to the API
 * - collapseId is unique within a run
 * - Entries are non-overlapping (enforced by CollapseStore)
 */
export interface CollapseEntry {
  /** Unique identifier for this collapse entry */
  collapseId: string;
  /** Start index in the original messages array (inclusive) */
  startIndex: number;
  /** End index in the original messages array (exclusive) */
  endIndex: number;
  /** The method that created this collapse */
  method: CollapseMethod;
  /** Estimated tokens in the original messages before collapse */
  originalTokens: number;
  /** The replacement message(s) to inject in the projected array */
  replacementMessages: ChatMessage[];
  /** Estimated tokens in the replacement messages */
  replacementTokens: number;
  /** Whether this entry contains search tool calls (affects expansion priority) */
  hasSearchContent: boolean;
  /** Turn number when this collapse was created */
  turnNumber: number;
  /** Timestamp when this collapse was created */
  createdAt: string;
  /** Optional metadata for debugging */
  metadata?: {
    /** Number of messages collapsed */
    messageCount: number;
    /** Tool names present in the collapsed range */
    toolNames?: string[];
    /** Whether this was triggered by emergency compaction */
    isEmergency?: boolean;
  };
}

/**
 * Result from the projection engine.
 */
export interface ProjectionResult {
  /** The projected message array for API submission */
  projectedMessages: ChatMessage[];
  /** Number of collapse entries applied */
  collapsesApplied: number;
  /** Total tokens saved by all applied collapses */
  totalTokensSaved: number;
}

/**
 * Summary information returned by CompactionEngine for collapse creation.
 * Unlike CompactionResult, this does NOT include a restructured message array.
 */
export interface CollapseSummaryInfo {
  /** Start index in the messages array */
  startIndex: number;
  /** End index in the messages array (exclusive) */
  endIndex: number;
  /** Replacement messages (summary) */
  replacementMessages: ChatMessage[];
  /** Estimated tokens in the original range */
  originalTokens: number;
  /** Estimated tokens in the replacement messages */
  replacementTokens: number;
  /** The collapse method */
  method: CollapseMethod;
}

// ---------------------------------------------------------------------------
// Skill Test Scenario (S6.6)
// ---------------------------------------------------------------------------

/**
 * A test scenario for validating skill behavior.
 */
export interface SkillTestScenario {
  name: string;
  description: string;
  input: string;
  expectedToolCalls?: string[];
  expectedKeywords?: string[];
  forbiddenPatterns?: string[];
}
