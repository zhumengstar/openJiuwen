// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 编码规范：为单语句分支补充花括号；编码规范：为 switch 补充显式 default 分支；知识库上传上限支持前端配置

// =============================================================================
// DeepAnalyze - API Client
// =============================================================================

import type {
  SessionInfo,
  MessageInfo,
  AgentTaskInfo,
  AgentUsageResult,
  RunAgentResponse,
  RunCoordinatedResponse,
  ProviderConfig,
  ProviderDefaults,
  ProviderDefaultsSaveResult,
  ProviderDeleteResult,
  ProviderSaveResult,
  ProviderSettings,
  ProviderTestResult,
  ReportInfo,
  ReportDetail,
  TimelineEvent,
  GraphNode,
  GraphEdge,
  PluginInfo,
  PluginOperationResult,
  AgentSkillInfo,
  KnowledgeBase,
  DocumentInfo,
  WikiPage,
  AgentSettings,
  CronJob,
  CreateCronJobRequest,
  UpdateCronJobRequest,
  CronValidateResult,
// ChannelInfo, // [Removed] channels disabled
// ChannelId, // [Removed] channels disabled
// ChannelTestResult, // [Removed] channels disabled
// ChannelsConfig, // [Removed] channels disabled
// ChannelStatus, // [Removed] channels disabled
  AnalysisScope,
  MinerUConfig,
  MCPServerConfig,
  MCPServerStatus,
  PushedContentGroup,
  AskOption,
  AgentSkillPackageDeleteResult,
  AgentSkillPackageTree,
  AgentSkillPackageUploadResult,
  PackageFileContent,
} from "../types/index.js";
import { DEFAULT_UPLOAD_LIMIT_MB, getUploadLimitMB } from "../utils/upload-limit";

const BASE_URL = "";

function isNativeResourcePath(path: string): boolean {
  const segment = "[^/]+";
  const document = `/api/knowledge/kbs/${segment}/documents/${segment}`;
  const allowed = [
    new RegExp(`^${document}/(?:original|thumbnail|download)$`),
    new RegExp(`^${document}/frames/(?:0|[1-9]\\d*)$`),
    new RegExp(`^/api/files/${segment}/documents/${segment}/original$`),
    new RegExp(`^/api/sessions/${segment}/media/${segment}$`),
    new RegExp(`^/api/sessions/${segment}/output/${segment}$`),
    new RegExp(`^/api/reports/reports/${segment}/export$`),
  ];
  if (!allowed.some(pattern => pattern.test(path))) { return false; }
  return path.split("/").slice(1).every(part => {
    let decoded = part;
    let decodedOnce = false;
    while (true) {
      if (decoded === "." || decoded === ".." || /[\\/\x00-\x1f\x7f]/.test(decoded)) { return false; }
      let next: string;
      try { next = decodeURIComponent(decoded); }
      catch { return decodedOnce; }
      if (next === decoded) { return true; }
      decoded = next;
      decodedOnce = true;
    }
  });
}

// Build headers with Authorization injected from localStorage for local/hub auth mode.
// Use this for raw fetch() calls that bypass the `request()` helper (SSE streams,
// multipart uploads, etc.) — otherwise the backend rejects with 401 "missing bearer token".
export function authHeaders(extra?: Record<string, string>): Record<string, string> {
  const headers: Record<string, string> = { ...(extra || {}) };
  const token = localStorage.getItem("da_access_token");
  if (token) {
    headers["Authorization"] = `Bearer ${token}`;
  }
  return headers;
}

async function request<T>(path: string, options?: RequestInit): Promise<T> {
  const headers: Record<string, string> = {
    ...(options?.headers as Record<string, string>),
  };
  if (options?.body) {
    headers["Content-Type"] = "application/json";
  }
  // Inject auth token for local/hub mode
  const token = localStorage.getItem("da_access_token");
  if (token) {
    headers["Authorization"] = `Bearer ${token}`;
  }
  const r = await fetch(`${BASE_URL}${path}`, {
    ...options,
    headers,
  });
  if (r.status === 204) { return undefined as T; }
  if (!r.ok) {
    const text = await r.text().catch(() => "");
    throw new Error(`API error: ${r.status} ${text}`.trim());
  }
  return r.json();
}

// =============================================================================
// SSE Stream Parsing (v0.9.4+ unified parser)
// =============================================================================
// 统一解析 run-stream 和 reconnect 两个 SSE 流。修复多行 data 拼接 bug，
// 支持事件 id 字段（用于 Last-Event-ID 重连），并补齐 v0.9.4 新增事件类型。
// =============================================================================

/** SSE 流回调集合（run-stream 和 reconnect 共享） */
export interface AgentStreamCallbacks {
  onStart?: (taskId: string, agentType: string) => void;
  onRunQueued?: (data: import("../types/index.js").RunQueueState, taskId: string) => void;
  onContent?: (content: string, accumulated: string, taskId: string) => void;
  onContentDelta?: (delta: string, taskId: string, turn: number) => void;
  onContentReset?: (taskId: string, turn: number, reason: string) => void;
  onThinkingDelta?: (delta: string, taskId: string) => void;
  onToolCall?: (tc: { id: string; toolName: string; input: Record<string, unknown>; status: string }, taskId: string) => void;
  onToolResult?: (
    data: { id: string; toolName: string; output: string; status?: string },
    taskId: string,
  ) => void;
  onProgress?: (progress: { turn: number; type: string; content: string }, taskId: string) => void;
  onComplete?: (data: { taskId: string; output: string; toolCalls: unknown[] }) => void;
  onError?: (data: { taskId: string; error: string }) => void;
  onDone?: (data: { taskId: string; status: string; output?: string; error?: string; code?: string; turnsUsed?: number }) => void;
  onAdvisoryLimit?: (data: { taskId: string; turn: number }) => void;
  onCompaction?: (data: { taskId: string; turn: number; method: string; tokensSaved: number }) => void;
  onPushContent?: (data: { type: string; title: string; data?: string; format?: string; timestamp?: string; fileName?: string; fileSize?: number; mimeType?: string; downloadUrl?: string }, taskId: string) => void;
  onTodoUpdate?: (data: Record<string, unknown>, taskId: string) => void;
  onWorkflowComplete?: (data: { status: string; goal: string; totalAgents: number; results: unknown }, taskId: string) => void;
  onWorkflowEvent?: (event: Record<string, unknown>, taskId: string) => void;
  onAskUser?: (data: {
    question: string;
    options: AskOption[];
    taskId: string;
    toolCallId?: string;
    kind?: string;
    toolName?: string;
    questions?: import("../types/index.js").AskUserQuestionItem[];
    commandSummary?: string;
    matchedRules?: string[];
    fileGuardHits?: string[];
    riskHint?: string;
    decision?: string;
    actions?: string[];
  }) => void;
  onAskUserAnswered?: (data: { taskId: string; answer: string; toolCallId?: string }) => void;
  onTurnUsage?: (
    usage: import("../types/index.js").ChatTurnUsage,
    taskId: string,
    turn: number,
  ) => void;
  onReconnectDone?: () => void | Promise<void>;
  onBusyRetry?: (attempt: number, nextDelayMs: number) => void;
  // v0.9.4 新增：思考/正文段落边界
  onThinkingStart?: (taskId: string, turn: number) => void;
  onThinkingEnd?: (taskId: string, turn: number, durationMs?: number) => void;
  onContentStart?: (taskId: string, turn: number) => void;
  onContentEnd?: (taskId: string, turn: number, durationMs?: number) => void;
  // v0.9.4 新增：推送内容分片
  onPushContentChunk?: (data: { itemId: string; chunkIndex: number; chunkCount: number; chunk: string; totalSize?: number }, taskId: string) => void;
  // v0.9.4 新增：中途消息队列
  onMessageQueued?: (data: { messageId: string; aheadOf: string }, taskId: string) => void;
  onMessageAccepted?: (data: { messageId: string; willStartTurnId?: string }, taskId: string) => void;
  // v0.9.4 新增：子 Agent 时间线
  onSubagentStart?: (data: { subAgentId: string; subAgentType: string; parentTaskId: string; goal?: string }, taskId: string) => void;
  onSubagentEnd?: (data: { subAgentId: string; status: string; durationMs?: number; summary?: string }, taskId: string) => void;
  /** 任意事件都会触发，用于状态机式消费方；返回 false 阻止默认 dispatch（高级用法） */
  onRawEvent?: (event: string, data: unknown, eventId: string, taskId: string) => void;
}

function isConversationBusyError(status: number, text: string): boolean {
  const normalized = text.toLowerCase();
  return status === 409 && (normalized.includes("conversation_busy") ||
    normalized.includes("conversation busy") || normalized.includes("会话忙"));
}

function delay(ms: number): Promise<void> {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

/** 每个 taskId 单独保存 Last-Event-ID，重连时用于增量重放 */
const lastEventIdMap = new Map<string, string>();
const firstEventIdMap = new Map<string, string>();
export function getLastEventId(taskId: string): string | null {
  return lastEventIdMap.get(taskId) ?? null;
}
export function setLastEventId(taskId: string, id: string): void {
  lastEventIdMap.set(taskId, id);
}
function getFirstEventId(taskId: string): string | null {
  return firstEventIdMap.get(taskId) ?? null;
}
function setFirstEventId(taskId: string, id: string): void {
  if (!firstEventIdMap.has(taskId)) {
    firstEventIdMap.set(taskId, id);
  }
}

/**
 * 统一 SSE 解析：读取 ReadableStream，按 SSE 规范分帧，dispatch 到 callbacks。
 *
 * 关键修复：
 * 1. `data:` 多行拼接 —— 旧代码 `currentData = line.slice(6)` 赋值，多行 data 时
 *    后行覆盖前行。改为追加，并用 \n 连接（SSE 规范要求）。
 * 2. 解析 `id:` 字段，保存到 lastEventIdMap 用于 Last-Event-ID 重连。
 * 3. `: keepalive` 注释行直接跳过（不算事件）。
 *
 * @param body       fetch Response.body（ReadableStream）
 * @param callbacks  事件回调
 * @param taskIdHint 重连场景下的预知 taskId（run-stream 从 start 事件获取）
 */
export async function parseAgentStream(
  body: ReadableStream<Uint8Array>,
  callbacks: AgentStreamCallbacks | undefined,
  taskIdHint: string,
): Promise<void> {
  const reader = body.getReader();
  const decoder = new TextDecoder();
  let buffer = "";

  let currentEvent = "";
  let currentDataLines: string[] = [];
  let currentEventId = "";
  let currentTaskId = taskIdHint;

  const dispatch = () => {
    if (!currentEvent) { return; }
    // SSE 规范：多行 data 用 \n 连接
    const dataStr = currentDataLines.join("\n");
    if (!dataStr) { return; }

    let data: unknown;
    try {
      data = JSON.parse(dataStr);
    } catch {
      // 解析失败：忽略单个事件，不让流崩溃
      currentEvent = "";
      currentDataLines = [];
      currentEventId = "";
      return;
    }

    const d = data as Record<string, unknown>;
    // 更新 taskId（如果事件携带）
    const eventTaskId = typeof d.taskId === "string" ? d.taskId : currentTaskId;
    if (eventTaskId && eventTaskId !== currentTaskId) {
      currentTaskId = eventTaskId;
    }
    // 保存 Last-Event-ID（用于断线重连）
    if (currentEventId && currentTaskId) {
      setFirstEventId(currentTaskId, currentEventId);
      setLastEventId(currentTaskId, currentEventId);
    }
    // 原始事件 hook（状态机式消费方）
    callbacks?.onRawEvent?.(currentEvent, data, currentEventId, currentTaskId);

    switch (currentEvent) {
      case "start":
        callbacks?.onStart?.(d.taskId as string, d.agentType as string);
        break;
      case "run_queued":
        callbacks?.onRunQueued?.(d as never, currentTaskId);
        break;
      case "content_delta":
        callbacks?.onContentDelta?.(d.delta as string, d.taskId as string, d.turn as number);
        break;
      case "content_reset":
        callbacks?.onContentReset?.(d.taskId as string, d.turn as number, d.reason as string);
        break;
      case "thinking_delta":
        callbacks?.onThinkingDelta?.(d.delta as string, d.taskId as string);
        break;
      case "content":
        callbacks?.onContent?.(d.content as string, d.accumulated as string, currentTaskId);
        break;
      // v0.9.4 新增：段落边界事件
      case "thinking_start":
        callbacks?.onThinkingStart?.(d.taskId as string, d.turn as number);
        break;
      case "thinking_end":
        callbacks?.onThinkingEnd?.(d.taskId as string, d.turn as number, d.durationMs as number | undefined);
        break;
      case "content_start":
        callbacks?.onContentStart?.(d.taskId as string, d.turn as number);
        break;
      case "content_end":
        callbacks?.onContentEnd?.(d.taskId as string, d.turn as number, d.durationMs as number | undefined);
        break;
      case "tool_call":
        callbacks?.onToolCall?.(d as never, currentTaskId);
        break;
      case "tool_result":
        callbacks?.onToolResult?.(d as never, currentTaskId);
        break;
      case "progress":
        callbacks?.onProgress?.(d as never, currentTaskId);
        break;
      case "complete":
        callbacks?.onComplete?.(d as never);
        break;
      case "error":
        callbacks?.onError?.(d as never);
        break;
      case "done":
        callbacks?.onDone?.(d as never);
        break;
      case "advisory_limit_reached":
        callbacks?.onAdvisoryLimit?.(d as never);
        break;
      case "compaction":
        callbacks?.onCompaction?.(d as never);
        break;
      case "turn_usage":
        callbacks?.onTurnUsage?.(d.usage as never, d.taskId as string, d.turn as number);
        break;
      case "push_content":
        callbacks?.onPushContent?.(d as never, currentTaskId);
        break;
      case "push_content_chunk":
        callbacks?.onPushContentChunk?.(d as never, currentTaskId);
        break;
      case "todo_update":
        callbacks?.onTodoUpdate?.(d as never, currentTaskId);
        break;
      case "workflow_complete":
        callbacks?.onWorkflowComplete?.(d as never, currentTaskId);
        break;
      case "workflow_event":
        callbacks?.onWorkflowEvent?.(d as never, currentTaskId);
        break;
      case "ask_user":
        callbacks?.onAskUser?.(d as never);
        break;
      case "ask_user_answered":
        callbacks?.onAskUserAnswered?.(d as never);
        break;
      case "message_queued":
        callbacks?.onMessageQueued?.({ messageId: d.messageId as string, aheadOf: d.aheadOf as string }, currentTaskId);
        break;
      case "message_accepted":
        callbacks?.onMessageAccepted?.({ messageId: d.messageId as string, willStartTurnId: d.willStartTurnId as string | undefined }, currentTaskId);
        break;
      case "subagent_start":
        callbacks?.onSubagentStart?.({
          subAgentId: d.subAgentId as string,
          subAgentType: d.subAgentType as string,
          parentTaskId: d.parentTaskId as string,
          goal: d.goal as string | undefined,
        }, currentTaskId);
        break;
      case "subagent_end":
        callbacks?.onSubagentEnd?.({
          subAgentId: d.subAgentId as string,
          status: d.status as string,
          durationMs: d.durationMs as number | undefined,
          summary: d.summary as string | undefined,
        }, currentTaskId);
        break;
      case "reconnect_done":
        // 已由上层 reconnectAgentStream 处理
        break;
    default: break;
    }

    currentEvent = "";
    currentDataLines = [];
    currentEventId = "";
  };

  while (true) {
    const { done, value } = await reader.read();
    if (done) { break; }

    buffer += decoder.decode(value, { stream: true });

    const lines = buffer.split("\n");
    buffer = lines.pop() || "";

    for (const rawLine of lines) {
      const line = rawLine.replace(/\r$/, "");

      // 空行 = 事件结束
      if (line === "") {
        dispatch();
        continue;
      }

      // SSE 注释（`: keepalive` 等）—— 直接跳过
      if (line.startsWith(":")) { continue; }

      if (line.startsWith("event: ")) {
        currentEvent = line.slice(7).trim();
      } else if (line.startsWith("data: ")) {
        // 关键修复：追加而非赋值，正确处理多行 data
        currentDataLines.push(line.slice(6));
      } else if (line.startsWith("data:")) {
        // SSE 规范允许 "data:" 无空格前缀
        currentDataLines.push(line.slice(5));
      } else if (line.startsWith("id:")) {
        currentEventId = line.slice(3).trim();
      }
      // 其他字段（retry:、自定义）忽略
    }
  }
  // 流结束：dispatch 最后一个未决事件（防御性）
  if (currentEvent) { dispatch(); }
}

// =============================================================================
// Module management types (Unified Module Deployment)
// =============================================================================

export interface ModuleState {
  moduleId: string;
  status: 'not_installed' | 'installing' | 'installed' | 'running' | 'error' | 'disabled';
  mode: 'local' | 'remote' | 'disabled';
  weightsPath?: string | null;
  weightsSizeMb?: number | null;
  gpuRequired: boolean;
  processType: 'subprocess' | 'docker';
  remoteEndpoint?: string | null;
  remoteApiKey?: string | null;
  remoteProtocol?: string | null;
  lastError?: string | null;
  installedAt?: string | null;
  startedAt?: string | null;
  configVersion: number;
}

export interface GpuInfo {
  tier: 'none' | 'low' | 'high';
  hasNvidia: boolean;
  vramMB: number;
  deviceName?: string;
  cudaVersion?: string;
}

// =============================================================================
// API Methods
// =============================================================================

export const api = {
  // --- Sessions ---
  listSessions: () => request<SessionInfo[]>("/api/sessions"),
  createSession: (title?: string) =>
    request<SessionInfo>("/api/sessions", {
      method: "POST",
      body: JSON.stringify({ title }),
    }),
  getSession: (id: string) => request<SessionInfo>(`/api/sessions/${id}`),
  deleteSession: (id: string) =>
    request<void>(`/api/sessions/${id}`, { method: "DELETE" }),
  updateSessionScope: (id: string, kbScope: Record<string, unknown>) =>
    request<void>(`/api/sessions/${id}/scope`, {
      method: "PATCH",
      body: JSON.stringify({ kbScope }),
    }),
  renameSession: (id: string, title: string) =>
    request<void>(`/api/sessions/${id}/title`, {
      method: "PATCH",
      body: JSON.stringify({ title }),
    }),
  getSessionTranscript: (id: string) =>
    request<import("../types/index.js").SessionTranscript>(`/api/sessions/${id}/transcript`),
  getTaskTranscript: (sessionId: string, taskId: string) =>
    request<import("../types/index.js").TranscriptEntry[]>(`/api/sessions/${sessionId}/transcript/${taskId}`),

  // --- Chat ---
  sendMessage: (sessionId: string, content: string) =>
    request<{ messageId: string; status: string }>("/api/chat/send", {
      method: "POST",
      body: JSON.stringify({ sessionId, content }),
    }),
  getMessages: (sessionId: string) =>
    request<MessageInfo[]>(`/api/sessions/${sessionId}/messages`),
  /** v0.9.4+: 持久化时间线 events[] 到 message metadata，让刷新后仍能展示完整 TAOR 循环 */
  saveMessageEvents: (
    sessionId: string,
    taskId: string,
    events: unknown[],
    cursors?: { firstEventId?: string | null; lastEventId?: string | null },
  ) =>
    request<{ ok: boolean; messageId: string; eventsCount: number }>("/api/chat/messages/events", {
      method: "POST",
      body: JSON.stringify({
        sessionId,
        taskId,
        events,
        firstEventId: cursors?.firstEventId ?? getFirstEventId(taskId) ?? undefined,
        lastEventId: cursors?.lastEventId ?? getLastEventId(taskId) ?? undefined,
      }),
    }),

  listSessionWorkflows: (sessionId: string) =>
    request<{ sessionId: string; workflows: Array<{ workflowId: string; sessionId?: string; parentTaskId?: string; goal: string; teamName?: string; mode?: string; agentCount?: number; status: string; startTime: number; endTime?: number; durationMs: number; error?: string }> }>(
      `/api/sessions/${sessionId}/workflows`,
    ),

  // --- Agent ---
  runAgent: (sessionId: string, input: string, agentType?: string) =>
    request<RunAgentResponse>("/api/agents/run", {
      method: "POST",
      body: JSON.stringify({ sessionId, input, agentType }),
    }),
  runAgentStream: (
    sessionId: string,
    input: string,
    agentType?: string,
    callbacks?: AgentStreamCallbacks,
    scope?: AnalysisScope,
    mediaIds?: string[],
  ) => {
    const controller = new AbortController();
    const startStream = async (attempt: number): Promise<void> => {
      const resp = await fetch(`${BASE_URL}/api/agents/run-stream`, {
        method: "POST",
        headers: authHeaders({ "Content-Type": "application/json" }),
        body: JSON.stringify({ sessionId, input, agentType, scope, mediaIds }),
        signal: controller.signal,
      });
      if (!resp.ok) {
        const text = await resp.text().catch(() => "");
        if (isConversationBusyError(resp.status, text) && attempt < 3) {
          const nextDelayMs = 1000 * 2 ** attempt;
          callbacks?.onBusyRetry?.(attempt + 1, nextDelayMs);
          await delay(nextDelayMs);
          return startStream(attempt + 1);
        }
        throw new Error(`API error: ${resp.status} ${text}`);
      }
      if (!resp.body) { throw new Error("No response body for stream"); }

      await parseAgentStream(resp.body, callbacks, "");
    };

    const fetchPromise = startStream(0);

    return { abort: () => controller.abort(), promise: fetchPromise };
  },
  runCoordinated: (sessionId: string, input: string) =>
    request<RunCoordinatedResponse>("/api/agents/run-coordinated", {
      method: "POST",
      body: JSON.stringify({ sessionId, input }),
    }),
  reconnectAgentStream: (
    taskId: string,
    callbacks?: AgentStreamCallbacks,
    options?: { fullReplay?: boolean; lastEventId?: string | null },
  ) => {
    const controller = new AbortController();
    // Page refresh needs a full replay to rebuild the timeline. In-memory
    // Last-Event-ID is therefore deliberately discarded for that mode.
    const lastEventId = options?.lastEventId !== undefined
      ? options.lastEventId
      : options?.fullReplay ? null : getLastEventId(taskId);
    const headers: Record<string, string> = {};
    if (lastEventId) { headers["Last-Event-ID"] = lastEventId; }
    const fetchPromise = fetch(`${BASE_URL}/api/agents/stream/${taskId}`, {
      method: "GET",
      headers: authHeaders(headers),
      signal: controller.signal,
    }).then(async (resp) => {
      if (!resp.ok) {
        const text = await resp.text().catch(() => "");
        throw new Error(`Reconnect failed: ${resp.status} ${text}`);
      }
      if (!resp.body) { throw new Error("No response body for reconnect stream"); }

      await parseAgentStream(resp.body, callbacks, taskId);
      await callbacks?.onReconnectDone?.();
    });

    return { abort: () => controller.abort(), promise: fetchPromise };
  },
  getAgentTasks: (sessionId: string) =>
    request<AgentTaskInfo[]>(`/api/agents/tasks/${sessionId}`),
  getAgentTask: (taskId: string) =>
    request<AgentTaskInfo>(`/api/agents/task/${taskId}`),
  getAgentUsage: (sessionId: string, taskId?: string) =>
    request<AgentUsageResult>(
      `/api/agents/usage/${encodeURIComponent(sessionId)}${taskId ? `?taskId=${encodeURIComponent(taskId)}` : ""}`,
    ),
  cancelAgentTask: (taskId: string) =>
    request<{ taskId: string; status: string }>(`/api/agents/cancel/${taskId}`, {
      method: "POST",
    }),
  injectMessage: (taskId: string, message: string) =>
    request<{ taskId: string; status: string; queueLength: number }>(`/api/agents/inject/${taskId}`, {
      method: "POST",
      body: JSON.stringify({ message }),
    }),
  resumeAgentTask: (taskId: string, answer: string, idempotencyKey: string, toolCallId?: string) =>
    request<{ taskId: string; status: "resumed"; duplicate: boolean; streamUrl: string }>(
      `/api/agents/resume/${taskId}`,
      {
        method: "POST",
        headers: { "Idempotency-Key": idempotencyKey },
        body: JSON.stringify({ answer, ...(toolCallId ? { toolCallId } : {}) }),
      },
    ),
  answerAskUser: (taskId: string, answer: string, toolCallId?: string) =>
    request<{ taskId: string; status: string }>(`/api/agents/message/${taskId}`, {
      method: "POST",
      body: JSON.stringify({ answer, ...(toolCallId ? { toolCallId } : {}) }),
    }),

  // --- Knowledge Base ---
  listKnowledgeBases: () =>
    request<{ knowledgeBases: KnowledgeBase[] }>("/api/knowledge/kbs").then(
      (res) => Array.isArray(res.knowledgeBases) ? res.knowledgeBases : [],
    ),
  createKnowledgeBase: (name: string, description?: string) =>
    request<KnowledgeBase>("/api/knowledge/kbs", {
      method: "POST",
      body: JSON.stringify({ name, description }),
    }),
  deleteKnowledgeBase: (id: string) =>
    request<void>(`/api/knowledge/kbs/${id}`, { method: "DELETE" }),
  updateKnowledgeBase: (id: string, data: { name?: string; description?: string }) =>
    request<KnowledgeBase>(`/api/knowledge/kbs/${id}`, {
      method: "PUT",
      body: JSON.stringify(data),
    }),

  triggerProcessing: (kbId: string) =>
    request<{ enqueued: number }>(`/api/knowledge/kbs/${kbId}/trigger-processing`, { method: "POST" }),

  startPreprocessing: (kbId: string) =>
    request<{ message: string; sessionId: string; kbId: string }>(
      `/api/knowledge/kbs/${kbId}/preprocess`,
      { method: "POST" },
    ),

  getPreprocessStatus: (kbId: string) =>
    request<{ running: boolean; sessionId?: string; startedAt?: string; lastPreprocessedAt?: string }>(
      `/api/knowledge/kbs/${kbId}/preprocess/status`,
    ),

  cancelPreprocessing: (kbId: string) =>
    request<{ cancelled: boolean; message: string }>(
      `/api/knowledge/kbs/${kbId}/preprocess/cancel`,
      { method: "POST" },
    ),

  // --- Documents ---
  listDocuments: (kbId: string) =>
    request<{ documents: any[] }>(`/api/knowledge/kbs/${kbId}/documents`).then(
      (res) => (Array.isArray(res.documents) ? res.documents : []).map((d: any): DocumentInfo => ({
        id: d.id,
        kbId: d.kb_id ?? d.kbId,
        filename: d.filename,
        folderPath: d.folder_path ?? d.folderPath ?? "",
        fileType: d.file_type ?? d.fileType,
        fileSize: d.file_size ?? d.fileSize,
        status: d.status,
        createdAt: d.created_at ?? d.createdAt,
        l1Preview: d.l1Preview ?? null,
      })),
    ),
  uploadDocument: (kbId: string, file: File) => {
    const formData = new FormData();
    formData.append("file", file);
    return fetch(`${BASE_URL}/api/knowledge/kbs/${kbId}/upload`, {
      method: "POST",
      headers: authHeaders(),
      body: formData,
    }).then((r) => {
      if (!r.ok) { throw new Error(`Upload failed: ${r.status}`); }
      return r.json() as Promise<{ documentId: string; status: string }>;
    });
  },
  deleteDocument: (kbId: string, docId: string) =>
    request<void>(`/api/knowledge/kbs/${kbId}/documents/${docId}`, {
      method: "DELETE",
    }),
  deleteFolder: (kbId: string, folderPath: string) =>
    request<{
      kbId: string;
      folderPath: string;
      deleted: number;
      failed: number;
      results: Array<{ id: string; filename: string; success: boolean; error?: string }>;
    }>(`/api/knowledge/kbs/${kbId}/folder?path=${encodeURIComponent(folderPath)}`, {
      method: "DELETE",
    }),

  // --- Media file serving ---
  // These URLs are used in <img src>/<video src> tags which cannot set
  // Authorization headers. We append ?token=xxx so the backend auth
  // middleware can authenticate via query param fallback.

  /** Get the URL for a document's original file (supports Range requests for audio/video). */
  getOriginalFileUrl(kbId: string, docId: string): string {
    return api.authedUrl(`/api/knowledge/kbs/${encodeURIComponent(kbId)}/documents/${encodeURIComponent(docId)}/original`);
  },

  /** Get the URL for a document's image thumbnail. */
  getThumbnailUrl(kbId: string, docId: string): string {
    return api.authedUrl(`/api/knowledge/kbs/${encodeURIComponent(kbId)}/documents/${encodeURIComponent(docId)}/thumbnail`);
  },

  /** Get the URL for a video document's frame thumbnail by index. */
  getFrameUrl(kbId: string, docId: string, index: number): string {
    return api.authedUrl(`/api/knowledge/kbs/${encodeURIComponent(kbId)}/documents/${encodeURIComponent(docId)}/frames/${index}`);
  },

  /** Authenticate only same-origin native resource URLs; never third-party URLs. */
  authedUrl(url: string): string {
    const token = localStorage.getItem("da_access_token") ?? "";
    if (!token) { return url; }
    if (url !== url.trim() || url.startsWith("//") || url.includes("\\")) { return url; }
    const rawPath = url.split(/[?#]/)[0];
    if (/(?:^|\/)(?:\.|%2e){1,2}(?:\/|$)/i.test(rawPath)) { return url; }
    try {
      const parsed = new URL(url, window.location.href);
      if (!/^https?:$/.test(parsed.protocol) || parsed.origin !== window.location.origin
        || parsed.username || parsed.password || !isNativeResourcePath(parsed.pathname)) { return url; }
      parsed.searchParams.set("token", token);
      return url.startsWith("/") ? `${parsed.pathname}${parsed.search}${parsed.hash}` : parsed.href;
    } catch { return url; }
  },

  /** Reprocess a document with a specific processor channel */
  reprocessDocument: (kbId: string, docId: string, processor?: string) =>
    request<{ documentId: string; status: string; message: string }>(
      `/api/knowledge/kbs/${kbId}/process/${docId}?force=true`,
      {
        method: "POST",
        body: JSON.stringify({ processor }),
      },
    ),

  /** Get media metadata for a document (audio/video/image) */
  getMediaMetadata: (kbId: string, docId: string) =>
    request<{
      type: "image" | "audio" | "video" | null;
      image?: { width: number; height: number; description?: string; exif?: Record<string, string> };
      audio?: { duration: number; speakers: string[]; turns: Array<{ speaker: string; text: string; start?: number; end?: number }> };
      video?: { duration: number; scenes: Array<{ start: number; end: number; description?: string }>; transcript: { speakers: string[]; turns: Array<{ speaker: string; text: string; start?: number; end?: number }> }; frameCount: number };
    }>(`/api/knowledge/kbs/${kbId}/documents/${docId}/media-metadata`),

  // --- Wiki ---
  searchWiki: (kbId: string, query: string, mode?: string, topK?: number) => {
    const params = new URLSearchParams();
    params.set("query", query);
    if (mode) { params.set("mode", mode); }
    if (topK) { params.set("topK", String(topK)); }
    return request<{
      results: Array<{
        docId: string;
        level: string;
        title?: string;
        content: string;
        score: number;
        metadata: Record<string, unknown>;
      }>;
      totalFound: number;
    }>(`/api/knowledge/${kbId}/search?${params}`);
  },
  browseWiki: (kbId: string, path: string) =>
    request<WikiPage>(`/api/knowledge/${kbId}/wiki/${encodeURIComponent(path)}`),
  regenerateAbstract: (kbId: string, docId: string) =>
    request<{ documentId: string; status: string; message?: string }>(
      `/api/knowledge/kbs/${kbId}/documents/${docId}/regenerate-abstract`,
      { method: "POST" },
    ),
  expandWiki: (kbId: string, docId: string, level: string, format?: string, section?: string) =>
    request<{ content: string; level: string; expandable: boolean; source?: string }>(
      `/api/knowledge/${kbId}/expand`,
      {
        method: "POST",
        body: JSON.stringify({ docId, level, format, section }),
      },
    ),

  // --- Entities ---
  getEntities: (kbId: string) =>
    request<Array<{ name: string; type: string; mentions: number; docCount: number }>>(
      `/api/knowledge/kbs/${kbId}/entities`,
    ),

  // --- Reports ---
  listAllReports: (limit?: number, offset?: number) =>
    request<{ reports: ReportInfo[]; pagination: { limit: number; offset: number; count: number } }>(
      `/api/reports/reports?limit=${limit ?? 50}&offset=${offset ?? 0}`,
    ),
  listReports: (kbId: string) =>
    request<{ kbId: string; reports: ReportInfo[] }>(
      `/api/reports/reports/kb/${kbId}`,
    ),
  getReport: (reportId: string) =>
    request<ReportDetail>(`/api/reports/report/${reportId}`),
  getPushedByKb: (kbId?: string) =>
    request<{ groups: PushedContentGroup[] }>(
      `/api/reports/pushed-by-kb${kbId ? `?kbId=${encodeURIComponent(kbId)}` : ""}`,
    ),
  getTimeline: (kbId: string, query?: string, maxEvents?: number) => {
    const params = new URLSearchParams();
    if (query) { params.set("query", query); }
    if (maxEvents) { params.set("maxEvents", String(maxEvents)); }
    const qs = params.toString();
    return request<{ events: TimelineEvent[]; totalCount: number }>(
      `/api/reports/timeline/${kbId}${qs ? `?${qs}` : ""}`,
    );
  },
  getGraph: (kbId: string, query?: string, maxNodes?: number) => {
    const params = new URLSearchParams();
    if (query) { params.set("query", query); }
    if (maxNodes) { params.set("maxNodes", String(maxNodes)); }
    const qs = params.toString();
    return request<{
      nodes: GraphNode[];
      edges: GraphEdge[];
      stats: { nodeCount: number; edgeCount: number };
    }>(`/api/reports/graph/${kbId}${qs ? `?${qs}` : ""}`);
  },

  // --- Plugins ---
  listPlugins: () =>
    request<{ plugins: PluginInfo[] }>("/api/plugins/plugins").then(
      (res) => Array.isArray(res.plugins) ? res.plugins : [],
    ),
  getPlugin: (id: string) =>
    request<PluginInfo>(`/api/plugins/plugins/${id}`),
  discoverPlugins: (searchPaths?: string[]) =>
    request<{ plugins: Array<{ id: string; name: string; version: string }> }>(
      "/api/plugins/plugins/discover",
      {
        method: "POST",
        body: JSON.stringify(searchPaths?.length ? { searchPaths } : {}),
      },
    ).then((res) => Array.isArray(res.plugins) ? res.plugins : []),
  uploadPlugin: async (file: File) => {
    const form = new FormData();
    form.append("file", file);
    const response = await fetch("/api/plugins/plugins/upload", {
      method: "POST",
      headers: authHeaders(),
      body: form,
    });
    if (!response.ok) {
      const text = await response.text().catch(() => "");
      let message = `API error: ${response.status} ${text}`;
      try {
        const body = JSON.parse(text) as { error?: string };
        if (body.error) { message = body.error; }
      } catch { /* retain HTTP error details for non-JSON responses */ }
      throw new Error(message);
    }
    return response.json() as Promise<PluginOperationResult>;
  },
  updatePluginConfig: (id: string, config: Record<string, unknown>) =>
    request<PluginOperationResult>(
      `/api/plugins/plugins/${id}/config`,
      {
        method: "PUT",
        body: JSON.stringify({ config }),
      },
    ),
  enablePlugin: (id: string) =>
    request<PluginOperationResult>(
      `/api/plugins/plugins/${id}/enable`,
      { method: "POST" },
    ),
  disablePlugin: (id: string) =>
    request<PluginOperationResult>(
      `/api/plugins/plugins/${id}/disable`,
      { method: "POST" },
    ),
  deletePlugin: (id: string) =>
    request<PluginOperationResult>(
      `/api/plugins/plugins/${id}`,
      { method: "DELETE" },
    ),

  // --- Agent Skills (agent_skills table) ---
  listAgentSkills: () =>
    request<AgentSkillInfo[]>("/api/agent-skills").then((res) =>
      Array.isArray(res) ? res : [],
    ),
  getAgentSkill: (id: string) =>
    request<AgentSkillInfo>(`/api/agent-skills/${id}`),
  createAgentSkill: (skill: {
    name: string;
    description?: string;
    prompt: string;
    tools?: string[];
    modelRole?: string;
    isActive?: boolean;
  }) =>
    request<AgentSkillInfo>("/api/agent-skills", {
      method: "POST",
      body: JSON.stringify(skill),
    }),
  updateAgentSkill: (id: string, data: {
    name?: string;
    description?: string;
    prompt?: string;
    tools?: string[];
    modelRole?: string;
    isActive?: boolean;
  }) =>
    request<AgentSkillInfo>(`/api/agent-skills/${id}`, {
      method: "PUT",
      body: JSON.stringify(data),
    }),
  deleteAgentSkill: (id: string) =>
    request<{ success: boolean }>(`/api/agent-skills/${id}`, {
      method: "DELETE",
    }),
  uploadAgentSkillPackage: async (id: string, files: File[]) => {
    const form = new FormData();
    for (const file of files) {
      form.append("files", file, file.name);
    }
    const resp = await fetch(`/api/agent-skills/${encodeURIComponent(id)}/package`, {
      method: "POST",
      headers: authHeaders(),
      body: form,
    });
    if (!resp.ok) {
      const text = await resp.text().catch(() => "");
      throw new Error(`API error: ${resp.status} ${text}`.trim());
    }
    return resp.json() as Promise<AgentSkillPackageUploadResult>;
  },
  listAgentSkillPackage: (id: string) =>
    request<AgentSkillPackageTree>(`/api/agent-skills/${encodeURIComponent(id)}/package`),
  readAgentSkillPackageFile: async (id: string, path: string) => {
    const resp = await fetch(
      `/api/agent-skills/${encodeURIComponent(id)}/package/file?path=${encodeURIComponent(path)}`,
      { headers: authHeaders() },
    );
    if (!resp.ok) {
      const text = await resp.text().catch(() => "");
      throw new Error(`API error: ${resp.status} ${text}`.trim());
    }
    return resp.text() as Promise<PackageFileContent>;
  },
  deleteAgentSkillPackageFile: (id: string, path: string) =>
    request<AgentSkillPackageDeleteResult>(
      `/api/agent-skills/${encodeURIComponent(id)}/package/${encodeURIComponent(path)}`,
      { method: "DELETE" },
    ),
  runAgentSkill: (
    sessionId: string,
    skillId: string,
    input?: string,
    kbId?: string,
  ) =>
    request<{
      taskId: string;
      status: "completed" | "failed" | "awaiting_answer";
      output?: string;
      error?: string;
      code?: string;
      question?: string;
      options?: AskOption[];
      toolCallId?: string;
      questions?: import("../types/index.js").AskUserQuestionItem[];
      skillName: string;
    }>(
      "/api/agents/run-skill",
      {
        method: "POST",
        body: JSON.stringify({
          sessionId,
          skillId,
          variables: {},
          input,
          kbId,
          useAgentSkills: true,
        }),
      },
    ),

  // --- Settings / Providers ---
  getProviderRegistry: () =>
    request<import("../types/index.js").ProviderMetadata[]>(
      "/api/settings/registry",
    ),
  getProviders: () =>
    request<ProviderSettings>("/api/settings/providers"),
  getProvider: (id: string) =>
    request<ProviderConfig>(`/api/settings/providers/${id}`),
  saveProvider: (provider: ProviderConfig) =>
    request<ProviderSaveResult>(
      `/api/settings/providers/${provider.id}`,
      {
        method: "PUT",
        body: JSON.stringify(provider),
      },
    ),
  deleteProvider: (id: string) =>
    request<ProviderDeleteResult>(`/api/settings/providers/${id}`, {
      method: "DELETE",
    }),
  testProvider: (id: string) =>
    request<ProviderTestResult>(`/api/settings/providers/${id}/test`, {
      method: "POST",
    }),
  getDefaults: () =>
    request<ProviderDefaults>("/api/settings/defaults"),
  saveDefaults: (defaults: Partial<ProviderDefaults>) =>
    request<ProviderDefaultsSaveResult>(
      "/api/settings/defaults",
      {
        method: "PUT",
        body: JSON.stringify(defaults),
      },
    ),

  // --- Agent Settings ---
  getAgentSettings: () =>
    request<AgentSettings>("/api/settings/agent"),
  saveAgentSettings: (settings: Partial<AgentSettings>) =>
    request<{ success: boolean; applied?: boolean; settings: AgentSettings }>("/api/settings/agent", {
      method: "PUT",
      body: JSON.stringify(settings),
    }),

  // --- Key-Value Settings ---
  getSetting: (key: string) =>
    request<{ key: string; value: string }>(`/api/settings/key/${key}`),
  setSetting: (key: string, value: string) =>
    request<{ key: string; value: string }>(`/api/settings/key/${key}`, {
      method: "PUT",
      body: JSON.stringify({ value }),
    }),

  // --- Enhanced Models ---
  getEnhancedModels: () =>
    request<import("../types/index.js").EnhancedModelEntry[]>("/api/settings/enhanced-models"),
  saveEnhancedModels: (models: import("../types/index.js").EnhancedModelEntry[]) =>
    request<{ success: boolean; count: number }>("/api/settings/enhanced-models", {
      method: "PUT",
      body: JSON.stringify(models),
    }),

  // --- MinerU Configuration ---
  getMinerUConfig: () =>
    request<MinerUConfig>("/api/settings/mineru-config"),
  saveMinerUConfig: (config: Partial<MinerUConfig>) =>
    request<{ success: boolean; config: MinerUConfig }>("/api/settings/mineru-config", {
      method: "PUT",
      body: JSON.stringify(config),
    }),
  checkMinerUStatus: () =>
    request<{ connected: boolean; enabled?: boolean; version?: string }>("/api/settings/mineru-status"),
  getPipelineStrategies: () =>
    request<Record<string, unknown>[]>("/api/settings/pipeline-strategies"),
  savePipelineStrategies: (strategies: Record<string, unknown>[]) =>
    request<{ success: boolean }>("/api/settings/pipeline-strategies", {
      method: "PUT",
      body: JSON.stringify(strategies),
    }),

  // --- Cron Jobs ---
  listCronJobs: () =>
    request<CronJob[]>("/api/cron/jobs"),
  getCronJob: (id: string) =>
    request<CronJob>(`/api/cron/jobs/${id}`),
  createCronJob: (data: CreateCronJobRequest) =>
    request<CronJob>("/api/cron/jobs", {
      method: "POST",
      body: JSON.stringify(data),
    }),
  updateCronJob: (id: string, data: UpdateCronJobRequest) =>
    request<CronJob>(`/api/cron/jobs/${id}`, {
      method: "PUT",
      body: JSON.stringify(data),
    }),
  deleteCronJob: (id: string) =>
    request<{ success: boolean }>(`/api/cron/jobs/${id}`, { method: "DELETE" }),
  runCronJob: (id: string) =>
    request<{ success: boolean; message: string }>(`/api/cron/jobs/${id}/run`, {
      method: "POST",
    }),
  validateCron: (schedule: string) =>
    request<CronValidateResult>("/api/cron/validate", {
      method: "POST",
      body: JSON.stringify({ schedule }),
    }),

  // --- MCP Servers ---
  listMCPServers: () =>
    request<MCPServerConfig[]>("/api/mcp"),
  addMCPServer: (server: MCPServerConfig) =>
    request<MCPServerConfig>("/api/mcp", {
      method: "POST",
      body: JSON.stringify(server),
    }),
  deleteMCPServer: (id: string) =>
    request<{ success: boolean }>(`/api/mcp/${id}`, { method: "DELETE" }),
  connectMCPServer: (id: string) =>
    request<{ success: boolean; status?: MCPServerStatus }>(`/api/mcp/connect/${id}`, { method: "POST" }),
  getMCPStatus: () =>
    request<MCPServerStatus[]>("/api/mcp/status"),

  // --- Channels (disabled) --- // [Removed] channels disabled - 钟河东
  // --- Health ---
  health: () => request<{
    status: string;
    version: string;
    embedding?: {
      status: string;
      provider?: string | null;
      dimension?: number | null;
      degraded?: boolean;
      cooldownRemainingMs?: number;
      /** Whether the active embedding provider has an API key (or is local/hash). */
      mainProviderHasKey?: boolean;
    };
    llm?: {
      status: string;
      providerCount?: number;
      providers?: string[];
      /** Per-provider API key presence (false = key missing and endpoint is not local). */
      providersWithKey?: Array<{ id: string; hasKey: boolean }>;
      mainModel?: string | null;
      /** Whether the main-model provider has an API key (or runs on a local endpoint). */
      mainModelHasKey?: boolean;
      error?: string;
    };
    process?: {
      status: "ok" | "degraded";
      /** false 表示降级门正在拒绝新任务；true 表示半开探测允许放行。 */
      admittingNewTasks: boolean;
      recentCrashes?: Array<{
        ts: number;
        kind: "uncaughtException" | "unhandledRejection";
        detail: string;
      }>;
    };
    agent?: {
      status?: string;
      degradationGates?: Array<{
        enabled: boolean;
        state: "OPEN" | "HALF_OPEN" | "CLOSED";
        instanceId: string;
        sampleCount: number;
        systemFailureCount: number;
        systemFailureRate: number;
        probeInFlight: boolean;
        retryAfterSeconds?: number;
      }>;
    };
  }>("/api/health"),

  // --- Evolution ---
  getEvolutionConfig: () =>
    request<{
      enabled: boolean;
      modules: { persistentMemory: boolean; memoryAccumulation: boolean; skillEvolution: boolean; skillMaintenance: boolean; historyRecall: boolean; autoDream: boolean };
      params: { nudgeInterval: number; curatorIntervalDays: number; archiveAfterDays: number; staleAfterDays: number };
    }>("/api/settings/evolution"),
  saveEvolutionConfig: (config: {
    enabled?: boolean;
    modules?: { persistentMemory?: boolean; memoryAccumulation?: boolean; skillEvolution?: boolean; skillMaintenance?: boolean; historyRecall?: boolean; autoDream?: boolean };
    params?: { nudgeInterval?: number; curatorIntervalDays?: number; archiveAfterDays?: number; staleAfterDays?: number };
  }) =>
    request<{ success: boolean; applied?: boolean; config: Record<string, unknown> }>("/api/settings/evolution", {
      method: "PUT",
      body: JSON.stringify(config),
    }),
  getEvolutionMemories: () =>
    request<{ memories: Array<{ id: string; category: string; content: string; source: string; relevance: number; use_count: number; created_at: string }>; count: number }>("/api/settings/evolution/memories"),
  deleteEvolutionMemory: (id: string) =>
    request<{ success: boolean }>(`/api/settings/evolution/memories/${id}`, { method: "DELETE" }),
  clearEvolutionMemories: () =>
    request<{ success: boolean; deleted: number }>("/api/settings/evolution/memories", { method: "DELETE" }),
  getEvolutionStats: () =>
    request<{
      memoryCount: number;
      skillStats: { active: number; stale: number; archived: number; agentCreated: number };
    }>("/api/settings/evolution/stats"),

  // --- Voice Transcription ---
  transcribeAudio: async (audioBlob: Blob): Promise<{ text: string; language?: string; duration?: number }> => {
    const formData = new FormData();
    formData.append("file", audioBlob, "recording.webm");
    const resp = await fetch(`${BASE_URL}/api/agents/transcribe`, {
      method: "POST",
      headers: authHeaders(),
      body: formData,
    });
    if (!resp.ok) {
      const text = await resp.text().catch(() => "");
      throw new Error(`Transcription failed: ${resp.status} ${text}`);
    }
    return resp.json();
  },

  uploadSessionMedia: async (sessionId: string, file: File): Promise<{
    mediaId: string;
    fileName: string;
    mimeType: string;
    size: number;
  }> => {
    const formData = new FormData();
    formData.append("file", file);
    const resp = await fetch(`${BASE_URL}/api/sessions/${sessionId}/media`, {
      method: "POST",
      headers: authHeaders(),
      body: formData,
    });
    if (!resp.ok) {
      const err = await resp.text();
      throw new Error(`Media upload failed: ${err}`);
    }
    return resp.json();
  },

  // --- Hub (Worker mode) ---
  getHubSyncState: () =>
    request<import("../types/index.js").HubSyncState>("/api/hub/sync-state").catch(() => ({
      lastHeartbeat: null,
      lastConfigSync: null,
      configVersionCached: null,
      serverReachable: false,
      pendingNotifications: [],
      registeredWorkerId: null,
    })),
  syncConfig: () =>
    request<{ success: boolean; configVersion?: string; error?: string }>("/api/hub/sync-config", { method: "POST" }),
  getConfigVersion: () =>
    request<{ available: boolean; latestVersion?: string; updatedAt?: string }>("/api/hub/config-version"),
  listMarketplaceSkills: (page = 1, pageSize = 20, search = "") =>
    request<{ items: import("../types/index.js").MarketplaceSkillItem[]; total: number }>(
      `/api/hub/marketplace/skills?page=${page}&pageSize=${pageSize}&search=${encodeURIComponent(search)}`
    ),
  getMarketplaceSkill: (slug: string) =>
    request<import("../types/index.js").MarketplaceSkillDetail>(`/api/hub/marketplace/skills/${slug}`),
  installMarketplaceSkill: (slug: string) =>
    request<{ installed: boolean; skillId: string; error?: string }>(`/api/hub/marketplace/install/${slug}`, { method: "POST" }),
  publishSkillToMarket: (skillId: string) =>
    request<{ submissionId: string; status: string; message: string }>(`/api/hub/marketplace/publish/${skillId}`, { method: "POST" }),
  listMarketplacePlugins: (page = 1, pageSize = 20) =>
    request<{ items: unknown[]; total: number }>(`/api/hub/marketplace/plugins?page=${page}&pageSize=${pageSize}`),
  installMarketplacePlugin: (slug: string) =>
    request<{ installed: boolean; error?: string }>(`/api/hub/marketplace/install-plugin/${slug}`, { method: "POST" }),

  // --- Auth ---
  auth: {
    login: async (username: string, password: string) => {
      const r = await fetch(`${BASE_URL}/api/auth/login`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ username, password }),
      });
      if (!r.ok) {
        const err = await r.json().catch(() => ({}));
        throw new Error(err.error || `Login failed (${r.status})`);
      }
      const data = await r.json();
      localStorage.setItem("da_access_token", data.access_token);
      return data;
    },
    setup: async (username: string, password: string) => {
      const r = await fetch(`${BASE_URL}/api/auth/setup`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ username, password }),
      });
      if (!r.ok) { throw new Error((await r.json().catch(() => ({}))).error || "Setup failed"); }
      return r.json();
    },
    me: async () => {
      const token = localStorage.getItem("da_access_token");
      if (!token) { return null; }
      const r = await fetch(`${BASE_URL}/api/auth/me`, {
        headers: { Authorization: `Bearer ${token}` },
      });
      if (!r.ok) {
        localStorage.removeItem("da_access_token");
        return null;
      }
      return r.json();
    },
    logout: () => {
      localStorage.removeItem("da_access_token");
    },
    getAuthMode: async () => {
      const r = await fetch(`${BASE_URL}/api/auth/mode`);
      return r.json();
    },
  },

  // --- Setup wizard (pre-auth, public endpoints) ---
  setup: {
    getState: async (): Promise<{ complete: boolean }> => {
      const r = await fetch(`${BASE_URL}/api/setup/state`);
      return r.json();
    },
    getEnvironment: async (): Promise<unknown> => {
      const r = await fetch(`${BASE_URL}/api/setup/environment`);
      return r.json();
    },
    complete: async (input: unknown): Promise<{ ok: boolean; envVars: Record<string, string> }> => {
      const r = await fetch(`${BASE_URL}/api/setup/complete`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify(input),
      });
      if (!r.ok) {
        const err = await r.json().catch(() => ({}));
        throw new Error(err.error || `Setup failed (${r.status})`);
      }
      return r.json();
    },
    download: async (modelName: string, source: string): Promise<void> => {
      await fetch(`${BASE_URL}/api/setup/download`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ modelName, source }),
      });
    },
  },

  // --- Module management (Unified Module Deployment T11) ---
  listModules: () =>
    request<{ modules: ModuleState[]; running: Record<string, unknown>; auxiliary: unknown }>('/api/modules'),

  getModule: (moduleId: string) =>
    request<{ module: ModuleState }>(`/api/modules/${moduleId}`),

  installModule: (moduleId: string, opts: { gpuRequired?: boolean } = {}) =>
    request<{ module: ModuleState }>(`/api/modules/${moduleId}/install`, {
      method: 'POST',
      body: JSON.stringify(opts),
    }),

  uninstallModule: (moduleId: string) =>
    request<{ success: boolean }>(`/api/modules/${moduleId}/uninstall`, { method: 'POST' }),

  markModuleInstalled: (moduleId: string, opts: { gpuRequired?: boolean } = {}) =>
    request<{ module: ModuleState }>(`/api/modules/${moduleId}/mark-installed`, {
      method: 'POST',
      body: JSON.stringify(opts),
    }),

  startModule: (moduleId: string) =>
    request<{ status: unknown }>(`/api/modules/${moduleId}/start`, { method: 'POST' }),

  stopModule: (moduleId: string) =>
    request<{ status: unknown }>(`/api/modules/${moduleId}/stop`, { method: 'POST' }),

  updateModuleConfig: (moduleId: string, patch: Partial<ModuleState>) =>
    request<{ module: ModuleState }>(`/api/modules/${moduleId}/config`, {
      method: 'PUT',
      body: JSON.stringify(patch),
    }),

  detectGpu: () =>
    request<GpuInfo>('/api/modules/gpu'),

  getFirstRunStatus: () =>
    request<{ hasBundle: boolean; isFirstRun: boolean }>('/api/modules/first-run-status'),

  // --- Generic helpers (used by agent-teams API client) ---
  get: <T>(path: string) => request<T>(path),
  post: <T>(path: string, body?: unknown) =>
    request<T>(path, { method: "POST", body: JSON.stringify(body) }),
  put: <T>(path: string, body?: unknown) =>
    request<T>(path, { method: "PUT", body: JSON.stringify(body) }),
  delete: <T>(path: string) =>
    request<T>(path, { method: "DELETE" }),
};

// =============================================================================
// Upload with Retry & Timeout
// =============================================================================

export interface UploadResult {
  docId: string;
  kbId: string;
  filename: string;
  status: string;
}

/** 默认页面上限；实际校验由 getUploadLimitMB() 读取当前浏览器配置。 */
export const UPLOAD_LIMIT_MB = DEFAULT_UPLOAD_LIMIT_MB;
export const MAX_UPLOAD_FILE_BYTES = UPLOAD_LIMIT_MB * 1024 * 1024;

export function isUploadTooLarge(file: File): boolean {
  return file.size > getUploadLimitMB() * 1024 * 1024;
}

export function uploadTooLargeMessage(file: File): string {
  return `文件大小 ${(file.size / 1024 / 1024).toFixed(1)}MB，超过 ${getUploadLimitMB()}MB 上传上限`;
}

export async function uploadDocumentWithRetry(
  kbId: string,
  file: File,
  opts: {
    onProgress?: (percent: number) => void;
    signal?: AbortSignal;
    folderPath?: string;
  } = {}
): Promise<UploadResult> {
  // Reject oversized uploads before issuing or retrying a request.
  if (isUploadTooLarge(file)) {
    throw new Error(uploadTooLargeMessage(file));
  }

  const MAX_ATTEMPTS = 3;
  const TIMEOUT_MS = 300_000;  // 5 minutes per attempt (large files on slow networks)
  let attempt = 0;

  while (attempt < MAX_ATTEMPTS) {
    attempt++;
    const controller = new AbortController();
    const timeoutId = setTimeout(() => controller.abort(), TIMEOUT_MS);

    if (opts.signal?.aborted) {
      throw new DOMException("Upload cancelled", "AbortError");
    }
    opts.signal?.addEventListener("abort", () => controller.abort(), { once: true });

    try {
      return await new Promise<UploadResult>((resolve, reject) => {
        const xhr = new XMLHttpRequest();
        xhr.open("POST", `/api/knowledge/kbs/${kbId}/upload`);
        xhr.responseType = "json";

        xhr.upload.onprogress = (e) => {
          if (e.lengthComputable) {
            const pct = Math.round((e.loaded / e.total) * 40);
            opts.onProgress?.(pct);
          }
        };

        xhr.onload = () => {
          if (xhr.status >= 200 && xhr.status < 300) {
            resolve(xhr.response as UploadResult);
          } else {
            reject(new Error(`Upload failed: ${xhr.status} ${xhr.statusText}`));
          }
        };

        xhr.onerror = () => reject(new Error("Network error during upload"));
        xhr.ontimeout = () => reject(new Error("Upload timed out"));

        const formData = new FormData();
        formData.append("file", file);
        if (opts.folderPath) {
          formData.append("folderPath", opts.folderPath);
        }
        xhr.send(formData);

        controller.signal.addEventListener("abort", () => {
          xhr.abort();
          reject(new DOMException("Upload cancelled", "AbortError"));
        }, { once: true });
      });
    } catch (err: unknown) {
      clearTimeout(timeoutId);
      if (err instanceof DOMException && err.name === "AbortError") { throw err; }
      if (attempt >= MAX_ATTEMPTS) { throw err; }
      // Exponential backoff: 2s, 4s
      await new Promise((r) => setTimeout(r, 2000 * Math.pow(2, attempt - 1)));
    } finally {
      clearTimeout(timeoutId);
    }
  }

  throw new Error("Unreachable");
}

/** Poll document status (fallback when WebSocket is disconnected) */
export async function fetchDocumentStatus(
  kbId: string,
  docId: string
): Promise<{ stage: string; progress: number; error?: string }> {
  const res = await fetch(`/api/knowledge/kbs/${kbId}/documents/${docId}/status`);
  if (!res.ok) { throw new Error(`Failed to fetch status: ${res.status}`); }
  return res.json();
}
