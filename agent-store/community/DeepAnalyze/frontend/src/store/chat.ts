// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 编码规范：为单语句分支补充花括号；编码规范：空值判断统一使用严格等值；编码规范：日志输出统一收口到 logger；编码规范：为 switch 补充显式 default 分支；编码规范：为单语句循环补充大括号；修复失效会话导致 messages 404 循环请求

// =============================================================================
// DeepAnalyze - Chat Store
// Manages sessions, messages, streaming, and agent tasks
// =============================================================================

import { create } from "zustand";
import { api, type AgentStreamCallbacks } from "../api/client.js";
import type {
  SessionInfo,
  MessageInfo,
  AgentTaskInfo,
  ToolCallInfo,
  ChatTimelineEvent,
  PendingAskUserQuestion,
} from "../types/index.js";
import { dispatchWorkflowEvent, useWorkflowStore } from "./workflow.js";
import { wsSubscribeWorkflow, wsUnsubscribeWorkflow } from "../hooks/useWebSocket.js";
import { EventTracker, ensureEvents } from "./event-tracker.js";
import { applyAgentEventToTracker, normalizeToolExecutionStatus } from "./agent-event-reducer.js";
import { StreamWatchdog } from "./stream-watchdog.js";
import { logErrorOutput, logInfo, logWarn } from '../../../src/utils/logger.js';

function canResumeTask(task: AgentTaskInfo): boolean {
  return task.status === "running" || task.status === "pending" || task.status === "awaiting_answer";
}

function taskDoneData(task: AgentTaskInfo): { taskId: string; status: string; output?: string; error?: string } {
  return {
    taskId: task.id,
    status: task.status,
    ...(typeof task.output === "string" ? { output: task.output } : {}),
    ...(typeof task.error === "string" ? { error: task.error } : {}),
  };
}

function agentFailureMessage(data: { error?: string; output?: string; code?: string }): string {
  const diagnostic = `${data.code ?? ""}\n${data.error ?? ""}`;
  if (/data_inspection_failed|Output data may contain inappropriate content/i.test(diagnostic)) {
    return "内容生成被模型安全审核拦截，任务未完成。请调整敏感表述，或联系模型服务管理员核实。";
  }
  return data.error || data.output || "任务执行失败，请稍后重试";
}

const RECOVERY_NOTICE_MESSAGES = new Set([
  "连接中断，正在核对任务",
  "连接中断，正在恢复任务...",
  "连接中断，任务状态核对失败，请稍后从任务列表恢复",
  "连接中断且未查询到任务状态，请稍后从任务列表确认",
  "连接已中断，任务仍在后台运行；完成后结果会自动刷新。",
  "任务长时间没有新的执行进展，已暂停自动恢复，可稍后从任务列表恢复",
  "任务状态暂时无法确认，请稍后从任务列表恢复",
  "等待确认的问题暂时无法恢复，请稍后从任务列表重试",
]);

function resolveRecoveryNotice(currentError: string | null | undefined, nextError: string | null = null): string | null {
  return currentError && RECOVERY_NOTICE_MESSAGES.has(currentError) ? nextError : currentError ?? null;
}

function shouldResumeAnswer(task: AgentTaskInfo | null | undefined, kind?: string): boolean {
  if (!task) { return kind === "permission_confirm"; }
  if (task.status === "completed" || task.status === "failed" || task.status === "cancelled") { return false; }
  return task.status === "awaiting_answer"
    || task.resumeState === "awaiting_answer"
    || task.resumable === true
    || kind === "permission_confirm";
}

function toolsAfterTaskStatus(tools: ToolCallInfo[], status?: string): ToolCallInfo[] {
  if (status !== "completed" && status !== "failed" && status !== "cancelled") { return tools; }
  return tools.map((tool) => tool.status !== "running" ? tool : {
    ...tool,
    status: status === "completed" ? "completed" as const : "error" as const,
  });
}

function mergeRefreshedToolCalls(
  existing: ToolCallInfo[],
  server: ToolCallInfo[],
  taskStatus?: string,
): ToolCallInfo[] {
  if (!existing.length) { return toolsAfterTaskStatus(server, taskStatus); }
  if (taskStatus !== "completed" && taskStatus !== "failed" && taskStatus !== "cancelled") {
    return existing;
  }

  const localById = new Map(existing.map((tool) => [tool.id, tool]));
  const serverTools = toolsAfterTaskStatus(server, taskStatus);
  const merged = serverTools.map((serverTool) => {
    const local = localById.get(serverTool.id);
    localById.delete(serverTool.id);
    if (!local) { return serverTool; }
    return {
      ...serverTool,
      input: Object.keys(local.input ?? {}).length > 0 ? local.input : serverTool.input,
      output: serverTool.output ?? local.output,
    };
  });
  for (const local of localById.values()) {
    merged.push(...toolsAfterTaskStatus([local], taskStatus));
  }
  return merged;
}


// ---------------------------------------------------------------------------
// Map API messages to MessageInfo, enriching toolCalls from metadata
// ---------------------------------------------------------------------------

function mapMessages(msgs: any[]): MessageInfo[] {
  return msgs.map((msg) => {
    const result: MessageInfo = {
      id: msg.id,
      role: msg.role,
      content: msg.content,
      createdAt: msg.created_at ?? msg.createdAt ?? "",
    };
    // Map tool calls from persisted metadata (backend enriches these)
    if (msg.toolCalls && Array.isArray(msg.toolCalls)) {
      result.toolCalls = msg.toolCalls.map((tc: any) => ({
        id: tc.id,
        toolName: tc.toolName,
        input: tc.inputSummary ? { _summary: tc.inputSummary } : {},
        output: tc.outputSummary ?? tc.output,
        status: tc.status || (tc.outputSummary === undefined ? "running" : "completed"),
      }));
    }
    // Map report
    if (msg.report) {
      result.report = msg.report;
    }
    // Map pushed contents from persisted metadata
    if (msg.pushedContents && Array.isArray(msg.pushedContents)) {
      result.pushedContents = msg.pushedContents.map((pc: any) => ({
        type: pc.type,
        title: pc.title,
        data: pc.data || "",
        format: pc.format,
        timestamp: pc.timestamp,
        fileName: pc.fileName,
        fileSize: pc.fileSize,
        mimeType: pc.mimeType,
        downloadUrl: pc.downloadUrl,
      }));
    }
    // Map media attachments (backend enriches user messages with these)
    if (msg.media && Array.isArray(msg.media)) {
      result.media = msg.media.map((m: any) => ({
        mediaId: m.mediaId,
        fileName: m.fileName,
        mimeType: m.mimeType,
        size: m.size,
      }));
    }
    // Map thinking content from persisted metadata
    if (msg.thinkingContent && typeof msg.thinkingContent === "string") {
      result.thinkingContent = msg.thinkingContent;
    }
    // Map raw metadata (includes taskId for matching streaming messages)
    if (msg.metadata) {
      try {
        result.metadata = typeof msg.metadata === "string"
          ? JSON.parse(msg.metadata)
          : msg.metadata;
      } catch {
        /* keep metadata undefined if parse fails */
      }
    }
    // v0.9.4+: 优先使用服务端持久化的精确 events[]
    // events 存在 metadata.events 中（由 saveMessageEvents 端点保存）
    const metaEvents = (result.metadata as Record<string, unknown> | undefined)?.events;
    if (Array.isArray(metaEvents) && metaEvents.length > 0) {
      result.events = metaEvents as ChatTimelineEvent[];
    } else if (result.role === "assistant") {
      // 降级：从 legacy 字段粗糙派生（兼容旧消息或保存失败的情况）
      const events = ensureEvents(result);
      if (events.length > 0) {
        result.events = events;
      }
    }
    return result;
  });
}

interface ChatState {
  // Data
  sessions: SessionInfo[];
  currentSessionId: string | null;
  messages: MessageInfo[];
  agentTasks: AgentTaskInfo[];

  // UI state
  isLoading: boolean;
  isSessionLoading: boolean;
  isSending: boolean;
  isStreaming: boolean;
  error: string | null;

  // Streaming internals
  streamingMessageId: string | null;
  streamingContent: string;
  streamingThinking: string;
  streamingToolCalls: ToolCallInfo[];

  // Agent todo list
  todos: import("../types/index.js").TodoItem[];

  // Sessions rejected by the backend (404). Used by the chat view to avoid
  // re-selecting a stale URL session while navigation returns to /chat.
  invalidSessionIds: string[];

  // ask_user state
  pendingQuestions: PendingAskUserQuestion[];

  // Actions
  loadSessions: () => Promise<void>;
  createSession: (title?: string) => Promise<string>;
  selectSession: (id: string) => Promise<void>;
  deleteSession: (id: string) => Promise<void>;
  renameSession: (id: string, title: string) => Promise<void>;
  updateSessionKbScope: (id: string, kbScope: string | null) => void;
  sendMessage: (content: string, scope?: import("../types/index.js").AnalysisScope, mediaIds?: string[], mediaAttachments?: import("../types/index.js").MediaAttachment[]) => Promise<void>;
  clearError: () => void;

  // Streaming actions (called by WebSocket handlers)
  startStreaming: (messageId: string) => void;
  appendStreamContent: (content: string) => void;
  appendStreamThinking: (content: string) => void;
  addStreamToolCall: (toolCall: ToolCallInfo) => void;
  updateStreamToolResult: (id: string, output: string, status: "completed" | "error" | "unavailable") => void;
  finishStreaming: (fullContent: string, toolCalls?: ToolCallInfo[]) => void;
  stopStreaming: () => void;

  // Agent task actions
  loadAgentTasks: (sessionId: string) => Promise<void>;
  addAgentTask: (task: AgentTaskInfo) => void;
  updateAgentTaskProgress: (taskId: string, progress: number) => void;
  completeAgentTask: (taskId: string, output: string) => void;
  failAgentTask: (taskId: string, error: string) => void;
  runAgent: (input: string, agentType?: string) => Promise<void>;
  cancelAgentTask: (taskId: string) => Promise<void>;
  resumeAgentTask: (taskId: string, answer: string, toolCallId?: string) => Promise<void>;
  regenerateMessage: (messageId: string) => void;

  // Todo list actions
  updateTodos: (todos: import("../types/index.js").TodoItem[]) => void;
  clearTodos: () => void;

  // ask_user actions
  setPendingQuestion: (q: PendingAskUserQuestion | null) => void;
  answerQuestion: (taskId: string, answer: string, toolCallId?: string) => Promise<void>;
  cancelQuestion: (taskId: string, toolCallId?: string) => Promise<void>;

  // Reconnect actions
  reconnectToRunningTask: (taskId: string) => Promise<void>;

  // Inject message into a running agent
  injectMessage: (content: string) => Promise<void>;
}

export const useChatStore = create<ChatState>((set, get) => {
  let savedSession: string | null = null;
  try { savedSession = localStorage.getItem('deepanalyze-session'); } catch { /* SSR */ }

  // Session-level message cache: keeps messages when switching between sessions
  // or navigating away from the chat view. Keyed by session ID.
  const sessionMessagesCache = new Map<string, MessageInfo[]>();

  // Per-session SSE connection tracking: stores ALL active connections per session
  // (parallel sends are allowed — see sendMessage). Each connection has an abort
  // function and taskId so stopStreaming can cancel every concurrent task.
  type SSEConnection = {
    abort: () => void;
    taskId: string | null;
  };
  const activeSSEConnections = new Map<string, Set<SSEConnection>>();
  // Reconnect calls can race during a page refresh (loadSessions + URL-synced
  // selectSession). Gate by taskId synchronously, before any await, so only one
  // browser subscription is created.
  const reconnectingTasks = new Set<string>();
  const requestedContinuations = new Map<string, string>();
  const reconnectEmptyEofAttempts = new Map<string, number>();
  const reconnectQuestionReplayAttempts = new Map<string, number>();
  const lifecycleGenerations = new Map<string, number>();

  function lifecycleGeneration(sessionId: string): number {
    return lifecycleGenerations.get(sessionId) ?? 0;
  }

  function isLifecycleCurrent(sessionId: string, generation: number): boolean {
    return lifecycleGeneration(sessionId) === generation;
  }

  function advanceLifecycle(sessionId: string) {
    lifecycleGenerations.set(sessionId, lifecycleGeneration(sessionId) + 1);
    for (const [taskId, session] of requestedContinuations) {
      if (session === sessionId) { requestedContinuations.delete(taskId); }
    }
  }

  function resumeContinuations(sessionId: string, generation = lifecycleGeneration(sessionId)) {
    queueMicrotask(() => {
      if (!isLifecycleCurrent(sessionId, generation)) { return; }
      if (get().currentSessionId !== sessionId || get().isStreaming || activeSSEConnections.get(sessionId)?.size) { return; }
      const taskId = Array.from(requestedContinuations).find(([, session]) => session === sessionId)?.[0];
      if (!taskId) { return; }
      if (reconnectingTasks.has(taskId)) { return; }
      requestedContinuations.delete(taskId);
      void get().reconnectToRunningTask(taskId);
    });
  }

  // Retries of the same continuation reuse their key until the engine accepts
  // one of them, so a lost HTTP response cannot execute the answer twice.
  const resumeIdempotencyKeys = new Map<string, string>();

  function addSSEConnection(sessionId: string, conn: SSEConnection): SSEConnection {
    let conns = activeSSEConnections.get(sessionId);
    if (!conns) {
      conns = new Set();
      activeSSEConnections.set(sessionId, conns);
    }
    conns.add(conn);
    return conn;
  }

  function removeSSEConnection(sessionId: string, conn: SSEConnection) {
    const conns = activeSSEConnections.get(sessionId);
    if (conns) {
      conns.delete(conn);
      if (conns.size === 0) { activeSSEConnections.delete(sessionId); }
    }
    resumeContinuations(sessionId);
  }

  function getLatestSSEConnection(sessionId: string): SSEConnection | undefined {
    const conns = activeSSEConnections.get(sessionId);
    if (!conns || conns.size === 0) { return undefined; }
    const arr = Array.from(conns);
    return arr[arr.length - 1];
  }

  function clearAllSSEConnections(sessionId: string) {
    const conns = activeSSEConnections.get(sessionId);
    if (conns) {
      for (const conn of conns) {
        if (conn.taskId) { reconnectingTasks.delete(conn.taskId); }
conn.abort();
      }
      conns.clear();
      activeSSEConnections.delete(sessionId);
    }
  }

  // Per-session streaming state: preserves streaming progress when switching sessions
  // so the user can return to a session that's still streaming and see its state.
  const sessionStreamingState = new Map<string, {
    isSending: boolean;
    isStreaming: boolean;
    streamingMessageId: string | null;
    streamingContent: string;
    streamingToolCalls: ToolCallInfo[];
  }>();

  // Per-session todo cache: preserves todo list when switching between sessions.
  const sessionTodosCache = new Map<string, import("../types/index.js").TodoItem[]>();

  // Per-task streaming routing: maps backend taskId → frontend placeholder messageId.
  // Used to route SSE events to the correct message when multiple tasks run in parallel.
  const taskIdToMessageId = new Map<string, string>();
  // Recovery routes can outlive an interrupted presentation. Track active
  // presentations separately so an unknown task status does not block input.
  const activeStreamingTaskIds = new Set<string>();

  function activateTaskRoute(taskId: string, messageId: string) {
    taskIdToMessageId.set(taskId, messageId);
    activeStreamingTaskIds.add(taskId);
  }

  function deactivateTaskRoute(taskId: string, preserveRecovery = false) {
    activeStreamingTaskIds.delete(taskId);
    if (!preserveRecovery) { taskIdToMessageId.delete(taskId); }
  }

  function clearTaskRoutes() {
    taskIdToMessageId.clear();
    activeStreamingTaskIds.clear();
    noProgressRecoveryAttempts.clear();
    businessProgressEventIds.clear();
  }

  const MAX_NO_PROGRESS_RECOVERIES = 3;
  const NO_PROGRESS_RECOVERY_ERROR = "任务长时间没有新的执行进展，已暂停自动恢复，可稍后从任务列表恢复";
  const noProgressRecoveryAttempts = new Map<string, number>();
  const businessProgressEventIds = new Map<string, Set<string>>();
  const recoveryControlEvents = new Set([
    "done",
    "task_complete",
    "complete",
    "error",
    "cancelled",
    "recovering",
    "reconnect_done",
  ]);

  function clearTaskRecoveryProgress(taskId: string) {
    noProgressRecoveryAttempts.delete(taskId);
    businessProgressEventIds.delete(taskId);
    reconnectEmptyEofAttempts.delete(taskId);
  }

  function noteTaskBusinessProgress(
    taskId: string | null | undefined,
    eventName: string,
    sseId: string | undefined,
    replay = false,
  ) {
    if (!taskId || recoveryControlEvents.has(eventName) || (replay && !sseId)) { return; }
    if (sseId) {
      let seenIds = businessProgressEventIds.get(taskId);
      if (!seenIds) {
        seenIds = new Set<string>();
        businessProgressEventIds.set(taskId, seenIds);
      }
      if (seenIds.has(sseId)) { return; }
      seenIds.add(sseId);
    }
    noProgressRecoveryAttempts.delete(taskId);
    reconnectEmptyEofAttempts.delete(taskId);
  }

  function beginNoProgressRecovery(taskId: string): boolean {
    const attempts = (noProgressRecoveryAttempts.get(taskId) ?? 0) + 1;
    noProgressRecoveryAttempts.set(taskId, attempts);
    return attempts <= MAX_NO_PROGRESS_RECOVERIES;
  }

  function stopAutomaticRecovery(taskId: string) {
    // A continuation may have been created by an explicit user answer while
    // this stream was in flight. Only stop automatic retries; never cancel
    // that user-owned continuation here.
    reconnectEmptyEofAttempts.delete(taskId);
  }

  // Backend messageId is not returned by injectMessage(); map the task to its
  // optimistic frontend messages so queued/accepted SSE events can update them.
  const taskIdToInjectedMessageIds = new Map<string, string[]>();

  // Per-session pending question cache: ask_user can arrive while another
  // session is displayed, so queue state is always kept per session.
  const sessionPendingQuestionsCache = new Map<string, PendingAskUserQuestion[]>();

  function answeredQuestionStorageKey(taskId: string, question: string, toolCallId?: string) {
    return toolCallId
      ? `deepanalyze-answered-question-${taskId}-${toolCallId}`
      : `deepanalyze-answered-question-${taskId}-${question}`;
  }

  function markQuestionAnswered(taskId: string, question: string, toolCallId?: string) {
    sessionStorage.setItem(answeredQuestionStorageKey(taskId, question, toolCallId), "1");
  }

  function isQuestionAnswered(taskId: string, question: string, toolCallId?: string) {
    return sessionStorage.getItem(answeredQuestionStorageKey(taskId, question, toolCallId)) === "1";
  }

  function clearAnsweredQuestionMarkers(taskId: string) {
    const prefix = `deepanalyze-answered-question-${taskId}-`;
    for (let i = sessionStorage.length - 1; i >= 0; i--) {
      const key = sessionStorage.key(i);
      if (key?.startsWith(prefix)) {
        sessionStorage.removeItem(key);
      }
    }
  }

  const pendingQuestionKey = (q: PendingAskUserQuestion) =>
    q.toolCallId ?? `${q.taskId}\u0000${q.question}`;
  const answeringQuestionKeys = new Set<string>();
  const answeringQuestionKey = (sessionId: string, question: PendingAskUserQuestion) =>
    `${sessionId}\u0001${pendingQuestionKey(question)}`;

  function pendingQuestionsFor(sessionId: string): PendingAskUserQuestion[] {
    return sessionPendingQuestionsCache.get(sessionId)
      ?? (get().currentSessionId === sessionId ? get().pendingQuestions : []);
  }

  function writePendingQuestions(sessionId: string, questions: PendingAskUserQuestion[]) {
    if (questions.length === 0) {
      sessionPendingQuestionsCache.delete(sessionId);
    } else {
      sessionPendingQuestionsCache.set(sessionId, questions);
    }

    if (get().currentSessionId === sessionId) {
      set({ pendingQuestions: questions });
    }
  }

  function addPendingQuestion(sessionId: string, question: PendingAskUserQuestion) {
    if (isQuestionAnswered(question.taskId, question.question, question.toolCallId)) {
      return;
    }
    if (answeringQuestionKeys.has(answeringQuestionKey(sessionId, question))) {
      return;
    }
    const questions = pendingQuestionsFor(sessionId);
    const key = pendingQuestionKey(question);
    const existingIndex = questions.findIndex((q) => pendingQuestionKey(q) === key);
    const next = existingIndex === -1
      ? [...questions, question]
      : questions.map((q, index) => index === existingIndex ? question : q);
    writePendingQuestions(sessionId, next);
  }

  function removePendingQuestion(sessionId: string, taskId: string, toolCallId?: string) {
    const questions = pendingQuestionsFor(sessionId);
    const index = toolCallId
      ? questions.findIndex((q) => q.taskId === taskId && q.toolCallId === toolCallId)
      : questions.findIndex((q) => q.taskId === taskId);

    if (index === -1) { return; }
    writePendingQuestions(sessionId, questions.filter((_, i) => i !== index));
  }

  function removePendingQuestionsForTask(sessionId: string, taskId?: string) {
    if (!taskId) { return; }
    const questions = pendingQuestionsFor(sessionId);
    if (!questions.some((q) => q.taskId === taskId)) { return; }
    clearAnsweredQuestionMarkers(taskId);
    writePendingQuestions(sessionId, questions.filter((q) => q.taskId !== taskId));
  }

  function clearPendingQuestions(sessionId: string) {
    writePendingQuestions(sessionId, []);
  }

  function isNotFoundError(error: unknown): boolean {
    return error instanceof Error && error.message.startsWith("API error: 404");
  }

  function discardSession(sessionId: string) {
    sessionMessagesCache.delete(sessionId);
    sessionStreamingState.delete(sessionId);
    sessionTodosCache.delete(sessionId);
    sessionPendingQuestionsCache.delete(sessionId);
    clearAllSSEConnections(sessionId);

    try {
      if (localStorage.getItem("deepanalyze-session") === sessionId) {
        localStorage.removeItem("deepanalyze-session");
      }
      sessionStorage.removeItem(`deepanalyze-running-task-${sessionId}`);
    } catch {
      // Ignore browser storage failures; in-memory state is still reset below.
    }

    const isCurrentSession = get().currentSessionId === sessionId;
    if (isCurrentSession) {
      clearTaskRoutes();
    }

    set((state) => {
      const invalidSessionIds = state.invalidSessionIds.includes(sessionId)
        ? state.invalidSessionIds
        : [...state.invalidSessionIds, sessionId];

      if (state.currentSessionId !== sessionId) {
        return { invalidSessionIds };
      }

      return {
        invalidSessionIds,
        currentSessionId: null,
        messages: [],
        agentTasks: [],
        isSessionLoading: false,
        isSending: false,
        isStreaming: false,
        streamingMessageId: null,
        streamingContent: "",
        streamingThinking: "",
        streamingToolCalls: [],
        todos: [],
        pendingQuestions: [],
        error: null,
      };
    });
  }

  // Watchdog: only reports a stall when no SSE/workflow event arrived for
  // 5 minutes. A task that keeps streaming thinking/content may run longer.
  // On stall, reconcile with the backend before releasing the input box.
  const watchdog = new StreamWatchdog({
    isActive: () => {
      const state = get();
      return state.isSending || state.isStreaming;
    },
    onStall: () => { void reconcileStalledStream(); },
  });

  function markSendingStart() {
    watchdog.touch();
  }

  function markAgentTaskAwaitingAnswer(taskId: string) {
    set((state) => ({
      agentTasks: state.agentTasks.map((task) =>
        task.id === taskId && task.status !== "completed" && task.status !== "failed" && task.status !== "cancelled"
          ? { ...task, status: "awaiting_answer" as const, resumeState: "awaiting_answer" as const }
          : task,
      ),
    }));
  }

  function finalizeStalledSession(
    sessionId: string,
    taskId?: string,
    output?: string | null,
    status?: AgentTaskInfo["status"],
    options: { preserveRecovery?: boolean; error?: string } = {},
  ) {
    const messageId = taskId ? taskIdToMessageId.get(taskId) : undefined;
    if (taskId) {
      deactivateTaskRoute(taskId, options.preserveRecovery);
      if (!options.preserveRecovery) { reconnectingTasks.delete(taskId); }
    }
    const stillActive = activeStreamingTaskIds.size > 0;
    if (stillActive && !messageId) { return; }
    const now = Date.now();
    set((s) => ({
      messages: s.messages.map((message) => {
        if (messageId && message.id !== messageId) { return message; }
        if (!messageId && !message.isStreaming) { return message; }
        return {
          ...message,
          ...(output && !message.content ? { content: output } : {}),
          isStreaming: false,
          events: (message.events ?? []).map((event) => event.status === "streaming"
            ? {
                ...event,
                status: "cancelled" as const,
                completedAt: now,
                durationMs: event.durationMs ?? (event.startedAt ? now - event.startedAt : undefined),
              }
            : event),
        };
      }),
      isSending: stillActive,
      isStreaming: stillActive,
      ...(stillActive ? {} : {
        streamingMessageId: null,
        ...(options.error
          ? { error: options.error }
          : status === "failed"
          ? { error: "任务执行失败，请重试" }
          : status === "completed"
            ? {}
            : { error: "连接超时，任务状态已重新核对" }),
      }),
    }));
    sessionStreamingState.delete(sessionId);
    try {
      if (options.preserveRecovery && taskId) {
        sessionStorage.setItem(`deepanalyze-running-task-${sessionId}`, taskId);
      } else {
        sessionStorage.removeItem(`deepanalyze-running-task-${sessionId}`);
      }
    } catch { /* ignore storage failures */ }
  }

  async function reconcileStalledStream(): Promise<void> {
    const sessionId = get().currentSessionId;
    if (!sessionId) {
      watchdog.stop();
      return;
    }
    const mappedTaskId = Array.from(taskIdToMessageId.keys())[0];
    const activeTask = get().agentTasks.find((task) =>
      task.sessionId === sessionId && canResumeTask(task));
    const continuationTaskId = Array.from(requestedContinuations)
      .find(([, session]) => session === sessionId)?.[0];
    let storedTaskId: string | null = null;
    try {
      storedTaskId = sessionStorage.getItem(`deepanalyze-running-task-${sessionId}`);
    } catch { /* ignore storage failures */ }
    const taskId = mappedTaskId ?? activeTask?.id ?? continuationTaskId ?? storedTaskId ?? undefined;
    if (!taskId) {
      logWarn("[ChatStore] Watchdog: no active task found, finalizing idle stream");
      finalizeStalledSession(sessionId);
      return;
    }

    let task: AgentTaskInfo | null = null;
    try {
      task = await api.getAgentTask(taskId);
    } catch (err) {
      logWarn("[ChatStore] Watchdog: task status lookup failed", err);
      finalizeStalledSession(sessionId, taskId, undefined, undefined, {
        preserveRecovery: true,
        error: "连接中断，任务状态核对失败，请稍后从任务列表恢复",
      });
      return;
    }

    if (!task) {
      finalizeStalledSession(sessionId, taskId, undefined, undefined, {
        preserveRecovery: true,
        error: "连接中断且未查询到任务状态，请稍后从任务列表确认",
      });
      return;
    }

    if (task && canResumeTask(task)) {
      logWarn("[ChatStore] Watchdog: task is still active, reconnecting stream");
      const connections = activeSSEConnections.get(sessionId);
      if (connections) {
        for (const connection of connections) { connection.abort(); }
        activeSSEConnections.delete(sessionId);
      }
      if (!beginNoProgressRecovery(taskId)) {
        stopAutomaticRecovery(taskId);
        finalizeStalledSession(sessionId, taskId, undefined, undefined, {
          preserveRecovery: true,
          error: NO_PROGRESS_RECOVERY_ERROR,
        });
        return;
      }
      if (reconnectingTasks.has(taskId)) {
        requestedContinuations.set(taskId, sessionId);
      }
      watchdog.touch();
      void get().reconnectToRunningTask(taskId);
      return;
    }

    logWarn("[ChatStore] Watchdog: task is no longer active, finalizing stream");
    finalizeStalledSession(sessionId, taskId, task?.output, task?.status);
  }

  return {
  sessions: [],
  currentSessionId: savedSession,
  messages: [],
  agentTasks: [],
  todos: [],
  pendingQuestions: [],
  invalidSessionIds: [],
  isLoading: false,
  isSessionLoading: false,
  isSending: false,
  isStreaming: false,
  error: null,
  streamingMessageId: null,
  streamingContent: "",
  streamingThinking: "",
  streamingToolCalls: [],

  loadSessions: async () => {
    set({ isLoading: true });
    const sessionScopesAtLoad = new Map(
      get().sessions.map((session) => [session.id, session.kbScope ?? null] as const),
    );
    try {
      const sessions = await api.listSessions();
      const sorted = sessions.sort((a, b) => b.createdAt.localeCompare(a.createdAt));
      set((state) => {
        const currentById = new Map(state.sessions.map((session) => [session.id, session]));
        return {
          sessions: sorted.map((serverSession) => {
            const current = currentById.get(serverSession.id);
            if (!current) { return serverSession; }
            // A cold-opened session can persist its fallback scope while this
            // list request is in flight. Keep that newer local value instead of
            // feeding the response's stale null scope back into ScopeSelector.
            const scopeChangedDuringLoad = (current.kbScope ?? null)
              !== (sessionScopesAtLoad.get(serverSession.id) ?? null);
            return scopeChangedDuringLoad
              ? { ...serverSession, kbScope: current.kbScope }
              : serverSession;
          }),
          isLoading: false,
        };
      });
      // Auto-load messages for the saved session on first load
      const { currentSessionId, messages } = get();
      if (!currentSessionId) { return; }

      const exists = sorted.some((s) => s.id === currentSessionId);
      if (!exists) {
        discardSession(currentSessionId);
        return;
      }

      if (messages.length === 0) {
        set({ isSessionLoading: true });
        try {
          const [msgs, tasks] = await Promise.all([
            api.getMessages(currentSessionId),
            api.getAgentTasks(currentSessionId).catch(() => []),
          ]);
          // Guard: don't overwrite messages if session changed during the async fetch
          if (get().currentSessionId === currentSessionId) {
            // A send may have appended optimistic messages while this request
            // was in flight. An older server snapshot must not erase them.
            const nextMessages = get().messages !== messages ? get().messages : mapMessages(msgs);
            set({ messages: nextMessages, agentTasks: tasks, isSessionLoading: false });
          }

          // Check for running agent tasks that need reconnection
          const runningTask = tasks.find(
            canResumeTask,
          );
          if (runningTask) {
            get().reconnectToRunningTask(runningTask.id);
          } else {
            // Also check sessionStorage for a recently started task
            try {
              const stored = sessionStorage.getItem(`deepanalyze-running-task-${currentSessionId}`);
              if (stored) {
                get().reconnectToRunningTask(stored);
              }
            } catch { /* ignore */ }
          }
        } catch (err) {
          if (isNotFoundError(err)) {
            discardSession(currentSessionId);
            return;
          }
          set({ isSessionLoading: false });
        }
      }
    } catch (err) {
      set({ error: String(err), isLoading: false, isSessionLoading: false });
    }
  },

  createSession: async (title?: string) => {
    try {
      // Reuse empty current session: if the user is already on a brand-new,
      // never-touched session (no messages, no title), don't persist another
      // empty shell — just clear the input state and stay put. Without this,
      // every click on 「新建对话」without sending a message would POST a fresh
      // session that lingers forever as a "新对话" entry in the sidebar
      // (issue #74). Explicit-titled creates bypass this guard.
      const preGuardState = get();
      if (
        !title &&
        preGuardState.currentSessionId &&
        !preGuardState.isSending &&
        !preGuardState.isStreaming
      ) {
        const currentSession = preGuardState.sessions.find(
          (s) => s.id === preGuardState.currentSessionId,
        );
        const cachedMsgs = sessionMessagesCache.get(preGuardState.currentSessionId);
        const hasMessagesLocally =
          preGuardState.messages.length > 0 || (cachedMsgs?.length ?? 0) > 0;
        const hasTitle = !!currentSession?.title;
        if (currentSession && !hasMessagesLocally && !hasTitle) {
          set({
            isSessionLoading: false,
            isSending: false,
            isStreaming: false,
            streamingMessageId: null,
            streamingContent: "",
            streamingThinking: "",
            streamingToolCalls: [],
            todos: [],
            pendingQuestions: [],
          error: null,
          });
          return preGuardState.currentSessionId;
        }
      }

      // --- Pre-switch cleanup: save old session state and abort its SSE ---
      // This MUST happen before the await to prevent stale SSE callbacks from
      // writing to the store during the network request.
      const preSwitchState = get();
      const oldSessionId = preSwitchState.currentSessionId;
      if (oldSessionId) {
        // Save messages to cache so switching back shows correct data
        if (preSwitchState.messages.length > 0) {
          sessionMessagesCache.set(oldSessionId, preSwitchState.messages);
        }
        // Save streaming state
        sessionStreamingState.set(oldSessionId, {
          isSending: preSwitchState.isSending,
          isStreaming: preSwitchState.isStreaming,
          streamingMessageId: preSwitchState.streamingMessageId,
          streamingContent: preSwitchState.streamingContent,
          streamingToolCalls: preSwitchState.streamingToolCalls,
        });
        // Save todos and pending questions
        sessionTodosCache.set(oldSessionId, preSwitchState.todos);
        sessionPendingQuestionsCache.set(oldSessionId, preSwitchState.pendingQuestions);
        // Abort old session's SSE connections to stop callbacks from firing
        clearAllSSEConnections(oldSessionId);
      }

      const session = await api.createSession(title);
      localStorage.setItem('deepanalyze-session', session.id);

      // Guard: if the user somehow triggered another session change during the
      // await, don't overwrite it.
      if (get().currentSessionId !== oldSessionId && oldSessionId !== null) {
        // Another session change happened during the await — don't switch
        return session.id;
      }

      set((s) => ({
        sessions: [session, ...s.sessions],
        currentSessionId: session.id,
        messages: [],
        agentTasks: [],
        isSessionLoading: false,
        // Reset all running state for the new session
        isSending: false,
        isStreaming: false,
        streamingMessageId: null,
        streamingContent: "",
        streamingThinking: "",
        streamingToolCalls: [],
        // Clear todos and pending questions for new session
        todos: [],
        pendingQuestions: [],
        error: null,
      }));
      return session.id;
    } catch (err) {
      set({ error: String(err) });
      throw err;
    }
  },

  selectSession: async (id: string) => {
    const state = get();
    if (state.currentSessionId === id) { return; }

    // Save current session's streaming state before switching
    if (state.currentSessionId) {
      if (state.messages.length > 0) {
        sessionMessagesCache.set(state.currentSessionId, state.messages);
      }
      // Save streaming state for the old session
      sessionStreamingState.set(state.currentSessionId, {
        isSending: state.isSending,
        isStreaming: state.isStreaming,
        streamingMessageId: state.streamingMessageId,
        streamingContent: state.streamingContent,
        streamingToolCalls: state.streamingToolCalls,
      });
      // Save todos and pending questions for the old session
      sessionTodosCache.set(state.currentSessionId, state.todos);
      sessionPendingQuestionsCache.set(state.currentSessionId, state.pendingQuestions);
      // v0.9.4+: 不中止旧 session 的 SSE 连接，让后台继续接收事件。
      // 这样切回来时 events 已累积好，不会丢失中间过程。
      // 旧代码 clearAllSSEConnections(state.currentSessionId) 会导致后台 session 事件丢失。
      // SSE 回调内部有 currentSessionId 检查，不会把 B 的事件写到 A 的 messages 里。
    }

    localStorage.setItem('deepanalyze-session', id);

    // Load from cache immediately (if available) so the UI doesn't flash empty
    const cached = sessionMessagesCache.get(id);
    const needsLoad = !cached || cached.length === 0;
    // Restore todos and pending questions for the new session
    const restoredTodos = sessionTodosCache.get(id) || [];
    const restoredQuestions = sessionPendingQuestionsCache.get(id) ?? [];

    // CRITICAL: Always reset streaming state when switching sessions.
    // Do NOT restore isStreaming=true from sessionStreamingState — doing so
    // would block reconnectToRunningTask() (which has an isStreaming guard)
    // and prevent SSE reconnection. The background refresh in selectSession
    // will detect running tasks and reconnect properly, which sets up the
    // correct streaming state from scratch.
    // Clear per-task routing map — tasks from the old session are no longer
    // tracked in the frontend (backend may still be running them).
    clearTaskRoutes();
    set({
      currentSessionId: id,
      messages: cached || [],
      agentTasks: [],
      isSessionLoading: needsLoad,
      isStreaming: false,
      isSending: false,
      streamingMessageId: null,
      streamingContent: "",
      streamingThinking: "",
      streamingToolCalls: [],
      todos: restoredTodos,
      pendingQuestions: restoredQuestions,
      error: null,
    });

    // Then refresh from server in the background. Keep this exact array
    // reference so a send during the request can be detected on completion.
    const messagesBeforeRequest = get().messages;
    const sessionScopeAtLoad = get().sessions.find((session) => session.id === id)?.kbScope ?? null;
    try {
      const [messages, tasks, sessionMeta] = await Promise.all([
        api.getMessages(id),
        api.getAgentTasks(id).catch(() => []),
        api.getSession(id).catch(() => null),
      ]);
      const mapped = mapMessages(messages);
      const isCurrentSession = get().currentSessionId === id;
      const nextMessages = isCurrentSession && get().messages !== messagesBeforeRequest
        ? get().messages
        : mapped;
      sessionMessagesCache.set(id, nextMessages);
      // Only update if the user is still viewing this session
      if (isCurrentSession) {
        // Update session metadata (e.g., kbScope) in the sessions array
        const updates: Record<string, unknown> = { messages: nextMessages, agentTasks: tasks, isSessionLoading: false };
        if (sessionMeta) {
          const existing = get().sessions;
          const exists = existing.some((s) => s.id === id);
          const sessions = exists
            ? existing.map((s) => {
              if (s.id !== id) { return s; }
              // ScopeSelector writes a new session's fallback scope optimistically.
              // This GET started before that write, so its stale null/old scope must
              // not overwrite the local update and trigger another scope write loop.
              const scopeChangedDuringLoad = (s.kbScope ?? null) !== sessionScopeAtLoad;
              return scopeChangedDuringLoad
                ? { ...s, ...sessionMeta, kbScope: s.kbScope }
                : { ...s, ...sessionMeta };
            })
            : [sessionMeta, ...existing];
          (updates as any).sessions = sessions;
        }
        set(updates);

        // Reconnect to running agent tasks so live updates resume
        if (get().currentSessionId === id) {
          const runningTask = tasks.find(
            canResumeTask,
          );
          if (runningTask) {
            get().reconnectToRunningTask(runningTask.id);
          } else {
            // Check sessionStorage for tasks not yet in DB
            try {
              const stored = sessionStorage.getItem(`deepanalyze-running-task-${id}`);
              if (stored) {
                get().reconnectToRunningTask(stored);
              }
            } catch { /* ignore */ }
          }
        }
      }
    } catch (err) {
      if (isNotFoundError(err)) {
        discardSession(id);
        return;
      }
      if (get().currentSessionId === id) {
        set({ error: String(err), isSessionLoading: false });
      }
    }
  },

  deleteSession: async (id: string) => {
    try {
      await api.deleteSession(id);
      const state = get();
      const sessions = state.sessions.filter((s) => s.id !== id);
      const currentSessionId = state.currentSessionId === id ? null : state.currentSessionId;
      if (state.currentSessionId === id) {
        localStorage.removeItem('deepanalyze-session');
      }
      // Remove from cache
      sessionMessagesCache.delete(id);
      sessionStreamingState.delete(id);
      sessionTodosCache.delete(id);
    sessionPendingQuestionsCache.delete(id);
      clearAllSSEConnections(id);
      set({
        sessions,
        currentSessionId,
        messages: state.currentSessionId === id ? [] : state.messages,
        ...(state.currentSessionId === id ? {
          isSending: false,
          isStreaming: false,
          todos: [],
          pendingQuestions: [],
        } : {}),
      });
    } catch (err) {
      set({ error: String(err) });
    }
  },

  renameSession: async (id: string, title: string) => {
    try {
      await api.renameSession(id, title);
      set((s) => ({
        sessions: s.sessions.map((sess) =>
          sess.id === id ? { ...sess, title } : sess,
        ),
      }));
    } catch (err) {
      set({ error: String(err) });
    }
  },

  // Scope 落库由调用方（ChatWindow）防抖 PATCH 完成；这里只把变更镜像进
  // sessions 数组，避免切页重挂时 ScopeSelector 从旧 kbScope 重建。
  updateSessionKbScope: (id, kbScope) => {
    set((s) => ({
      sessions: s.sessions.map((sess) =>
        sess.id === id ? { ...sess, kbScope } : sess,
      ),
    }));
  },

  sendMessage: async (content: string, scope?: import("../types/index.js").AnalysisScope, mediaIds?: string[], mediaAttachments?: import("../types/index.js").MediaAttachment[]) => {
    const { currentSessionId } = get();
    if (!currentSessionId) { return; }
    const generation = lifecycleGeneration(currentSessionId);
    const isCurrentLifecycle = () => isLifecycleCurrent(currentSessionId, generation);
    // NOTE: No isSending/isStreaming guard — parallel sends are allowed.
    // Each send gets its own assistantId via closure, and SSE events are
    // routed by taskId to the correct message.

    // Optimistically show user message in UI
    const userMessage: MessageInfo = {
      id: `temp-${Date.now()}-${Math.random().toString(36).slice(2, 8)}`,
      role: "user",
      content,
      createdAt: new Date().toISOString(),
      ...(mediaAttachments && mediaAttachments.length > 0 ? { media: mediaAttachments } : {}),
      ...(scope ? { metadata: { scope } } : {}),
    };

    // Each sendMessage call gets a unique assistantId captured in closure.
    // All SSE callbacks route updates to this specific message.
    const assistantId = `stream-${Date.now()}-${Math.random().toString(36).slice(2, 8)}`;
    const assistantMessage: MessageInfo = {
      id: assistantId,
      role: "assistant",
      content: "",
      createdAt: new Date().toISOString(),
      isStreaming: true,
      toolCalls: [],
      events: [],  // v0.9.4+: 交错式推理时间线事件
      queueState: "none",
    };

    // v0.9.4+: 每次 sendMessage 独立 EventTracker，跟踪该 turn 的所有事件
    // （思考段 / 工具调用 / 工具结果 / 正文段 / 推送内容 / 子 Agent）。
    // 通过 onRawEvent 钩子驱动，与现有 onContentDelta 等回调并行运行，
    // 让旧版组件读 content/thinkingContent 字段不受影响。
    const tracker = new EventTracker();

    set((s) => ({
      messages: [...s.messages, userMessage, assistantMessage],
      isSending: true,
      isStreaming: true,
      streamingMessageId: assistantId,
      streamingContent: "",
      streamingThinking: "",
      streamingToolCalls: [],
    }));
    markSendingStart();

    // Helper: update the assistant message for THIS task only
    const updateAssistantMsg = (updater: (m: MessageInfo) => MessageInfo) => {
      set((s) => ({
        messages: s.messages.map((m) => m.id === assistantId ? updater(m) : m),
      }));
    };

    // Track this task's backend taskId (set in onStart)
    let thisTaskId: string | null = null;
    let receivedTerminalEvent = false;
    let sseConn: SSEConnection | undefined;
    let streamCallbacks: AgentStreamCallbacks;

    // Helper: finalize streaming for THIS task
    const finalizeThisTask = (preserveRecovery = false) => {
      if (!isCurrentLifecycle()) { return; }
      if (thisTaskId) {
        deactivateTaskRoute(thisTaskId, preserveRecovery);
        taskIdToInjectedMessageIds.delete(thisTaskId);
      }
      const stillActive = activeStreamingTaskIds.size > 0;
      updateAssistantMsg((m) => ({ ...m, isStreaming: false, runQueue: undefined }));
      if (!stillActive) {
        set({ isStreaming: false, isSending: false, streamingMessageId: null });
      }
    };

    const reconcileStreamEnd = async (allowReconnect: boolean): Promise<void> => {
      if (!isCurrentLifecycle() || receivedTerminalEvent) { return; }
      if (!thisTaskId) {
        set({ error: "任务流中断且未返回任务 ID，请重试" });
        finalizeThisTask();
        return;
      }

      let task: AgentTaskInfo | null;
      try {
        task = await api.getAgentTask(thisTaskId);
      } catch {
        if (!isCurrentLifecycle()) { return; }
        set({ error: "连接中断，任务状态核对失败，请稍后从任务列表恢复" });
        finalizeThisTask(true);
        return;
      }
      if (!isCurrentLifecycle()) { return; }
      if (!task) {
        set({ error: "连接中断且未查询到任务状态，请稍后从任务列表确认" });
        finalizeThisTask(true);
        return;
      }

      if (canResumeTask(task)) {
        if (allowReconnect) {
          if (sseConn) { removeSSEConnection(currentSessionId, sseConn); }
          if (!beginNoProgressRecovery(thisTaskId)) {
            stopAutomaticRecovery(thisTaskId);
            set({ error: NO_PROGRESS_RECOVERY_ERROR });
            finalizeThisTask(true);
            return;
          }
          set({ isStreaming: false, isSending: false, error: null });
          await get().reconnectToRunningTask(thisTaskId);
        } else if (task.status === "awaiting_answer") {
          streamCallbacks.onDone?.(taskDoneData(task));
        } else {
          set({ error: "连接已中断，任务仍在后台运行；完成后结果会自动刷新。" });
          finalizeThisTask(true);
        }
        return;
      }

      streamCallbacks.onDone?.(taskDoneData(task));
    };

    try {
      // Track whether we received any SSE content events or tool events
      let receivedContent = false;
      let receivedAnyEvent = false;
      // Use SSE streaming for real-time output
      const effectiveInput = content || (mediaIds && mediaIds.length > 0 ? " " : content);
      const { abort, promise } = api.runAgentStream(
        currentSessionId,
        effectiveInput,
        undefined,
        streamCallbacks = {
          onStart: (_taskId, _agentType) => {
            if (!isCurrentLifecycle()) { return; }
            receivedAnyEvent = true;
            if (get().error === "上一轮任务正在停止，正在自动重试...") {
              set({ error: null });
            }
            thisTaskId = _taskId;
            activateTaskRoute(_taskId, assistantId);
            // Track in per-session SSE connection map
            const conn = getLatestSSEConnection(currentSessionId);
            if (conn) { conn.taskId = _taskId; }
            try {
              sessionStorage.setItem(`deepanalyze-running-task-${currentSessionId}`, _taskId);
            } catch { /* ignore */ }
            // Stamp taskId on this message
            updateAssistantMsg((m) => ({
              ...m,
              runQueue: undefined,
              metadata: { ...(m.metadata || {}), taskId: _taskId },
            }));
          },
          onBusyRetry: (attempt, nextDelayMs) => {
            if (!isCurrentLifecycle()) { return; }
            logInfo(`[ChatStore] Conversation is busy; retry ${attempt} in ${nextDelayMs}ms`);
            if (get().currentSessionId === currentSessionId) {
              set({ error: "上一轮任务正在停止，正在自动重试..." });
            }
          },
          onRunQueued: (data) => {
            if (!isCurrentLifecycle() || get().currentSessionId !== currentSessionId) { return; }
            updateAssistantMsg((m) => ({
              ...m,
              runQueue: data,
            }));
          },
          onMessageQueued: (_data, taskId) => {
            if (!isCurrentLifecycle() || get().currentSessionId !== currentSessionId) { return; }
            const messageIds = taskIdToInjectedMessageIds.get(taskId) ?? [];
            set((s) => ({
              messages: s.messages.map((message) =>
                messageIds.includes(message.id) && message.queueState !== "failed"
                  ? { ...message, queueState: "queued" as const }
                  : message,
              ),
            }));
          },
          onMessageAccepted: (_data, taskId) => {
            if (!isCurrentLifecycle() || get().currentSessionId !== currentSessionId) { return; }
            const messageIds = taskIdToInjectedMessageIds.get(taskId) ?? [];
            const targetId = [...messageIds].reverse()
              .find((id) => get().messages.some((m) => m.id === id && m.queueState !== "failed"));
            set((s) => ({
              messages: s.messages.map((message) =>
                message.id === targetId
                  ? { ...message, queueState: "accepted" as const }
                  : message,
              ),
            }));
          },
          onContentDelta: (delta) => {
            if (!isCurrentLifecycle()) { return; }
            receivedContent = true;
            watchdog.touch();
            if (!isCurrentLifecycle() || get().currentSessionId !== currentSessionId) { return; }
            // Accumulate directly in the message object
            updateAssistantMsg((m) => ({
              ...m,
              content: (m.content || "") + delta,
            }));
          },
          onContentReset: (_taskId, _turn, reason) => {
            if (!isCurrentLifecycle() || get().currentSessionId !== currentSessionId) { return; }
            // Recovery retry (max_tokens / tool_call truncation) is about to re-stream
            // this turn. Clear the partial content from the failed first attempt so the
            // UI shows only the clean retry output.
            logInfo(`[chat] content_reset (turn ${_turn}, reason: ${reason}) — clearing partial stream content`);
            updateAssistantMsg((m) => ({
              ...m,
              content: "",
            }));
          },
          onThinkingDelta: (delta) => {
            if (!isCurrentLifecycle() || get().currentSessionId !== currentSessionId) { return; }
            updateAssistantMsg((m) => ({
              ...m,
              thinkingContent: (m.thinkingContent || "") + delta,
            }));
          },
          onContent: (contentVal, accumulated) => {
            if (!isCurrentLifecycle()) { return; }
            receivedContent = true;
            if (!isCurrentLifecycle() || get().currentSessionId !== currentSessionId) { return; }
            // Length-based deduplication: only update if accumulated is longer
            set((s) => {
              const msg = s.messages.find((m) => m.id === assistantId);
              if (!msg) { return {}; }
              const candidate = accumulated ?? ((msg.content || "") + contentVal);
              if (candidate.length <= (msg.content || "").length) { return {}; }
              return {
                messages: s.messages.map((m) =>
                  m.id === assistantId ? { ...m, content: candidate } : m,
                ),
              };
            });
          },
          onToolCall: (tc) => {
            if (!isCurrentLifecycle()) { return; }
            receivedAnyEvent = true;
            watchdog.touch();
            if (!isCurrentLifecycle() || get().currentSessionId !== currentSessionId) { return; }
            const toolCall: ToolCallInfo = {
              id: tc.id,
              toolName: tc.toolName,
              input: tc.input,
              status: "running",
            };
            updateAssistantMsg((m) => ({
              ...m,
              toolCalls: [...(m.toolCalls || []), toolCall],
            }));
          },
          onToolResult: (data) => {
            if (!isCurrentLifecycle()) { return; }
            receivedAnyEvent = true;
            watchdog.touch();
            if (!isCurrentLifecycle() || get().currentSessionId !== currentSessionId) { return; }
            updateAssistantMsg((m) => ({
              ...m,
              toolCalls: (m.toolCalls || []).map((tc) =>
                tc.id === data.id ? { ...tc, output: data.output, status: normalizeToolExecutionStatus(data.status) } : tc,
              ),
            }));
          },
          onComplete: (_data) => {
            // Agent completed with final output
          },
          onPushContent: (data) => {
            if (!isCurrentLifecycle() || get().currentSessionId !== currentSessionId) { return; }
            const pushedItem = {
              type: data.type,
              title: data.title,
              data: data.data || "",
              format: data.format,
              timestamp: data.timestamp,
              ...(data.fileName ? { fileName: data.fileName } : {}),
              ...(data.fileSize !== null && data.fileSize !== undefined ? { fileSize: data.fileSize } : {}),
              ...(data.mimeType ? { mimeType: data.mimeType } : {}),
              ...(data.downloadUrl ? { downloadUrl: data.downloadUrl } : {}),
            };
            updateAssistantMsg((m) => ({
              ...m,
              pushedContents: [...(m.pushedContents || []), pushedItem],
            }));
          },
          onTodoUpdate: (data) => {
            if (!isCurrentLifecycle() || get().currentSessionId !== currentSessionId) { return; }
            if (typeof (data as any).todos === "string") {
              try {
                const lines = (data as any).todos as string;
                const parsed: import("../types/index.js").TodoItem[] = [];
                const regex = /[⬜🔄✅]\s+\[([^\]]+)\]\s+(.+?)\s*\((pending|in_progress|completed)\)/g;
                let match;
                while ((match = regex.exec(lines)) !== null) {
                  const id = match[1];
                  const subject = match[2].replace(/\s*—\s*.+$/, '').trim();
                  const status = match[3] as "pending" | "in_progress" | "completed";
                  if (typeof id === "string" && typeof subject === "string" && id && subject) {
                    parsed.push({ id, subject, status });
                  }
                }
                if (parsed.length === 0) { return; }
                const action = (data as any).action as string;
                if (action === "bulk_set" || action === "created" || parsed.length > 1) {
                  set({ todos: parsed });
                } else if (action === "updated" && parsed.length === 1) {
                  const existing = get().todos;
                  const updated = parsed[0];
                  const merged = existing.map((t: import("../types/index.js").TodoItem) =>
                    t.id === updated.id ? { ...t, status: updated.status } : t,
                  );
                  set({ todos: merged });
                }
              } catch {
                // Ignore parse errors
              }
            }
          },
          onAskUser: (data) => {
            if (!isCurrentLifecycle()) { return; }
            addPendingQuestion(currentSessionId, {
              taskId: data.taskId,
              question: data.question,
              options: data.options ?? [],
              ...(data.toolCallId ? { toolCallId: data.toolCallId } : {}),
              ...(data.kind ? { kind: data.kind } : {}),
              ...(data.toolName ? { toolName: data.toolName } : {}),
              ...(data.questions ? { questions: data.questions } : {}),
              ...(data.commandSummary ? { commandSummary: data.commandSummary } : {}),
              ...(data.matchedRules ? { matchedRules: data.matchedRules } : {}),
              ...(data.fileGuardHits ? { fileGuardHits: data.fileGuardHits } : {}),
              ...(data.riskHint ? { riskHint: data.riskHint } : {}),
              ...(data.decision ? { decision: data.decision } : {}),
              ...(data.actions ? { actions: data.actions } : {}),
            });
            markAgentTaskAwaitingAnswer(data.taskId);
          },
          onAskUserAnswered: (data) => {
            if (!isCurrentLifecycle()) { return; }
            removePendingQuestion(currentSessionId, data.taskId, data.toolCallId);
          },
          onError: (data) => {
            if (!isCurrentLifecycle() || get().currentSessionId !== currentSessionId) { return; }
            set({ error: data.error });
          },
          onDone: (data) => {
            if (!isCurrentLifecycle()) { return; }
            receivedTerminalEvent = true;
            if (data.status === "recovering") {
              const recoveringTaskId = thisTaskId ?? data.taskId;
              deactivateTaskRoute(recoveringTaskId, true);
              if (sseConn) { removeSSEConnection(currentSessionId, sseConn); }
              sessionStreamingState.delete(currentSessionId);
              if (!beginNoProgressRecovery(recoveringTaskId)) {
                stopAutomaticRecovery(recoveringTaskId);
                if (get().currentSessionId === currentSessionId) {
                  set({ error: NO_PROGRESS_RECOVERY_ERROR });
                }
                finalizeThisTask(true);
                return;
              }
              if (get().currentSessionId === currentSessionId) {
                set({ isSending: false, isStreaming: false, error: "连接中断，正在核对任务" });
              }
              requestedContinuations.set(recoveringTaskId, currentSessionId);
              setTimeout(() => resumeContinuations(currentSessionId, generation), 1000);
              return;
            }
            clearTaskRecoveryProgress(thisTaskId ?? data.taskId);
            // Clean up task mapping
            if (data.status !== "awaiting_answer") {
              removePendingQuestionsForTask(currentSessionId, thisTaskId ?? data.taskId);
            }
            if (thisTaskId) { deactivateTaskRoute(thisTaskId); }
            if (sseConn) { removeSSEConnection(currentSessionId, sseConn); }
            sessionStreamingState.delete(currentSessionId);

            const isCurrentSession = get().currentSessionId === currentSessionId;

            if (!isCurrentSession) {
              sessionStreamingState.delete(currentSessionId);
              try {
                sessionStorage.removeItem(`deepanalyze-running-task-${currentSessionId}`);
              } catch { /* ignore */ }
              // v0.9.4+: 先把 tracker 的精确 events 合并到缓存（服务端返回的没有 events），
              // 再异步刷新缓存（保证数据最终一致）。同时持久化 events 到后端。
              const finalEvents = tracker.snapshot();
              if (thisTaskId && finalEvents.length > 0) {
                api.saveMessageEvents(currentSessionId, thisTaskId, finalEvents).catch((err) => {
                  logWarn("[ChatStore] Failed to persist timeline events (non-current session):", err);
                });
              }
              api.getMessages(currentSessionId).then((messages) => {
                if (!isCurrentLifecycle()) { return; }
                const mapped = mapMessages(messages);
                const finalized = mapped.map((m) => {
                  const hasAuthoritativeRemoteReplay = Array.isArray(m.metadata?.remoteReplayFrames);
                  if (m.isStreaming) {
                    const result = { ...m, isStreaming: false };
                    // 把 tracker 的 events 合并到对应的 assistant 消息
                    if (!hasAuthoritativeRemoteReplay && result.role === "assistant" && result.metadata?.taskId === thisTaskId && finalEvents.length > 0) {
                      result.events = finalEvents;
                    }
                    return result;
                  }
                  // 即使非 streaming 的也要合并 events
                  if (!hasAuthoritativeRemoteReplay && m.role === "assistant" && m.metadata?.taskId === thisTaskId && finalEvents.length > 0 && (!m.events || m.events.length === 0)) {
                    return { ...m, events: finalEvents };
                  }
                  return m;
                });
                sessionMessagesCache.set(currentSessionId, finalized);
              }).catch(() => {});
              return;
            }

            try {
              sessionStorage.removeItem(`deepanalyze-running-task-${currentSessionId}`);
            } catch { /* ignore */ }

            // Get final content from the message (accumulated via deltas)
            const state = get();
            const currentMsg = state.messages.find((m) => m.id === assistantId);
            // v0.9.4+: 最终回答只取最后一个 turn 的 content（通过 tracker），
            // 不再合并所有 turn 的 text_delta（避免中间推理污染最终回答）。
            // 如果 tracker 没有最终回答（例如纯工具任务），降级到旧的合并 content。
            const trackerFinalAnswer = tracker.getFinalAnswerText();
            const finalContent = data.output || trackerFinalAnswer || currentMsg?.content || "";

            const finalToolCalls = toolsAfterTaskStatus(currentMsg?.toolCalls || [], data.status);

            const reportPayload = (data as { report?: { id: string; title: string; content: string; sourceCount?: number; reportType?: string } }).report;

            // Finalize this message
            set((s) => {
              const updatedMessages = s.messages.map((m) =>
                m.id === assistantId
                  ? {
                      ...m,
                      content: finalContent,
                      isStreaming: false,
                      toolCalls: finalToolCalls,
                      // 最终化 tracker（标记未完成事件为 cancelled）
                      events: tracker.snapshot(),
                    }
                  : m,
              );
              if (s.currentSessionId) {
                sessionMessagesCache.set(s.currentSessionId, updatedMessages);
              }
              const stillActive = activeStreamingTaskIds.size > 0;
              return {
                messages: updatedMessages,
                isStreaming: stillActive,
                isSending: stillActive,
                streamingMessageId: stillActive ? s.streamingMessageId : null,
              };
            });

            // Refresh session list
            get().loadSessions();

            // Attach report data
            if (reportPayload) {
              updateAssistantMsg((m) => ({
                ...m,
                report: {
                  id: reportPayload.id,
                  title: reportPayload.title,
                  content: reportPayload.content,
                  summary: reportPayload.content.slice(0, 200),
                  references: [],
                  entities: [],
                  createdAt: new Date().toISOString(),
                },
              }));
            }

            // Reload messages from server. The canonical EOF recovery above can
            // finish this assistant before the final message write is visible.
            api.getMessages(currentSessionId).then((messages) => {
              if (!isCurrentLifecycle()) { return; }
              const mapped = mapMessages(messages);
              const isStillCurrentSession = get().currentSessionId === currentSessionId;
              const currentMessages = isStillCurrentSession
                ? get().messages
                : sessionMessagesCache.get(currentSessionId) ?? [];
              {
                const merged = mapped.map((serverMsg) => {
                  if (serverMsg.role !== "assistant") { return serverMsg; }
                  const serverTaskId = serverMsg.metadata?.taskId as string | undefined;
                  const existing = serverTaskId
                    ? currentMessages.find((m) => m.metadata?.taskId === serverTaskId)
                    : currentMessages.find((m) => m.id === serverMsg.id);
                  if (!existing) { return serverMsg; }
                  // v0.9.4+: 关键修复——保留流式过程中精确追踪的 events[]。
                  // 服务端持久化的是 legacy 字段（content/thinkingContent/toolCalls），
                  // mapMessages 从这些字段粗糙派生的 events 丢失了 TAOR 循环细节
                  // （比如中间 turn 的 content 被合并、content_start/end 边界丢失）。
                  // 必须优先保留 tracker 在流式过程中累积的精确 events。
                  const result: MessageInfo = { ...serverMsg };
                  const hasAuthoritativeRemoteReplay = Array.isArray(serverMsg.metadata?.remoteReplayFrames);
                  if (!hasAuthoritativeRemoteReplay && existing.events && existing.events.length > 0) {
                    result.events = existing.events;
                  }
                  if (existing.content && existing.content.trim().length > 0
                      && (!serverMsg.content || serverMsg.content.trim().length === 0
                          || existing.content.length >= serverMsg.content.length)) {
                    result.content = existing.content;
                  }
                  if (existing.toolCalls?.length || serverMsg.toolCalls?.length) {
                    result.toolCalls = mergeRefreshedToolCalls(
                      existing.toolCalls || [],
                      serverMsg.toolCalls || [],
                      data.status,
                    );
                  }
                  if (!hasAuthoritativeRemoteReplay && existing.pushedContents && existing.pushedContents.length > 0) {
                    result.pushedContents = existing.pushedContents;
                  }
                  if (existing.isStreaming !== undefined) {
                    result.isStreaming = existing.isStreaming;
                  }
                  return result;
                });
                const terminalTaskId = thisTaskId ?? data.taskId;
                if (!merged.some((message) =>
                  message.role === "assistant" && message.metadata?.taskId === terminalTaskId
                )) {
                  const localAssistant = currentMessages.find((message) =>
                    message.id === assistantId && message.metadata?.taskId === terminalTaskId
                  ) ?? currentMessages.find((message) => message.id === assistantId);
                  if (localAssistant) {
                    merged.push({
                      ...localAssistant,
                      content: finalContent || localAssistant.content,
                      toolCalls: finalToolCalls,
                      events: tracker.snapshot(),
                      isStreaming: false,
                    });
                  }
                }
                sessionMessagesCache.set(currentSessionId, merged);
                if (isStillCurrentSession) {
                  set({ messages: merged });
                }
              }
            }).catch(() => {});

            api.getAgentTasks(currentSessionId).then((tasks) => {
              if (!isCurrentLifecycle()) { return; }
              if (get().currentSessionId === currentSessionId) {
                set({ agentTasks: tasks });
              }
            }).catch(() => {});

            // v0.9.4+: 持久化精确 events[] 到后端，让刷新/切换 session 后仍能展示完整 TAOR 循环。
            // tracker 在流式过程中累积了所有 thinking/content/tool_call/tool_result 事件，
            // 比从 legacy 字段粗糙派生的 events 更精确（保留了段落边界和时序细节）。
            if (thisTaskId) {
              const finalEvents = tracker.snapshot();
              if (finalEvents.length > 0) {
                api.saveMessageEvents(currentSessionId, thisTaskId, finalEvents).catch((err) => {
                  logWarn("[ChatStore] Failed to persist timeline events:", err);
                });
              }
            }

            // Auto-complete remaining todos
            const remainingTodos = get().todos;
            if (data.status === "completed" && remainingTodos.some(t => t.status !== "completed")) {
              set({ todos: remainingTodos.map(t => ({ ...t, status: "completed" as const })) });
            }

            set((s) => ({
              error: data.status === "failed" ? agentFailureMessage(data) : resolveRecoveryNotice(s.error),
            }));
          },
          onWorkflowEvent: (event) => {
            if (!isCurrentLifecycle()) { return; }
            markSendingStart();
            dispatchWorkflowEvent(event as Record<string, any>, {
              subscribe: wsSubscribeWorkflow,
              unsubscribe: wsUnsubscribeWorkflow,
            });
          },
          // v0.9.4+: 时间线事件追踪。onRawEvent 是统一入口，
          // 把所有 SSE 事件（含 start/end 边界、推送分片、子 Agent）喂给 EventTracker，
          // 然后把 tracker.snapshot() 写入 message.events。
          // 与上面的 per-type callback 并行运行，互不影响。
          onRawEvent: (eventName, data, sseId, eventTaskId) => {
            if (!isCurrentLifecycle()) { return; }
            watchdog.touch();
            noteTaskBusinessProgress(eventTaskId ?? thisTaskId, eventName, sseId);
            if (sseId && thisTaskId) {
              const eventTaskId = thisTaskId;
              updateAssistantMsg((m) => ({
                ...m,
                metadata: {
                  ...(m.metadata || {}),
                  firstEventId: typeof m.metadata?.firstEventId === "string"
                    ? m.metadata.firstEventId
                    : sseId,
                  lastEventId: sseId,
                  taskId: eventTaskId,
                },
              }));
            }
            if (!applyAgentEventToTracker(tracker, eventName, data, sseId)) { return; }
            // 写入 message.events（触发 React 重渲染 EventTimeline）
            if (get().currentSessionId === currentSessionId) {
              updateAssistantMsg((m) => ({ ...m, events: tracker.snapshot() }));
            }
          },
        },
        scope,
        mediaIds,
      );

      // Track SSE connection for this session
      sseConn = addSSEConnection(currentSessionId, { abort, taskId: null });

      // SSE timeout fallback
      const sseTimeoutId = setTimeout(() => {
        if (!isCurrentLifecycle()) { return; }
        if (!receivedAnyEvent && activeStreamingTaskIds.has(thisTaskId ?? "")) {
          logWarn("[ChatStore] No SSE content received after 15s, falling back to polling");
          const userMsgCount = get().messages.filter((m) => m.role === "user").length;
          const pollForResult = async (attempts = 0) => {
            if (!isCurrentLifecycle()) { return; }
            if (attempts > 60) {
              finalizeThisTask();
              return;
            }
            try {
              const messages = await api.getMessages(currentSessionId);
              if (!isCurrentLifecycle()) { return; }
              let userMsgIndex = -1;
              let userCount = 0;
              for (let i = 0; i < messages.length; i++) {
                if (messages[i].role === "user") {
                  userCount++;
                  if (userCount === userMsgCount) {
                    userMsgIndex = i;
                    break;
                  }
                }
              }
              const hasAssistantResponse = userMsgIndex >= 0 &&
                messages.some((m, i) => m.role === "assistant" && i > userMsgIndex);
              if (hasAssistantResponse) {
                const mapped = mapMessages(messages);
                sessionMessagesCache.set(currentSessionId, mapped);
                if (!isCurrentLifecycle() || get().currentSessionId !== currentSessionId) { return; }
                // Finalize this specific task
                if (thisTaskId) { deactivateTaskRoute(thisTaskId); }
                updateAssistantMsg((m) => ({ ...m, isStreaming: false }));
                const stillActive = activeStreamingTaskIds.size > 0;
                set({
                  messages: mapped,
                  isStreaming: stillActive,
                  isSending: stillActive,
                  ...(stillActive ? {} : { streamingMessageId: null }),
                });
                api.getAgentTasks(currentSessionId).then((tasks) => {
                  if (get().currentSessionId === currentSessionId) {
                    set({ agentTasks: tasks });
                  }
                }).catch(() => {});
                return;
              }
            } catch {
              // Continue polling
            }
            if (!isCurrentLifecycle() || get().currentSessionId !== currentSessionId) { return; }
            setTimeout(() => pollForResult(attempts + 1), 1000);
          };
          setTimeout(() => pollForResult(), 1000);
        }
      }, 15_000);

      void promise.finally(() => clearTimeout(sseTimeoutId)).catch(() => {});

      await promise;
      if (!isCurrentLifecycle()) { return; }
      await reconcileStreamEnd(true);
    } catch (err) {
      if (!isCurrentLifecycle()) { return; }
      logWarn("[ChatStore] SSE stream ended, reconciling task state:", err);
      await reconcileStreamEnd((err as { name?: string })?.name !== "AbortError");
    }
  },

  clearError: () => set({ error: null }),

  // --- Streaming ---

  startStreaming: (messageId: string) => {
    const assistantMessage: MessageInfo = {
      id: messageId,
      role: "assistant",
      content: "",
      createdAt: new Date().toISOString(),
      isStreaming: true,
      toolCalls: [],
    };
    set((s) => ({
      messages: [...s.messages, assistantMessage],
      isStreaming: true,
      streamingMessageId: messageId,
      streamingContent: "",
      streamingThinking: "",
      streamingToolCalls: [],
      isSending: false,
    }));
  },

  appendStreamContent: (content: string) => {
    set((s) => {
      // No active stream — ignore stale SSE callback
      if (!s.streamingMessageId) { return {}; }
      const newContent = s.streamingContent + content;
      return {
        streamingContent: newContent,
        messages: s.messages.map((m) =>
          m.id === s.streamingMessageId ? { ...m, content: newContent } : m,
        ),
      };
    });
  },

  appendStreamThinking: (content: string) => {
    set((s) => {
      if (!s.streamingMessageId) { return {}; }
      const newThinking = s.streamingThinking + content;
      return {
        streamingThinking: newThinking,
        messages: s.messages.map((m) =>
          m.id === s.streamingMessageId ? { ...m, thinkingContent: newThinking } : m,
        ),
      };
    });
  },

  addStreamToolCall: (toolCall: ToolCallInfo) => {
    set((s) => {
      // No active stream — ignore stale SSE callback
      if (!s.streamingMessageId) { return {}; }
      const newToolCalls = [...s.streamingToolCalls, toolCall];
      return {
        streamingToolCalls: newToolCalls,
        messages: s.messages.map((m) =>
          m.id === s.streamingMessageId ? { ...m, toolCalls: newToolCalls } : m,
        ),
      };
    });
  },

  updateStreamToolResult: (id: string, output: string, status: "completed" | "error" | "unavailable") => {
    set((s) => {
      // No active stream — ignore stale SSE callback
      if (!s.streamingMessageId) { return {}; }
      const newToolCalls = s.streamingToolCalls.map((tc) =>
        tc.id === id ? { ...tc, output, status } : tc,
      );
      return {
        streamingToolCalls: newToolCalls,
        messages: s.messages.map((m) =>
          m.id === s.streamingMessageId ? { ...m, toolCalls: newToolCalls } : m,
        ),
      };
    });
  },

  finishStreaming: (fullContent: string, toolCalls?: ToolCallInfo[]) => {
    set((s) => {
      // No active stream — ignore stale callback
      if (!s.streamingMessageId) { return {}; }
      const updatedMessages = s.messages.map((m) =>
        m.id === s.streamingMessageId
          ? { ...m, content: fullContent, isStreaming: false, runQueue: undefined, toolCalls: toolCalls ?? m.toolCalls }
          : m,
      );
      // Update cache for the current session
      if (s.currentSessionId) {
        sessionMessagesCache.set(s.currentSessionId, updatedMessages);
      }
      // Check if other parallel tasks are still active
      const otherTasksActive = activeStreamingTaskIds.size > 0;
      return {
        isStreaming: otherTasksActive,
        isSending: otherTasksActive,
        streamingMessageId: otherTasksActive ? s.streamingMessageId : null,
        streamingContent: "",
        streamingThinking: "",
        streamingToolCalls: [],
        messages: updatedMessages,
      };
    });
  },

  stopStreaming: () => {
    const { currentSessionId } = get();

    // Cancel ALL backend tasks and abort SSE connections for this session
    if (currentSessionId) {
      advanceLifecycle(currentSessionId);
      const conns = activeSSEConnections.get(currentSessionId);
      if (conns) {
        for (const conn of conns) {
          if (conn.taskId) {
            api.cancelAgentTask(conn.taskId).catch(() => {});
          }
          conn.abort();
        }
        conns.clear();
        activeSSEConnections.delete(currentSessionId);
      }
      sessionStreamingState.delete(currentSessionId);
    }
    // Clear all per-task routing for this session
    clearTaskRoutes();

    // Clear UI state
    set((s) => ({
      isStreaming: false,
      isSending: false,
      streamingMessageId: null,
      streamingContent: "",
      streamingThinking: "",
      streamingToolCalls: [],
      messages: s.messages.map((m) =>
        m.isStreaming
          ? {
              ...m,
              isStreaming: false,
              interruptedByUser: true,
              // 时间线里仍在“运行中”的事件一并收尾为 cancelled，避免中止后仍显示转圈
              events: m.events?.map((e) =>
                e.status === "streaming" ? { ...e, status: "cancelled" as const } : e,
              ),
            }
          : m,
      ),
    }));
  },

  // --- Agent Tasks ---

  loadAgentTasks: async (sessionId: string) => {
    try {
      const tasks = await api.getAgentTasks(sessionId);
      set({ agentTasks: tasks });
    } catch {
      // Silently ignore
    }
  },

  addAgentTask: (task: AgentTaskInfo) => {
    set((s) => ({ agentTasks: [task, ...s.agentTasks] }));
  },

  updateAgentTaskProgress: (taskId: string, progress: number) => {
    set((s) => ({
      agentTasks: s.agentTasks.map((t) =>
        t.id === taskId ? { ...t, progress, status: "running" as const } : t,
      ),
    }));
  },

  completeAgentTask: (taskId: string, output: string) => {
    set((s) => ({
      agentTasks: s.agentTasks.map((t) =>
        t.id === taskId
          ? { ...t, status: "completed" as const, output, completedAt: new Date().toISOString() }
          : t,
      ),
    }));
  },

  failAgentTask: (taskId: string, error: string) => {
    set((s) => ({
      agentTasks: s.agentTasks.map((t) =>
        t.id === taskId
          ? { ...t, status: "failed" as const, error, completedAt: new Date().toISOString() }
          : t,
      ),
    }));
  },

  runAgent: async (input: string, agentType?: string) => {
    const { currentSessionId } = get();
    if (!currentSessionId) { return; }
    // Capture sessionId for closure — used in async callbacks for session guards
    const runAgentSessionId = currentSessionId;
    const generation = lifecycleGeneration(runAgentSessionId);
    const isCurrentLifecycle = () => isLifecycleCurrent(runAgentSessionId, generation);

    const userMessage: MessageInfo = {
      id: `temp-agent-${Date.now()}`,
      role: "user",
      content: input,
      createdAt: new Date().toISOString(),
    };

    set((s) => ({ messages: [...s.messages, userMessage], isSending: true }));
    markSendingStart();

    const assistantId = `stream-agent-${Date.now()}`;
    let thisTaskId: string | null = null;
    let receivedTerminalEvent = false;
    let sseConn: SSEConnection | undefined;
    let streamCallbacks: AgentStreamCallbacks;

    const finalizeInterruptedRun = (message: string, preserveRecovery = false) => {
      if (!isCurrentLifecycle()) { return; }
      if (sseConn) { removeSSEConnection(runAgentSessionId, sseConn); }
      sessionStreamingState.delete(runAgentSessionId);
      if (thisTaskId) { deactivateTaskRoute(thisTaskId, preserveRecovery); }
      if (!isCurrentLifecycle() || get().currentSessionId !== runAgentSessionId) { return; }
      const stillActive = activeStreamingTaskIds.size > 0;
      const state = get();
      if (state.streamingMessageId === assistantId) {
        state.finishStreaming(state.streamingContent, state.streamingToolCalls);
      }
      set((s) => ({
        messages: s.messages.map((m) => m.id === assistantId ? { ...m, isStreaming: false } : m),
        isSending: stillActive,
        isStreaming: stillActive,
        streamingMessageId: stillActive ? s.streamingMessageId : null,
        error: message,
      }));
    };

    const reconcileStreamEnd = async (allowReconnect: boolean): Promise<void> => {
      if (!isCurrentLifecycle() || receivedTerminalEvent) { return; }
      if (sseConn) { removeSSEConnection(runAgentSessionId, sseConn); }
      if (!thisTaskId) {
        finalizeInterruptedRun("任务流中断且未返回任务 ID，请重试");
        return;
      }

      let task: AgentTaskInfo | null;
      try {
        task = await api.getAgentTask(thisTaskId);
      } catch {
        if (!isCurrentLifecycle()) { return; }
        finalizeInterruptedRun("连接中断，任务状态核对失败，请稍后从任务列表恢复", true);
        return;
      }
      if (!isCurrentLifecycle()) { return; }
      if (!task) {
        finalizeInterruptedRun("连接中断且未查询到任务状态，请稍后从任务列表确认", true);
        return;
      }

      if (canResumeTask(task)) {
        if (get().currentSessionId === runAgentSessionId) {
          set((s) => ({
            agentTasks: s.agentTasks.some((item) => item.id === task.id)
              ? s.agentTasks.map((item) => item.id === task.id ? task : item)
              : [task, ...s.agentTasks],
          }));
        }
        if (allowReconnect && get().currentSessionId === runAgentSessionId) {
          if (!beginNoProgressRecovery(thisTaskId)) {
            stopAutomaticRecovery(thisTaskId);
            finalizeInterruptedRun(NO_PROGRESS_RECOVERY_ERROR, true);
            return;
          }
          sessionStreamingState.delete(runAgentSessionId);
          set({ isStreaming: false, isSending: false, error: null });
          await get().reconnectToRunningTask(thisTaskId);
        } else if (task.status === "awaiting_answer") {
          streamCallbacks.onDone?.(taskDoneData(task));
        } else {
          finalizeInterruptedRun("连接已中断，任务仍在后台运行；完成后结果会自动刷新。", true);
        }
        return;
      }

      streamCallbacks.onDone?.(taskDoneData(task));
    };

    try {
      // Create streaming placeholder
      get().startStreaming(assistantId);

      const { abort, promise } = api.runAgentStream(
        currentSessionId,
        input,
        agentType,
        streamCallbacks = {
          onStart: (_taskId, _agentType) => {
            if (!isCurrentLifecycle()) { return; }
            // Track taskId for cancellation
            thisTaskId = _taskId;
            activateTaskRoute(_taskId, assistantId);
            const conn = getLatestSSEConnection(runAgentSessionId);
            if (conn) { conn.taskId = _taskId; }
            try {
              sessionStorage.setItem(`deepanalyze-running-task-${runAgentSessionId}`, _taskId);
            } catch { /* ignore */ }
            set((s) => ({
              messages: s.messages.map((m) =>
                m.id === assistantId
                  ? {
                      ...m,
                      runQueue: undefined,
                      metadata: { ...(m.metadata || {}), taskId: _taskId },
                    }
                  : m,
              ),
            }));
          },
          onRawEvent: (eventName, _data, sseId, eventTaskId) => {
            if (!isCurrentLifecycle()) { return; }
            const rawEventTaskId = eventTaskId ?? thisTaskId;
            noteTaskBusinessProgress(rawEventTaskId, eventName, sseId);
            if (!sseId || !rawEventTaskId) { return; }
            set((s) => ({
              messages: s.messages.map((m) =>
                m.id === assistantId
                  ? {
                      ...m,
                      metadata: {
                        ...(m.metadata || {}),
                        firstEventId: typeof m.metadata?.firstEventId === "string"
                          ? m.metadata.firstEventId
                          : sseId,
                        lastEventId: sseId,
                        taskId: rawEventTaskId,
                      },
                    }
                  : m
              ),
            }));
          },
          onRunQueued: (data) => {
            if (!isCurrentLifecycle() || get().currentSessionId !== runAgentSessionId) { return; }
            set((s) => ({
              messages: s.messages.map((m) =>
                m.id === s.streamingMessageId ? { ...m, runQueue: data } : m,
              ),
            }));
          },
          onContentDelta: (delta) => {
            if (!isCurrentLifecycle() || get().currentSessionId !== runAgentSessionId) { return; }
            watchdog.touch();
            get().appendStreamContent(delta);
          },
          onContentReset: (_taskId, _turn, reason) => {
            if (!isCurrentLifecycle() || get().currentSessionId !== runAgentSessionId) { return; }
            // Recovery retry is about to re-stream this turn — clear partial content.
            logInfo(`[chat] content_reset (turn ${_turn}, reason: ${reason}) — clearing partial stream content`);
            set((s) => ({
              streamingContent: "",
              messages: s.messages.map((m) =>
                m.id === s.streamingMessageId ? { ...m, content: "" } : m,
              ),
            }));
          },
          onThinkingDelta: (delta) => {
            if (!isCurrentLifecycle() || get().currentSessionId !== runAgentSessionId) { return; }
            get().appendStreamThinking(delta);
          },
          onContent: (content, accumulated) => {
            if (!isCurrentLifecycle() || get().currentSessionId !== runAgentSessionId) { return; }
            set((s) => {
              const candidate = accumulated ?? ((s.streamingContent || "") + content);
              if (candidate.length <= (s.streamingContent || "").length) {
                return {};
              }
              return {
                streamingContent: candidate,
                messages: s.messages.map((m) =>
                  m.id === s.streamingMessageId ? { ...m, content: candidate } : m,
                ),
              };
            });
          },
          onToolCall: (tc) => {
            if (!isCurrentLifecycle() || get().currentSessionId !== runAgentSessionId) { return; }
            watchdog.touch();
            get().addStreamToolCall({
              id: tc.id,
              toolName: tc.toolName,
              input: tc.input,
              status: "running",
            });
          },
          onToolResult: (data) => {
            if (!isCurrentLifecycle() || get().currentSessionId !== runAgentSessionId) { return; }
            watchdog.touch();
            get().updateStreamToolResult(data.id, data.output, normalizeToolExecutionStatus(data.status));
          },
          onPushContent: (data) => {
            if (!isCurrentLifecycle() || get().currentSessionId !== runAgentSessionId) { return; }
            const state = get();
            const msgId = state.streamingMessageId;
            if (!msgId) { return; }
            const pushedItem = {
              type: data.type,
              title: data.title,
              data: data.data || "",
              format: data.format,
              timestamp: data.timestamp,
              ...(data.fileName ? { fileName: data.fileName } : {}),
              ...(data.fileSize !== null && data.fileSize !== undefined ? { fileSize: data.fileSize } : {}),
              ...(data.mimeType ? { mimeType: data.mimeType } : {}),
              ...(data.downloadUrl ? { downloadUrl: data.downloadUrl } : {}),
            };
            set((s) => ({
              messages: s.messages.map((m) =>
                m.id === msgId
                  ? { ...m, pushedContents: [...(m.pushedContents || []), pushedItem] }
                  : m
              ),
            }));
          },
          onTodoUpdate: (data) => {
            if (!isCurrentLifecycle() || get().currentSessionId !== runAgentSessionId) { return; }
            if (typeof (data as any).todos === "string") {
              try {
                const lines = (data as any).todos as string;
                const parsed: import("../types/index.js").TodoItem[] = [];
                const regex = /[⬜🔄✅]\s+\[([^\]]+)\]\s+(.+?)\s*\((pending|in_progress|completed)\)/g;
                let match;
                while ((match = regex.exec(lines)) !== null) {
                  const id = match[1];
                  const subject = match[2].replace(/\s*—\s*.+$/, '').trim();
                  const status = match[3] as "pending" | "in_progress" | "completed";
                  // Defensive: ensure all fields are strings to prevent React error #31
                  if (typeof id === "string" && typeof subject === "string" && id && subject) {
                    parsed.push({ id, subject, status });
                  }
                }
                if (parsed.length === 0) { return; }

                const action = (data as any).action as string;
                if (action === "bulk_set" || action === "created" || parsed.length > 1) {
                  set({ todos: parsed });
                } else if (action === "updated" && parsed.length === 1) {
                  const existing = get().todos;
                  const updated = parsed[0];
                  const merged = existing.map((t: import("../types/index.js").TodoItem) =>
                    t.id === updated.id ? { ...t, status: updated.status } : t
                  );
                  set({ todos: merged });
                }
              } catch {
                // Ignore parse errors
              }
            }
          },
          onAskUser: (data) => {
            if (!isCurrentLifecycle()) { return; }
            addPendingQuestion(runAgentSessionId, {
              taskId: data.taskId,
              question: data.question,
              options: data.options ?? [],
              ...(data.toolCallId ? { toolCallId: data.toolCallId } : {}),
              ...(data.kind ? { kind: data.kind } : {}),
              ...(data.toolName ? { toolName: data.toolName } : {}),
              ...(data.questions ? { questions: data.questions } : {}),
              ...(data.commandSummary ? { commandSummary: data.commandSummary } : {}),
              ...(data.matchedRules ? { matchedRules: data.matchedRules } : {}),
              ...(data.fileGuardHits ? { fileGuardHits: data.fileGuardHits } : {}),
              ...(data.riskHint ? { riskHint: data.riskHint } : {}),
              ...(data.decision ? { decision: data.decision } : {}),
              ...(data.actions ? { actions: data.actions } : {}),
            });
            markAgentTaskAwaitingAnswer(data.taskId);
          },
          onAskUserAnswered: (data) => {
            if (!isCurrentLifecycle()) { return; }
            removePendingQuestion(runAgentSessionId, data.taskId, data.toolCallId);
          },
          onError: (data) => {
            if (!isCurrentLifecycle() || get().currentSessionId !== runAgentSessionId) { return; }
            set({ error: data.error });
          },
          onDone: (data) => {
            if (!isCurrentLifecycle()) { return; }
            if (data.status === "recovering") {
              const recoveringTaskId = data.taskId;
              deactivateTaskRoute(recoveringTaskId, true);
              if (sseConn) { removeSSEConnection(runAgentSessionId, sseConn); }
              sessionStreamingState.delete(runAgentSessionId);
              if (!beginNoProgressRecovery(recoveringTaskId)) {
                receivedTerminalEvent = true;
                stopAutomaticRecovery(recoveringTaskId);
                finalizeInterruptedRun(NO_PROGRESS_RECOVERY_ERROR, true);
                return;
              }
              if (get().currentSessionId === runAgentSessionId) {
                set({ isSending: false, isStreaming: false, error: "连接中断，正在核对任务" });
              }
              requestedContinuations.set(recoveringTaskId, runAgentSessionId);
              setTimeout(() => resumeContinuations(runAgentSessionId, generation), 1000);
              return;
            }
            receivedTerminalEvent = true;
            clearTaskRecoveryProgress(data.taskId);
            deactivateTaskRoute(data.taskId);
            // Clean up SSE connection tracking
            if (data.status !== "awaiting_answer") {
              removePendingQuestionsForTask(runAgentSessionId, data.taskId);
            }
            if (sseConn) { removeSSEConnection(runAgentSessionId, sseConn); }
            sessionStreamingState.delete(runAgentSessionId);

            // If user has switched sessions, clean up internal state but don't update UI
            const isCurrentSession = get().currentSessionId === runAgentSessionId;
            if (!isCurrentSession) {
              sessionStreamingState.delete(runAgentSessionId);
              try {
                sessionStorage.removeItem(`deepanalyze-running-task-${runAgentSessionId}`);
              } catch { /* ignore */ }
              api.getMessages(runAgentSessionId).then((messages) => {
                if (!isCurrentLifecycle()) { return; }
                sessionMessagesCache.set(runAgentSessionId, mapMessages(messages));
              }).catch(() => {});
              return;
            }

            const state = get();
            const finalContent = data.output || state.streamingContent;

            const finalToolCalls = toolsAfterTaskStatus(state.streamingToolCalls, data.status);
            state.finishStreaming(finalContent, finalToolCalls);

            // Refresh session list to pick up auto-generated title
            get().loadSessions();

            // Extract report data if present in the done event
            const reportPayload = (data as { report?: { id: string; title: string; content: string; sourceCount?: number; reportType?: string } }).report;
            if (reportPayload) {
              const msgId = state.streamingMessageId;
              set((s) => ({
                messages: s.messages.map((m) =>
                  m.id === msgId
                    ? {
                        ...m,
                        report: {
                          id: reportPayload.id,
                          title: reportPayload.title,
                          content: reportPayload.content,
                          summary: reportPayload.content.slice(0, 200),
                          references: [],
                          entities: [],
                          createdAt: new Date().toISOString(),
                        },
                      }
                    : m
                ),
              }));
            }

            // If still no content, reload from server
            if (!finalContent) {
              api.getMessages(currentSessionId).then((messages) => {
                if (!isCurrentLifecycle()) { return; }
                const mapped = mapMessages(messages);
                sessionMessagesCache.set(currentSessionId, mapped);
                if (get().currentSessionId === runAgentSessionId) {
                  set({ messages: mapped });
                }
              }).catch(() => {});
            }

            api.getAgentTasks(currentSessionId).then((tasks) => {
              if (get().currentSessionId === runAgentSessionId) {
                set({ agentTasks: tasks });
              }
            }).catch(() => {});

            set({ isSending: false });

            // Auto-complete remaining todos when agent finishes
            const remainingTodos2 = get().todos;
            if (data.status === "completed" && remainingTodos2.some(t => t.status !== "completed")) {
              set({ todos: remainingTodos2.map(t => ({ ...t, status: "completed" as const })) });
            }

            set((s) => ({
              error: data.status === "failed" ? agentFailureMessage(data) : resolveRecoveryNotice(s.error),
            }));
          },
          onWorkflowEvent: (event) => {
            if (!isCurrentLifecycle()) { return; }
            // Reset watchdog timer — workflow events indicate the agent is still active
            markSendingStart();
            dispatchWorkflowEvent(event as Record<string, any>, {
              subscribe: wsSubscribeWorkflow,
              unsubscribe: wsUnsubscribeWorkflow,
            });
          },
        },
      );

      // Track SSE connection for this session
      sseConn = addSSEConnection(runAgentSessionId, { abort, taskId: null });

      await promise;
      if (!isCurrentLifecycle()) { return; }
      await reconcileStreamEnd(true);
    } catch (err) {
      if (!isCurrentLifecycle()) { return; }
      logWarn("[ChatStore] SSE stream ended for runAgent, reconciling task state:", err);
      await reconcileStreamEnd((err as { name?: string })?.name !== "AbortError");
    }
  },

  regenerateMessage: (messageId: string) => {
    const state = get();
    const msgIndex = state.messages.findIndex((m) => m.id === messageId);
    if (msgIndex === -1) { return; }

    // Find the user message before this AI message
    let userMsgIndex = msgIndex - 1;
    while (userMsgIndex >= 0 && state.messages[userMsgIndex].role !== "user") {
      userMsgIndex--;
    }
    if (userMsgIndex < 0) { return; }

    const userMsg = state.messages[userMsgIndex];
    const userContent = userMsg.content;

    // Restore original scope and media attachments so the regenerated
    // request matches the original intent (e.g. webSearch-only, KB scope, media).
    const userScope = userMsg.metadata?.scope as import("../types/index.js").AnalysisScope | undefined;
    const userMediaIds = userMsg.media?.map((m) => m.mediaId);
    const userMediaAttachments = userMsg.media;

    // Remove the AI message and everything after it
    set({ messages: state.messages.slice(0, msgIndex) });

    // Re-send the user message through the normal flow
    get().sendMessage(userContent, userScope, userMediaIds, userMediaAttachments);
  },

  cancelAgentTask: async (taskId: string) => {
    try {
      await api.cancelAgentTask(taskId);
      set((s) => ({
        agentTasks: s.agentTasks.map((t) =>
          t.id === taskId ? { ...t, status: "cancelled" as const } : t,
        ),
      }));
    } catch (err) {
      set({ error: String(err) });
    }
  },

  resumeAgentTask: async (taskId: string, answer: string, toolCallId?: string) => {
    const requestKey = JSON.stringify([taskId, toolCallId ?? "", answer.trim()]);
    let idempotencyKey = resumeIdempotencyKeys.get(requestKey);
    if (!idempotencyKey) {
      const crypto = globalThis.crypto;
      // crypto.randomUUID is unavailable in non-secure HTTP contexts.
      idempotencyKey = typeof crypto?.randomUUID === "function"
        ? crypto.randomUUID()
        : `resume-${Date.now()}-${Math.random().toString(36).slice(2)}`;
      resumeIdempotencyKeys.set(requestKey, idempotencyKey);
    }

    try {
      await api.resumeAgentTask(taskId, answer, idempotencyKey, toolCallId);
      resumeIdempotencyKeys.delete(requestKey);
      set((s) => ({
        agentTasks: s.agentTasks.map((task) => task.id === taskId
          ? { ...task, status: "running" as const, resumeState: "resume_in_flight" as const, resumable: false }
          : task),
      }));
      // The taskId and SSE cursor stay unchanged across continuation.
      void get().reconnectToRunningTask(taskId);
    } catch (err) {
      set({ error: String(err) });
      throw err;
    }
  },

  updateTodos: (todos: import("../types/index.js").TodoItem[]) => {
    set({ todos });
  },

  clearTodos: () => {
    set({ todos: [] });
  },

  setPendingQuestion: (q) => {
    const sessionId = get().currentSessionId;
    if (!sessionId) { return; }
    if (!q) {
      clearPendingQuestions(sessionId);
      return;
    }
    addPendingQuestion(sessionId, q);
  },

  answerQuestion: async (taskId, answer, toolCallId) => {
    const sessionId = get().currentSessionId;
    if (!sessionId) { return; }

    const target = toolCallId
      ? get().pendingQuestions.find((q) => q.taskId === taskId && q.toolCallId === toolCallId)
      : get().pendingQuestions.find((q) => q.taskId === taskId);
    const resolvedToolCallId = target?.toolCallId ?? toolCallId;
    const answeringKey = target
      ? answeringQuestionKey(sessionId, target)
      : `${sessionId}\u0001${resolvedToolCallId ?? `${taskId}\u0000${answer}`}`;

    // 先摘弹窗再请求：点“允许”后等一次往返，弹窗会一直悬着（#515）。
    // 请求失败时把同一道题放回待答队列，用户可重试；成功才记已答标记。
    answeringQuestionKeys.add(answeringKey);
    removePendingQuestion(sessionId, taskId, resolvedToolCallId);
    try {
      const task = get().agentTasks.find((item) => item.id === taskId);
      let shouldResume = shouldResumeAnswer(task, target?.kind);

      // A permission request can arrive while the local task card is still in
      // the running state. Otherwise the store entry may never learn that a
      // remote task suspended, so reconcile once with the server before using
      // the legacy /message endpoint.
      if (!shouldResume) {
        try {
          const refreshed = await api.getAgentTask(taskId);
          if (refreshed) {
            set((state) => ({
              agentTasks: state.agentTasks.some((item) => item.id === refreshed.id)
                ? state.agentTasks.map((item) => item.id === refreshed.id ? refreshed : item)
                : [refreshed, ...state.agentTasks],
            }));
            shouldResume = shouldResumeAnswer(refreshed, target?.kind);
          }
        } catch {
          // Keep the local decision when reconciliation is unavailable.
        }
      }

      if (shouldResume) {
        await get().resumeAgentTask(taskId, answer, resolvedToolCallId);
      } else {
        await api.answerAskUser(taskId, answer, resolvedToolCallId);
      }
      answeringQuestionKeys.delete(answeringKey);
      if (target?.question) {
        markQuestionAnswered(taskId, target.question, resolvedToolCallId);
      }
      // A remote awaiting_answer segment closes its SSE stream. Resume only
      // after that segment settles, retaining the remote-only continuation fix.
      requestedContinuations.set(taskId, sessionId);
      if (get().isStreaming) {
        const unsubscribe = useChatStore.subscribe((state) => {
          if (state.currentSessionId !== sessionId || !state.isStreaming) {
            unsubscribe();
            resumeContinuations(sessionId);
          }
        });
      }
      resumeContinuations(sessionId);
    } catch (err) {
      answeringQuestionKeys.delete(answeringKey);
      if (target) {
        addPendingQuestion(sessionId, target);
      }
      set({ error: String(err) });
    }
  },

  cancelQuestion: async (taskId, toolCallId) => {
    await get().answerQuestion(taskId, "拒绝", toolCallId);
  },

  reconnectToRunningTask: async (taskId: string) => {
    const { currentSessionId } = get();
    if (!currentSessionId) { return; }

    // loadSessions() and selectSession() can both discover the same running task
    // immediately after a refresh. The old isStreaming check happens before this
    // async function sets its state, so both calls could subscribe twice and one
    // could abort the other. Gate by taskId synchronously instead.
    if (reconnectingTasks.has(taskId)) { return; }
    reconnectingTasks.add(taskId);
    // A live SSE connection owns the current presentation. Defer this task until
    // that connection settles instead of silently losing its recovery request.
    if (get().isStreaming) {
      if (activeSSEConnections.get(currentSessionId)?.size) {
        requestedContinuations.set(taskId, currentSessionId);
        reconnectingTasks.delete(taskId);
        return;
      }
      // A streaming flag without any live connection is stale (for example
      // after a transport abort). Clear only the dead presentation state and
      // continue recovery; otherwise no later callback can release this guard.
      set((s) => ({
        messages: s.messages.map((message) => message.isStreaming
          ? { ...message, isStreaming: false }
          : message),
        isSending: false,
        isStreaming: false,
        streamingMessageId: null,
      }));
    }

    // Capture sessionId for closure
    const reconnectSessionId = currentSessionId;
    const generation = lifecycleGeneration(reconnectSessionId);
    const isCurrentLifecycle = () => isLifecycleCurrent(reconnectSessionId, generation);
    try {
      sessionStorage.setItem(`deepanalyze-running-task-${reconnectSessionId}`, taskId);
    } catch { /* ignore */ }
    const optimisticMessages = get().messages;
    const findTaskAssistantIndex = (messages: MessageInfo[]) => {
      for (let index = messages.length - 1; index >= 0; index--) {
        const message = messages[index];
        if (message.role === "assistant" && message.metadata?.taskId === taskId) { return index; }
      }
      return -1;
    };
    const findPrecedingUser = (messages: MessageInfo[], assistantIndex: number) =>
      [...messages.slice(0, assistantIndex)].reverse().find((message) => message.role === "user");
    const optimisticAssistantIndex = findTaskAssistantIndex(optimisticMessages);
    const optimisticAssistant = optimisticAssistantIndex >= 0
      ? optimisticMessages[optimisticAssistantIndex]
      : undefined;
    const optimisticUser = optimisticAssistantIndex >= 0
      ? findPrecedingUser(optimisticMessages, optimisticAssistantIndex)
      : undefined;

    // Persistence can briefly lag behind the live stream. Keep the current
    // task's local turn (and its in-memory cursor) until the server has a
    // corresponding assistant row; never replace it with an empty response.
    const preserveCurrentTaskMessages = (serverMessages: MessageInfo[]): MessageInfo[] => {
      const hasTaskAssistant = serverMessages.some((message) =>
        message.role === "assistant" && message.metadata?.taskId === taskId,
      );
      if (hasTaskAssistant) { return serverMessages; }

      const currentMessages = get().messages;
      const currentAssistantIndex = findTaskAssistantIndex(currentMessages);
      const currentAssistant = currentAssistantIndex >= 0
        ? currentMessages[currentAssistantIndex]
        : optimisticAssistant;
      if (!currentAssistant) { return serverMessages; }
      const assistantIndex = currentAssistantIndex >= 0 ? currentAssistantIndex : optimisticAssistantIndex;
      const sourceMessages = currentAssistantIndex >= 0 ? currentMessages : optimisticMessages;
      const currentUser = findPrecedingUser(sourceMessages, assistantIndex)
        ?? optimisticUser;
      const merged = [...serverMessages];
      const appendIfMissing = (localMessage?: MessageInfo) => {
        if (!localMessage) { return; }
        const duplicate = merged.some((message) =>
          message.id === localMessage.id
          || (message.role === localMessage.role && message.content === localMessage.content),
        );
        if (!duplicate) { merged.push(localMessage); }
      };
      appendIfMissing(currentUser);
      appendIfMissing(currentAssistant);
      return merged;
    };

    // Load latest messages from DB to get any partial content
    try {
      const messages = await api.getMessages(currentSessionId);
      if (!isCurrentLifecycle()) {
        reconnectingTasks.delete(taskId);
        return;
      }
      const mapped = preserveCurrentTaskMessages(mapMessages(messages));
      // Guard: user may have switched sessions during the async fetch
      if (get().currentSessionId === reconnectSessionId) {
        set({ messages: mapped });
      }
      sessionMessagesCache.set(reconnectSessionId, mapped);
    } catch {
      // Continue even if message load fails
    }
    if (!isCurrentLifecycle()) {
      reconnectingTasks.delete(taskId);
      return;
    }

    // Sync workflow state from server — recovers workflows whose events
    // were lost during the disconnected period (SSE miss, tab refresh, etc.)
    try {
      const { workflows } = await api.listSessionWorkflows(reconnectSessionId);
      if (!isCurrentLifecycle()) {
        reconnectingTasks.delete(taskId);
        return;
      }
      const wfStore = useWorkflowStore.getState();
      for (const wf of workflows) {
        const isTerminal = wf.status === "completed" || wf.status === "failed" || wf.status === "cancelled";
        const exists = wfStore.activeWorkflows.has(wf.workflowId);
        if (!exists) {
          // Event was lost — rebuild the card so the user sees it.
          // Use real fields from REST (teamName/mode/goal) instead of a
          // placeholder string. After RR1+RR2 fixes, this path is only hit
          // when SSE was completely disconnected; if SSE later reconnects,
          // a real workflow_start event will overwrite this placeholder card.
          wfStore.handleWorkflowStart({
            workflowId: wf.workflowId,
            sessionId: reconnectSessionId,
            teamName: wf.teamName ?? "(后台工作流)",
            mode: wf.mode ?? "unknown",
            agentCount: wf.agentCount ?? 0,
            isPlaceholder: true,
          });
          wsSubscribeWorkflow([wf.workflowId]);
        }
        if (isTerminal) {
          // Workflow already finished — force completion to trigger cleanup
          wfStore.handleWorkflowComplete({
            workflowId: wf.workflowId,
            status: wf.status,
            duration: wf.durationMs ?? 0,
          });
          wsUnsubscribeWorkflow([wf.workflowId]);
        } else if (exists || !exists) {
          // Still running — poll for completion via REST API as a fallback
          // channel (in case SSE/WS events are still lost after reconnection)
          const pollWf = async () => {
            const deadline = Date.now() + 10 * 60 * 1000;
            while (Date.now() < deadline) {
              if (!isCurrentLifecycle() || get().currentSessionId !== reconnectSessionId) { return; }
              await new Promise((r) => setTimeout(r, 5000));
              if (!isCurrentLifecycle()) { return; }
              try {
                const { workflows: pollWfs } = await api.listSessionWorkflows(reconnectSessionId);
                if (!isCurrentLifecycle()) { return; }
                const pollWf = pollWfs.find((w) => w.workflowId === wf.workflowId);
                if (!pollWf) {
                  // Workflow disappeared from server — force cleanup
                  wfStore.clearWorkflow(wf.workflowId);
                  wsUnsubscribeWorkflow([wf.workflowId]);
                  return;
                }
                if (pollWf.status === "completed" || pollWf.status === "failed" || pollWf.status === "cancelled") {
                  wfStore.handleWorkflowComplete({
                    workflowId: pollWf.workflowId,
                    status: pollWf.status,
                    duration: pollWf.durationMs ?? 0,
                  });
                  wsUnsubscribeWorkflow([pollWf.workflowId]);
                  return;
                }
              } catch { /* retry */ }
            }
          };
          pollWf();
        }
      }
    } catch {
      // Best-effort sync — continue with reconnection
    }
    if (!isCurrentLifecycle()) {
      reconnectingTasks.delete(taskId);
      return;
    }

    // Find the assistant message owned by this running task. A reverse search is
    // still used so multi-turn sessions recover the latest message for that task.
    const allMessages = get().messages;
    const existingAssistant = allMessages.length > 0
      ? [...allMessages].reverse().find((m) => m.role === "assistant" && m.metadata?.taskId === taskId)
      : undefined;

    const assistantId = existingAssistant?.id ?? `reconnect-${Date.now()}`;
    // Keep recovery routing for both reused and newly created assistants. A
    // failed status lookup must not strand the task without a retry target.
    activateTaskRoute(taskId, assistantId);

    if (!existingAssistant) {
      // No assistant message at all — create a streaming placeholder
      const assistantMessage: MessageInfo = {
        id: assistantId,
        role: "assistant",
        content: "",
        createdAt: new Date().toISOString(),
        isStreaming: true,
        toolCalls: [],
        metadata: { taskId },
      };
      // Guard: user may have switched sessions during async getMessages
      if (get().currentSessionId !== reconnectSessionId) {
        reconnectingTasks.delete(taskId);
        return;
      }
      set((s) => ({
        messages: [...s.messages, assistantMessage],
        isStreaming: true,
        isSending: true,
        streamingMessageId: assistantId,
        streamingContent: "",
        streamingThinking: "",
        streamingToolCalls: [],
      }));
    } else {
      // Reuse existing assistant message — mark as streaming and restore its content
      const existingContent = existingAssistant.content || "";
      const existingToolCalls = existingAssistant.toolCalls || [];
      // Guard: user may have switched sessions during async getMessages
      if (get().currentSessionId !== reconnectSessionId) {
        reconnectingTasks.delete(taskId);
        return;
      }
      set((s) => ({
        isStreaming: true,
        isSending: true,
        streamingMessageId: assistantId,
        streamingContent: existingContent,
        streamingToolCalls: [...existingToolCalls],
        messages: s.messages.map((m) =>
          m.id === assistantId ? { ...m, isStreaming: true } : m,
        ),
      }));
    }

    let sseConn: SSEConnection | undefined;
    let receivedDone = false;
    let reconnectCallbacks: AgentStreamCallbacks | undefined;
    const releaseReconnect = (message: string) => {
      if (!isCurrentLifecycle()) { return; }
      if (sseConn) { removeSSEConnection(reconnectSessionId, sseConn); }
      sessionStreamingState.delete(reconnectSessionId);
      deactivateTaskRoute(taskId, true);
      try {
        sessionStorage.setItem(`deepanalyze-running-task-${reconnectSessionId}`, taskId);
      } catch { /* ignore */ }
      if (!isCurrentLifecycle() || get().currentSessionId !== reconnectSessionId) { return; }
      set((s) => ({
        messages: s.messages.map((m) => m.id === assistantId
          ? { ...m, isStreaming: false, runQueue: undefined }
          : m),
        isSending: false,
        isStreaming: false,
        streamingMessageId: null,
        streamingContent: "",
        streamingThinking: "",
        streamingToolCalls: [],
        error: message,
      }));
    };
    const reconcileReconnectEnd = async (allowContinuation: boolean): Promise<void> => {
      if (!isCurrentLifecycle() || receivedDone) { return; }
      let task: AgentTaskInfo | null;
      try {
        task = await api.getAgentTask(taskId);
      } catch {
        if (!isCurrentLifecycle()) { return; }
        reconnectEmptyEofAttempts.delete(taskId);
        releaseReconnect("连接中断，任务状态核对失败，请稍后从任务列表恢复");
        return;
      }
      if (!isCurrentLifecycle()) { return; }
      if (!task) {
        reconnectEmptyEofAttempts.delete(taskId);
        releaseReconnect("连接中断且未查询到任务状态，请稍后从任务列表确认");
        return;
      }

      if (get().currentSessionId === reconnectSessionId) {
        set((s) => ({
          agentTasks: s.agentTasks.some((item) => item.id === task.id)
            ? s.agentTasks.map((item) => item.id === task.id ? task : item)
            : [task, ...s.agentTasks],
        }));
      }

      if (task.status === "completed" || task.status === "failed" || task.status === "cancelled" || task.status === "awaiting_answer") {
        reconnectEmptyEofAttempts.delete(taskId);
        const needsQuestionReplay = task.status === "awaiting_answer"
          && !get().pendingQuestions.some((question) => question.taskId === taskId);
        if (!needsQuestionReplay) { reconnectQuestionReplayAttempts.delete(taskId); }
        reconnectCallbacks?.onDone?.(taskDoneData(task));
        if (needsQuestionReplay && allowContinuation && get().currentSessionId === reconnectSessionId) {
          deactivateTaskRoute(taskId, true);
          try {
            sessionStorage.setItem(`deepanalyze-running-task-${reconnectSessionId}`, taskId);
          } catch { /* ignore */ }
          const replayAttempts = reconnectQuestionReplayAttempts.get(taskId) ?? 0;
          if (replayAttempts >= 1) {
            reconnectQuestionReplayAttempts.delete(taskId);
            set({ error: "等待确认的问题暂时无法恢复，请稍后从任务列表重试" });
          } else {
            reconnectQuestionReplayAttempts.set(taskId, replayAttempts + 1);
            requestedContinuations.set(taskId, reconnectSessionId);
          }
        }
        return;
      }

      if (task.status === "running" || task.status === "pending") {
        const attempts = reconnectEmptyEofAttempts.get(taskId) ?? 0;
        if (!allowContinuation || get().currentSessionId !== reconnectSessionId || attempts >= 3) {
          reconnectEmptyEofAttempts.delete(taskId);
          releaseReconnect("连接已中断，任务仍在后台运行；完成后结果会自动刷新。");
          return;
        }
        if (!beginNoProgressRecovery(taskId)) {
          stopAutomaticRecovery(taskId);
          releaseReconnect(NO_PROGRESS_RECOVERY_ERROR);
          return;
        }
        reconnectEmptyEofAttempts.set(taskId, attempts + 1);
        requestedContinuations.set(taskId, reconnectSessionId);
        releaseReconnect("连接中断，正在恢复任务...");
        return;
      }

      reconnectEmptyEofAttempts.delete(taskId);
      releaseReconnect("任务状态暂时无法确认，请稍后从任务列表恢复");
    };
    try {
      // A direct reconnect may not have the task in the local store after a
      // refresh. Resolve its status before choosing a cursor: awaiting_answer
      // needs the ask_user event from full replay, while running tasks resume
      // incrementally. Lookup failures use the reconnect cleanup path below.
      let reconnectTask = get().agentTasks.find((task) => task.id === taskId);
      if (!reconnectTask) {
        reconnectTask = await api.getAgentTask(taskId) ?? undefined;
      }
      if (!isCurrentLifecycle() || get().currentSessionId !== reconnectSessionId) { return; }
      if (existingAssistant && reconnectTask && !get().agentTasks.some((task) => task.id === taskId)) {
        set((s) => ({ agentTasks: [...s.agentTasks, reconnectTask as AgentTaskInfo] }));
      }

      // Prefer a persisted cursor while the task is producing new events. A task
      // waiting for an answer has already emitted its terminal frame for this
      // segment, so an incremental reconnect can contain only that done frame and
      // skip the earlier ask_user event that recreates the permission dialog.
      const taskLastEventId = reconnectTask?.lastEventId;
      const persistedLastEventId = typeof existingAssistant?.metadata?.lastEventId === "string"
        ? existingAssistant.metadata.lastEventId
        : taskLastEventId ?? null;
      const persistedFirstEventId = typeof existingAssistant?.metadata?.firstEventId === "string"
        ? existingAssistant.metadata.firstEventId
        : null;
      const hasAuthoritativeRemoteReplay = Array.isArray(existingAssistant?.metadata?.remoteReplayFrames);
      const hasResumeCursor = !hasAuthoritativeRemoteReplay
        && Boolean(persistedLastEventId)
        && reconnectTask?.status !== "awaiting_answer";
      const reconnectLastEventId = hasResumeCursor ? persistedLastEventId : null;

      const reconnectTracker = new EventTracker();
      if (hasResumeCursor && existingAssistant?.events?.length) {
        reconnectTracker.restore(existingAssistant.events);
      }
      let replayMode: "incremental" | "full" | null = hasResumeCursor ? null : "full";
      let replayModeResolved = !hasResumeCursor;
      let fullReplayRebuilt = !hasResumeCursor;

      const resetFullReplayPresentation = () => {
        reconnectTracker.reset();
        fullReplayRebuilt = true;
        if (!isCurrentLifecycle() || get().currentSessionId !== reconnectSessionId) { return; }
        set((s) => ({
          messages: s.messages.map((m) =>
            m.id === assistantId ? { ...m, events: [], pushedContents: [] } : m,
          ),
        }));
      };
      if (!hasResumeCursor) { resetFullReplayPresentation(); }

      const updateReconnectTimeline = () => {
        if (!isCurrentLifecycle() || get().currentSessionId !== reconnectSessionId) { return; }
        set((s) => ({
          messages: s.messages.map((m) =>
            m.id === assistantId ? { ...m, events: reconnectTracker.snapshot() } : m,
          ),
        }));
      };

      const { abort, promise } = api.reconnectAgentStream(taskId, reconnectCallbacks = {
        onRawEvent: (eventName, data, sseId, eventTaskId) => {
          if (!isCurrentLifecycle()) { return; }
          watchdog.touch();
          if (eventTaskId && eventTaskId !== taskId) { return; }
          if (!replayModeResolved && sseId) {
            replayMode = persistedFirstEventId && sseId === persistedFirstEventId ? "full" : "incremental";
            replayModeResolved = true;
          }
          if (replayMode === "full" && !fullReplayRebuilt) {
            resetFullReplayPresentation();
          }
          if (!applyAgentEventToTracker(reconnectTracker, eventName, data, sseId)) { return; }
          noteTaskBusinessProgress(taskId, eventName, sseId, true);
          reconnectEmptyEofAttempts.delete(taskId);
          updateReconnectTimeline();
        },
        // NOTE: onContentDelta is intentionally NOT handled during reconnection.
        // The SSE event buffer replays ALL historical content_delta events, which
        // would duplicate content already loaded from the DB into streamingContent.
        // Instead, we rely solely on onContent events which carry the full
        // accumulated text and have proper length-based deduplication.
        onContentDelta: undefined,
        onContent: (content, accumulated) => {
          // Guard: skip if user has switched to a different session
          if (!isCurrentLifecycle() || get().currentSessionId !== reconnectSessionId) { return; }
          watchdog.touch();
          set((s) => {
            // During reconnection replay, content events carry historical snapshots.
            // Only accept if the accumulated text is genuinely longer than what we
            // already have (from DB load or previous replay events). This prevents
            // older/shorter snapshots from overwriting newer/longer content.
            const candidate = accumulated ?? ((s.streamingContent || "") + content);
            if (candidate.length <= (s.streamingContent || "").length) {
              return {};
            }
            return {
              streamingContent: candidate,
              messages: s.messages.map((m) =>
                m.id === s.streamingMessageId ? { ...m, content: candidate } : m,
              ),
            };
          });
        },
        onToolCall: (tc) => {
          if (!isCurrentLifecycle() || get().currentSessionId !== reconnectSessionId) { return; }
          watchdog.touch();
          // Deduplicate tool calls during replay — the SSE buffer replays all
          // historical events, so tool calls that were already in the DB-loaded
          // message would be duplicated without this check.
          const state = get();
          const alreadyExists = state.streamingToolCalls.some(
            (existing) => existing.id === tc.id,
          );
          if (!alreadyExists) {
            get().addStreamToolCall({
              id: tc.id,
              toolName: tc.toolName,
              input: tc.input,
              status: "running",
            });
          }
        },
        onToolResult: (data) => {
          if (!isCurrentLifecycle() || get().currentSessionId !== reconnectSessionId) { return; }
          watchdog.touch();
          get().updateStreamToolResult(data.id, data.output, normalizeToolExecutionStatus(data.status));
        },
        onPushContent: (data) => {
          if (!isCurrentLifecycle() || get().currentSessionId !== reconnectSessionId) { return; }
          const state = get();
          const msgId = state.streamingMessageId;
          if (!msgId) { return; }
          const pushedItem = {
            type: data.type,
            title: data.title,
            data: data.data || "",
            format: data.format,
            timestamp: data.timestamp,
            ...(data.fileName ? { fileName: data.fileName } : {}),
            ...(data.fileSize !== null && data.fileSize !== undefined ? { fileSize: data.fileSize } : {}),
            ...(data.mimeType ? { mimeType: data.mimeType } : {}),
            ...(data.downloadUrl ? { downloadUrl: data.downloadUrl } : {}),
          };
          set((s) => ({
            messages: s.messages.map((m) =>
              m.id === msgId
                ? { ...m, pushedContents: [...(m.pushedContents || []), pushedItem] }
                : m
            ),
          }));
        },
        onTodoUpdate: (data) => {
          if (!isCurrentLifecycle() || get().currentSessionId !== reconnectSessionId) { return; }
          if (typeof (data as any).todos === "string") {
            try {
              const lines = (data as any).todos as string;
              const parsed: import("../types/index.js").TodoItem[] = [];
              const regex = /[⬜🔄✅]\s+\[([^\]]+)\]\s+(.+?)\s*\((pending|in_progress|completed)\)/g;
              let match;
              while ((match = regex.exec(lines)) !== null) {
                const id = match[1];
                const subject = match[2].replace(/\s*—\s*.+$/, '').trim();
                const status = match[3] as "pending" | "in_progress" | "completed";
                // Defensive: ensure all fields are strings to prevent React error #31
                if (typeof id === "string" && typeof subject === "string" && id && subject) {
                  parsed.push({ id, subject, status });
                }
              }
              if (parsed.length === 0) { return; }

              const action = (data as any).action as string;
              if (action === "bulk_set" || action === "created" || parsed.length > 1) {
                set({ todos: parsed });
              } else if (action === "updated" && parsed.length === 1) {
                const existing = get().todos;
                const updated = parsed[0];
                const merged = existing.map((t: import("../types/index.js").TodoItem) =>
                  t.id === updated.id ? { ...t, status: updated.status } : t
                );
                set({ todos: merged });
              }
            } catch {
              // Ignore parse errors
            }
          }
        },
        onAskUser: (data) => {
          if (!isCurrentLifecycle()) { return; }
          reconnectQuestionReplayAttempts.delete(data.taskId);
          addPendingQuestion(reconnectSessionId, {
            taskId: data.taskId,
            question: data.question,
            options: data.options ?? [],
            ...(data.toolCallId ? { toolCallId: data.toolCallId } : {}),
            ...(data.kind ? { kind: data.kind } : {}),
            ...(data.toolName ? { toolName: data.toolName } : {}),
            ...(data.questions ? { questions: data.questions } : {}),
            ...(data.commandSummary ? { commandSummary: data.commandSummary } : {}),
            ...(data.matchedRules ? { matchedRules: data.matchedRules } : {}),
            ...(data.fileGuardHits ? { fileGuardHits: data.fileGuardHits } : {}),
            ...(data.riskHint ? { riskHint: data.riskHint } : {}),
            ...(data.decision ? { decision: data.decision } : {}),
            ...(data.actions ? { actions: data.actions } : {}),
          });
          markAgentTaskAwaitingAnswer(data.taskId);
        },
        onAskUserAnswered: (data) => {
          if (!isCurrentLifecycle()) { return; }
          removePendingQuestion(reconnectSessionId, data.taskId, data.toolCallId);
        },
        onError: (data) => {
          if (!isCurrentLifecycle() || get().currentSessionId !== reconnectSessionId) { return; }
          set({ error: data.error });
        },
        onDone: (data) => {
          if (!isCurrentLifecycle()) { return; }
          if (data.status === "recovering") {
            const recoveringTaskId = data.taskId ?? taskId;
            deactivateTaskRoute(recoveringTaskId, true);
            if (sseConn) { removeSSEConnection(reconnectSessionId, sseConn); }
            sessionStreamingState.delete(reconnectSessionId);
            if (!beginNoProgressRecovery(recoveringTaskId)) {
              receivedDone = true;
              stopAutomaticRecovery(recoveringTaskId);
              releaseReconnect(NO_PROGRESS_RECOVERY_ERROR);
              return;
            }
            if (get().currentSessionId === reconnectSessionId) {
              set({ isSending: false, isStreaming: false, error: "连接中断，正在核对任务" });
            }
            requestedContinuations.set(recoveringTaskId, reconnectSessionId);
            setTimeout(() => resumeContinuations(reconnectSessionId, generation), 1000);
            return;
          }
          receivedDone = true;
          clearTaskRecoveryProgress(taskId);
          reconnectEmptyEofAttempts.delete(taskId);
          if (data.status === "completed" || data.status === "failed" || data.status === "cancelled") {
            reconnectQuestionReplayAttempts.delete(taskId);
          }
          deactivateTaskRoute(data.taskId ?? taskId);
          // Clean up SSE connection tracking
          if (data.status !== "awaiting_answer") {
            removePendingQuestionsForTask(reconnectSessionId, data.taskId ?? taskId);
          }
          if (sseConn) { removeSSEConnection(reconnectSessionId, sseConn); }
          sessionStreamingState.delete(reconnectSessionId);

          // If user has switched sessions, clean up internal state but don't update UI
          const isCurrentSession = get().currentSessionId === reconnectSessionId;
          if (!isCurrentSession) {
            try {
              sessionStorage.removeItem(`deepanalyze-running-task-${reconnectSessionId}`);
            } catch { /* ignore */ }
            // Clear streaming state so next switch-back doesn't restore stale isStreaming
            sessionStreamingState.delete(reconnectSessionId);
            api.getMessages(reconnectSessionId).then((messages) => {
              if (!isCurrentLifecycle()) { return; }
              const mapped = mapMessages(messages);
              // Mark any streaming messages as finalized
              const finalized = mapped.map((m) =>
                m.isStreaming ? { ...m, isStreaming: false } : m,
              );
              sessionMessagesCache.set(reconnectSessionId, finalized);
            }).catch(() => {});
            return;
          }

          // Clear the running task from sessionStorage
          try {
            sessionStorage.removeItem(`deepanalyze-running-task-${reconnectSessionId}`);
          } catch { /* ignore */ }

          const finalEvents = reconnectTracker.snapshot();
          if (finalEvents.length > 0) {
            api.saveMessageEvents(reconnectSessionId, taskId, finalEvents).catch((err) => {
              logWarn("[ChatStore] Failed to persist reconnected timeline events:", err);
            });
          }

          const state = get();
          // A terminal task output is the authoritative complete answer. Live
          // deltas remain the fallback for engines that do not include output.
          const finalContent = (data as { output?: string }).output
            || reconnectTracker.getFinalAnswerText()
            || state.streamingContent;

          const finalToolCalls = toolsAfterTaskStatus(state.streamingToolCalls, data.status);

          state.finishStreaming(finalContent, finalToolCalls);

          // Reload messages from server to get the final persisted version
          api.getMessages(reconnectSessionId).then((messages) => {
            if (!isCurrentLifecycle()) { return; }
            const mapped = preserveCurrentTaskMessages(mapMessages(messages));
            const merged = mapped.map((message) => {
              if (message.role !== "assistant" || message.metadata?.taskId !== taskId) {
                return message;
              }
              const hasRemoteReplay = Array.isArray(message.metadata?.remoteReplayFrames);
              return {
                ...message,
                content: finalContent || message.content,
                ...(!hasRemoteReplay && finalEvents.length > 0 ? { events: finalEvents } : {}),
                isStreaming: false,
              };
            });
            sessionMessagesCache.set(reconnectSessionId, merged);
            if (get().currentSessionId === reconnectSessionId) {
              set({ messages: merged });
            }
          }).catch(() => {});

          api.getAgentTasks(reconnectSessionId).then((tasks) => {
            if (!isCurrentLifecycle()) { return; }
            if (get().currentSessionId === reconnectSessionId) {
              set({ agentTasks: tasks });
            }
          }).catch(() => {});

            set((s) => ({
              isSending: false,
              error: data.status === "failed"
                ? agentFailureMessage(data)
                : resolveRecoveryNotice(s.error),
            }));

          // Auto-complete remaining todos when agent finishes
          const remainingTodos3 = get().todos;
          if (data.status === "completed" && remainingTodos3.some(t => t.status !== "completed")) {
            set({ todos: remainingTodos3.map(t => ({ ...t, status: "completed" as const })) });
          }

        },
        onReconnectDone: async () => {
          await reconcileReconnectEnd(true);
        },
        onWorkflowEvent: (event) => {
          // Reset watchdog timer — workflow events indicate the agent is still active
          markSendingStart();
          dispatchWorkflowEvent(event as Record<string, any>, {
            subscribe: wsSubscribeWorkflow,
            unsubscribe: wsUnsubscribeWorkflow,
          });
        },
      }, {
        fullReplay: !hasResumeCursor,
        lastEventId: reconnectLastEventId,
      });

      // Track SSE connection for this session
      sseConn = addSSEConnection(reconnectSessionId, { abort, taskId });

      await promise;
    } catch (err) {
      if (!isCurrentLifecycle()) { return; }
      // Transport failures use the same canonical lookup as an empty EOF.
      logWarn("[ChatStore] Reconnect stream ended:", err);
      if (!reconnectCallbacks) {
        reconnectEmptyEofAttempts.delete(taskId);
        releaseReconnect("连接中断，任务状态核对失败，请稍后从任务列表恢复");
      } else {
        await reconcileReconnectEnd((err as { name?: string })?.name !== "AbortError");
      }
    } finally {
      reconnectingTasks.delete(taskId);
      resumeContinuations(reconnectSessionId, generation);
    }
  },

  // Inject a follow-up message into a currently running agent.
  // v0.9.4+: 中途消息队列。立即在 UI 显示用户消息（带「队列中」徽章），
  // 后端在合适断点（如当前工具完成、当前 turn 结束）采纳为新 turn 的输入。
  injectMessage: async (content: string) => {
    const { currentSessionId } = get();
    if (!currentSessionId) { return; }

    const conn = getLatestSSEConnection(currentSessionId);
    if (!conn?.taskId) {
      // 没有正在运行的任务 → 降级为普通 sendMessage
      logWarn("[ChatStore] injectMessage called without active task, falling back to sendMessage");
      get().sendMessage(content);
      return;
    }

    const userMessageId = `inject-${Date.now()}-${Math.random().toString(36).slice(2, 8)}`;
    const injectedIds = taskIdToInjectedMessageIds.get(conn.taskId) ?? [];
    taskIdToInjectedMessageIds.set(conn.taskId, [...injectedIds, userMessageId]);
    const userMessage: MessageInfo = {
      id: userMessageId,
      role: "user",
      content,
      createdAt: new Date().toISOString(),
      queueState: "queued",
    };
    set((s) => ({
      messages: [...s.messages, userMessage],
    }));

    try {
      const result = await api.injectMessage(conn.taskId, content);
      // 后端当前返回 status='injected'（消息已加入 pendingUserMessages 队列）
      // 未来可增强为 'queued' 或 'accepted' 区分是否立即开始处理
      if (result && typeof result === "object" && "status" in result) {
        const status = (result as { status: string }).status;
        if (status === "accepted") {
          set((s) => ({
            messages: s.messages.map((m) =>
              m.id === userMessageId ? { ...m, queueState: "accepted" as const } : m,
            ),
          }));
        }
        // 'injected' / 'queued' → 保持 queueState: "queued"
      }
    } catch (err) {
      logErrorOutput("[ChatStore] Failed to inject message:", err);
      // 失败时保留消息和失败态，避免用户误以为指令已经被执行。
      taskIdToInjectedMessageIds.set(
        conn.taskId,
        (taskIdToInjectedMessageIds.get(conn.taskId) ?? []).filter((id) => id !== userMessageId),
      );
      set((s) => ({
        messages: s.messages.map((m) =>
          m.id === userMessageId ? { ...m, queueState: "failed" as const } : m,
        ),
      }));
    }
  },
  };
});

// ---------------------------------------------------------------------------
// Workflow WebSocket event dispatching is handled in useWebSocket.ts
// which automatically routes workflow_* events to the workflow store.
