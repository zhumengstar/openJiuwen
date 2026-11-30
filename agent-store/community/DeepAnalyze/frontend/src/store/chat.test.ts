// Copyright 2025-2026 钟河东 <zhonghedong@qq.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { beforeAll, beforeEach, describe, expect, it, vi } from "vitest";
import type { AgentTaskInfo, PendingAskUserQuestion, SessionInfo } from "../types/index.js";

const apiMock = vi.hoisted(() => ({
  listSessions: vi.fn(),
  createSession: vi.fn(),
  getMessages: vi.fn(),
  getAgentTasks: vi.fn(),
  getAgentTask: vi.fn(),
  getSession: vi.fn(),
  answerAskUser: vi.fn(),
  resumeAgentTask: vi.fn(),
  cancelAgentTask: vi.fn(),
  listSessionWorkflows: vi.fn(),
  reconnectAgentStream: vi.fn(),
  runAgentStream: vi.fn(),
  saveMessageEvents: vi.fn(),
}));

vi.mock("../api/client.js", () => ({
  api: apiMock,
}));

let useChatStore: typeof import("./chat.js").useChatStore;

function createStorageStub(): Storage {
  const values = new Map<string, string>();
  return {
    getItem: (key: string) => values.get(key) ?? null,
    setItem: (key: string, value: string) => values.set(key, value),
    removeItem: (key: string) => values.delete(key),
  } as unknown as Storage;
}

function buildSession(id: string): SessionInfo {
  return {
    id,
    title: `Session ${id}`,
    createdAt: "2026-10-20T10:00:00.000Z",
  };
}

function buildAgentTask(id: string, status: AgentTaskInfo["status"] = "running"): AgentTaskInfo {
  return {
    id,
    agentType: "general",
    status,
    input: "synthetic input",
    output: null,
    error: null,
    parentId: null,
    sessionId: null,
    createdAt: "2026-11-11T10:00:00.000Z",
    completedAt: null,
  };
}

function deferred<T>() {
  let resolve!: (value: T) => void;
  let reject!: (reason: unknown) => void;
  const promise = new Promise<T>((resolvePromise, rejectPromise) => {
    resolve = resolvePromise;
    reject = rejectPromise;
  });
  return { promise, resolve, reject };
}

function resetStoreState() {
  useChatStore.setState({
    sessions: [],
    currentSessionId: null,
    messages: [],
    agentTasks: [],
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
    todos: [],
    pendingQuestions: [],
  });
}

describe("chat store session recovery", () => {
  beforeEach(async () => {
    vi.resetModules();
    vi.stubGlobal("localStorage", createStorageStub());
    vi.stubGlobal("sessionStorage", createStorageStub());
    ({ useChatStore } = await import("./chat.js"));
    resetStoreState();
    vi.resetAllMocks();
    apiMock.listSessions.mockImplementation(async () => {
      const currentSessionId = useChatStore.getState().currentSessionId;
      return currentSessionId ? [buildSession(currentSessionId)] : [];
    });
    apiMock.createSession.mockImplementation(async (title?: string) => ({
      ...buildSession("created-session"),
      title: title ?? null,
    }));
    apiMock.getMessages.mockResolvedValue([]);
    apiMock.getAgentTasks.mockResolvedValue([]);
    apiMock.getAgentTask.mockResolvedValue(null);
    apiMock.getSession.mockResolvedValue(null);
    apiMock.answerAskUser.mockResolvedValue({ taskId: "task", status: "answered" });
    apiMock.resumeAgentTask.mockResolvedValue({
      taskId: "task",
      status: "resumed",
      duplicate: false,
      streamUrl: "/api/agents/stream/task",
    });
    apiMock.cancelAgentTask.mockResolvedValue({ taskId: "task", status: "cancelled" });
    apiMock.listSessionWorkflows.mockResolvedValue({ workflows: [] });
    apiMock.reconnectAgentStream.mockResolvedValue(undefined);
    apiMock.runAgentStream.mockResolvedValue(undefined);
    apiMock.saveMessageEvents.mockResolvedValue({
      ok: true,
      messageId: "assistant-1",
      eventsCount: 0,
    });
  });

  it("discards a saved session missing from the backend session list", async () => {
    apiMock.listSessions.mockResolvedValue([buildSession("current-session")]);

    useChatStore.setState({ currentSessionId: "stale-session" });
    await useChatStore.getState().loadSessions();

    const state = useChatStore.getState();
    expect(state.currentSessionId).toBeNull();
    expect(state.messages).toEqual([]);
    expect(state.isSessionLoading).toBe(false);
    expect(state.error).toBeNull();
    expect(state.invalidSessionIds).toContain("stale-session");
    expect(localStorage.getItem("deepanalyze-session")).toBeNull();
    expect(apiMock.getMessages).not.toHaveBeenCalled();
  });

  it("still loads messages for a saved session that exists", async () => {
    apiMock.listSessions.mockResolvedValue([buildSession("current-session")]);
    apiMock.getMessages.mockResolvedValue([]);

    useChatStore.setState({ currentSessionId: "current-session" });
    await useChatStore.getState().loadSessions();

    const state = useChatStore.getState();
    expect(state.currentSessionId).toBe("current-session");
    expect(state.isSessionLoading).toBe(false);
    expect(apiMock.getMessages).toHaveBeenCalledWith("current-session");
  });

  it("clears a previous session error when selecting a completed session", async () => {
    const completedTask = { ...buildAgentTask("completed-task", "completed"), sessionId: "completed-session" };
    apiMock.getAgentTasks.mockResolvedValue([completedTask]);
    useChatStore.setState({
      currentSessionId: "busy-session",
      sessions: [buildSession("busy-session"), buildSession("completed-session")],
      error: "会话忙碌，当前会话正在运行",
    });

    await useChatStore.getState().selectSession("completed-session");

    const state = useChatStore.getState();
    expect(state.currentSessionId).toBe("completed-session");
    expect(state.agentTasks).toEqual([completedTask]);
    expect(state.error).toBeNull();
  });

  it("clears a previous session error after creating a session", async () => {
    useChatStore.setState({
      currentSessionId: "busy-session",
      sessions: [buildSession("busy-session")],
      error: "会话忙碌，当前会话正在运行",
    });

    const sessionId = await useChatStore.getState().createSession();

    expect(sessionId).toBe("created-session");
    expect(useChatStore.getState().currentSessionId).toBe("created-session");
    expect(useChatStore.getState().error).toBeNull();
  });

  it("clears a previous session error when reusing an empty session", async () => {
    const emptySession = { ...buildSession("empty-session"), title: null };
    useChatStore.setState({
      currentSessionId: emptySession.id,
      sessions: [emptySession],
      error: "会话忙碌，当前会话正在运行",
    });

    const sessionId = await useChatStore.getState().createSession();

    expect(sessionId).toBe(emptySession.id);
    expect(apiMock.createSession).not.toHaveBeenCalled();
    expect(useChatStore.getState().error).toBeNull();
  });

  it.each(["loadSessions", "selectSession"] as const)("%s does not let a stale empty response erase a newly started task", async (entry) => {
    const sessionId = `stale-load-session-${entry}`;
    const taskId = `stale-load-task-${entry}`;
    let resolveMessages!: (messages: unknown[]) => void;
    apiMock.listSessions.mockResolvedValue([buildSession(sessionId)]);
    apiMock.getMessages.mockImplementationOnce(() => new Promise((resolve) => {
      resolveMessages = resolve;
    }));
    const reconnectToRunningTask = vi.fn().mockResolvedValue(undefined);
    useChatStore.setState({
      currentSessionId: entry === "loadSessions" ? sessionId : null,
      reconnectToRunningTask,
    });

    const loading = entry === "loadSessions"
      ? useChatStore.getState().loadSessions()
      : useChatStore.getState().selectSession(sessionId);
    await vi.waitFor(() => expect(apiMock.getMessages).toHaveBeenCalledWith(sessionId));
    const localMessages = [
      { id: "stale-load-user", role: "user" as const, content: "new task", createdAt: "2026-11-12T10:00:00.000Z" },
      { id: "stale-load-assistant", role: "assistant" as const, content: "partial", createdAt: "2026-11-12T10:00:01.000Z", isStreaming: true, metadata: { taskId } },
    ];
    useChatStore.setState({ messages: localMessages, isSending: true, isStreaming: true });
    sessionStorage.setItem(`deepanalyze-running-task-${sessionId}`, taskId);
    resolveMessages([]);
    await loading;

    expect(useChatStore.getState().messages).toEqual(localMessages);
    expect(sessionStorage.getItem(`deepanalyze-running-task-${sessionId}`)).toBe(taskId);
    expect(reconnectToRunningTask).toHaveBeenCalledWith(taskId);
  });

  it.each(["loadSessions", "selectSession"] as const)("%s restores questions from an awaiting_answer task after refresh", async (entry) => {
    const sessionId = `waiting-refresh-${entry}`, taskId = `waiting-task-${entry}`;
    apiMock.listSessions.mockResolvedValue([buildSession(sessionId)]);
    apiMock.getMessages.mockResolvedValue([]);
    apiMock.getAgentTasks.mockResolvedValue([{ id: taskId, status: "awaiting_answer" }]);
    apiMock.reconnectAgentStream.mockImplementationOnce((_task, callbacks) => ({
      abort: vi.fn(),
      promise: Promise.resolve().then(() => {
        callbacks.onAskUser({ taskId, question: "Synthetic restored question?", options: ["A"], toolCallId: "refresh-call" });
        callbacks.onDone({ taskId, status: "awaiting_answer" });
        callbacks.onReconnectDone();
      }),
    }));
    useChatStore.setState({ currentSessionId: entry === "loadSessions" ? sessionId : null });
    if (entry === "loadSessions") { await useChatStore.getState().loadSessions(); }
    else { await useChatStore.getState().selectSession(sessionId); }
    await vi.waitFor(() => expect(useChatStore.getState().pendingQuestions).toEqual([
      expect.objectContaining({ taskId, toolCallId: "refresh-call" }),
    ]));
    expect(apiMock.reconnectAgentStream).toHaveBeenCalledWith(taskId, expect.any(Object), expect.any(Object));
  });

  it("replays an awaiting_answer task from the beginning even with a persisted cursor", async () => {
    const sessionId = "waiting-cursor-session";
    const taskId = "waiting-cursor-task";
    apiMock.listSessions.mockResolvedValue([buildSession(sessionId)]);
    apiMock.getMessages.mockResolvedValue([{
      id: "waiting-cursor-assistant",
      role: "assistant",
      content: "",
      createdAt: "2026-11-11T00:00:00.000Z",
      metadata: {
        taskId,
        firstEventId: "waiting-sse-1",
        lastEventId: "waiting-sse-9",
      },
    }]);
    apiMock.getAgentTasks.mockResolvedValue([{ id: taskId, status: "awaiting_answer" }]);
    apiMock.reconnectAgentStream.mockImplementationOnce((_task, callbacks, options) => ({
      abort: vi.fn(),
      promise: Promise.resolve().then(() => {
        if (options.fullReplay) {
          callbacks.onAskUser({
            taskId,
            question: "Synthetic permission restored by full replay?",
            options: ["Allow"],
            toolCallId: "waiting-cursor-call",
          });
        }
        callbacks.onDone({ taskId, status: "awaiting_answer" });
        callbacks.onReconnectDone();
      }),
    }));

    useChatStore.setState({ currentSessionId: sessionId });
    await useChatStore.getState().loadSessions();

    await vi.waitFor(() => expect(useChatStore.getState().pendingQuestions).toEqual([
      expect.objectContaining({ taskId, toolCallId: "waiting-cursor-call" }),
    ]));
    expect(apiMock.reconnectAgentStream).toHaveBeenCalledWith(
      taskId,
      expect.any(Object),
      { fullReplay: true, lastEventId: null },
    );
    expect(apiMock.getAgentTask).not.toHaveBeenCalled();
  });

  it("fetches missing task state and fully replays a direct awaiting_answer reconnect with a persisted cursor", async () => {
    const sessionId = "direct-waiting-session";
    const taskId = "direct-waiting-task";
    apiMock.getMessages.mockResolvedValue([{
      id: "direct-waiting-assistant",
      role: "assistant",
      content: "",
      createdAt: "2026-11-11T00:00:00.000Z",
      metadata: {
        taskId,
        firstEventId: "direct-waiting-sse-1",
        lastEventId: "direct-waiting-sse-9",
      },
    }]);
    apiMock.getAgentTask.mockResolvedValue({ id: taskId, status: "awaiting_answer" });
    apiMock.reconnectAgentStream.mockImplementationOnce((_task, callbacks, options) => ({
      abort: vi.fn(),
      promise: Promise.resolve().then(() => {
        if (options.fullReplay) {
          callbacks.onAskUser({
            taskId,
            question: "Restore this direct permission question?",
            options: ["Allow"],
            toolCallId: "direct-waiting-call",
          });
        }
        callbacks.onDone({ taskId, status: "awaiting_answer" });
      }),
    }));

    useChatStore.setState({ currentSessionId: sessionId, agentTasks: [] });
    await useChatStore.getState().reconnectToRunningTask(taskId);

    expect(apiMock.getAgentTask).toHaveBeenCalledWith(taskId);
    expect(apiMock.reconnectAgentStream).toHaveBeenCalledWith(
      taskId,
      expect.any(Object),
      { fullReplay: true, lastEventId: null },
    );
    expect(useChatStore.getState().pendingQuestions).toEqual([
      expect.objectContaining({ taskId, toolCallId: "direct-waiting-call" }),
    ]);
  });

  it("cleans up a direct reconnect when the missing task status lookup fails", async () => {
    const sessionId = "direct-status-failure-session";
    const taskId = "direct-status-failure-task";
    apiMock.getMessages.mockResolvedValue([{
      id: "direct-status-failure-assistant",
      role: "assistant",
      content: "Existing partial answer",
      createdAt: "2026-11-11T00:00:00.000Z",
      metadata: { taskId, lastEventId: "direct-status-sse-2" },
    }]);
    apiMock.getAgentTask.mockRejectedValueOnce(new Error("Task status unavailable"));

    useChatStore.setState({ currentSessionId: sessionId, agentTasks: [] });
    await useChatStore.getState().reconnectToRunningTask(taskId);

    expect(apiMock.reconnectAgentStream).not.toHaveBeenCalled();
    expect(useChatStore.getState().isStreaming).toBe(false);
    expect(useChatStore.getState().isSending).toBe(false);

    apiMock.getAgentTask.mockResolvedValueOnce({ id: taskId, status: "running" });
    apiMock.reconnectAgentStream.mockImplementationOnce((_task, callbacks) => ({
      abort: vi.fn(),
      promise: Promise.resolve().then(() => {
        callbacks.onDone({ taskId, status: "completed" });
      }),
    }));
    await useChatStore.getState().reconnectToRunningTask(taskId);

    expect(apiMock.getAgentTask).toHaveBeenCalledTimes(2);
    expect(apiMock.reconnectAgentStream).toHaveBeenCalledWith(
      taskId,
      expect.any(Object),
      { fullReplay: false, lastEventId: "direct-status-sse-2" },
    );
  });

  describe.each(["sendMessage", "runAgent", "reconnectToRunningTask"] as const)("%s terminal state", (entry) => {
    it.each(["awaiting_answer", "failed", "cancelled"] as const)("does not claim pending tools or todos completed after %s", async (status) => {
      const sessionId = `terminal-${entry}-${status}`, taskId = `task-${entry}-${status}`;
      const expectedToolStatus = status === "awaiting_answer" ? "running" : "error";
      const persisted = { id: `assistant-${taskId}`, role: "assistant", content: "synthetic result", createdAt: "2026-11-03T00:00:00.000Z", metadata: { taskId }, toolCalls: [{ id: "terminal-call", toolName: "synthetic", status: expectedToolStatus }] };
      apiMock.listSessions.mockResolvedValue([buildSession(sessionId)]);
      apiMock.getMessages.mockResolvedValue([persisted]);
      let callbacks: any, settle!: () => void;
      const stream = (_first: unknown, second: unknown, _third?: unknown, fourth?: unknown) => {
        callbacks = entry === "reconnectToRunningTask" ? second : fourth;
        return { abort: vi.fn(), promise: new Promise<void>(resolve => { settle = resolve; }) };
      };
      if (entry === "reconnectToRunningTask") { apiMock.reconnectAgentStream.mockImplementationOnce(stream); }
      else { apiMock.runAgentStream.mockImplementationOnce(stream); }
      useChatStore.setState({ currentSessionId: sessionId });
      const operation = useChatStore.getState()[entry](entry === "reconnectToRunningTask" ? taskId : "synthetic input");
      await vi.waitFor(() => expect(callbacks).toBeDefined());
      callbacks.onStart?.(taskId, "general");
      callbacks.onToolCall({ id: "terminal-call", toolName: "synthetic", input: {}, status: "running" }, taskId);
      useChatStore.getState().updateTodos([{ id: "pending-todo", subject: "Unfinished", status: "in_progress" }]);
      callbacks.onRawEvent?.("done", { taskId, status }, `done-${taskId}`, taskId);
      callbacks.onDone({ taskId, status });
      const assistant = [...useChatStore.getState().messages].reverse().find(message => message.role === "assistant");
      expect(assistant?.toolCalls?.find(tool => tool.id === "terminal-call")?.status).toBe(expectedToolStatus);
      expect(useChatStore.getState().todos[0].status).toBe("in_progress");
      settle();
      await operation;
    });

    it("explains model content-review failures instead of showing an empty or generic error", async () => {
      const sessionId = `content-review-${entry}`, taskId = `task-content-review-${entry}`;
      apiMock.listSessions.mockResolvedValue([buildSession(sessionId)]);
      let callbacks: any, settle!: () => void;
      const stream = (_first: unknown, second: unknown, _third?: unknown, fourth?: unknown) => {
        callbacks = entry === "reconnectToRunningTask" ? second : fourth;
        return { abort: vi.fn(), promise: new Promise<void>(resolve => { settle = resolve; }) };
      };
      if (entry === "reconnectToRunningTask") { apiMock.reconnectAgentStream.mockImplementationOnce(stream); }
      else { apiMock.runAgentStream.mockImplementationOnce(stream); }
      useChatStore.setState({ currentSessionId: sessionId });
      const operation = useChatStore.getState()[entry](entry === "reconnectToRunningTask" ? taskId : "write a report");
      await vi.waitFor(() => expect(callbacks).toBeDefined());
      callbacks.onStart?.(taskId, "general");
      callbacks.onDone({
        taskId,
        status: "failed",
        output: "",
        error: "Output data may contain inappropriate content",
        code: "data_inspection_failed",
      });

      expect(useChatStore.getState().error).toBe(
        "内容生成被模型安全审核拦截，任务未完成。请调整敏感表述，或联系模型服务管理员核实。",
      );
      settle();
      await operation;
    });
  });

  it("prefers the persisted terminal tool state over a local running card after refresh", async () => {
    const sessionId = "terminal-refresh-session", taskId = "terminal-refresh-task";
    const persisted = {
      id: "assistant-refresh",
      role: "assistant",
      content: "synthetic result",
      createdAt: "2026-11-10T00:00:00.000Z",
      metadata: { taskId },
      toolCalls: [{ id: "write-call", toolName: "write_file", status: "completed", output: "saved" }],
    };
    apiMock.listSessions.mockResolvedValue([buildSession(sessionId)]);
    apiMock.getMessages.mockResolvedValue([persisted]);
    let callbacks: any, settle!: () => void;
    apiMock.runAgentStream.mockImplementationOnce((_first: unknown, _second: unknown, _third: unknown, fourth: unknown) => {
      callbacks = fourth;
      return { abort: vi.fn(), promise: new Promise<void>(resolve => { settle = resolve; }) };
    });
    useChatStore.setState({ currentSessionId: sessionId });
    const operation = useChatStore.getState().sendMessage("synthetic input");
    await vi.waitFor(() => expect(callbacks).toBeDefined());
    callbacks.onStart?.(taskId, "general");
    callbacks.onToolCall({ id: "write-call", toolName: "write_file", input: { path: "report.md" }, status: "running" }, taskId);
    callbacks.onRawEvent?.("done", { taskId, status: "completed" }, "done-refresh", taskId);
    callbacks.onDone({ taskId, status: "completed", output: "synthetic result" });
    settle();
    await operation;
    await vi.waitFor(() => {
      const assistant = [...useChatStore.getState().messages].reverse().find(message => message.role === "assistant");
      expect(assistant?.toolCalls?.find(tool => tool.id === "write-call")).toMatchObject({
        status: "completed",
        input: { path: "report.md" },
        output: "saved",
      });
    });
  });

  it("discards a listed session when loading its messages returns 404", async () => {
    apiMock.listSessions.mockResolvedValue([buildSession("broken-session")]);
    apiMock.getMessages.mockRejectedValue(new Error("API error: 404 Session not found"));

    useChatStore.setState({ currentSessionId: "broken-session" });
    await useChatStore.getState().loadSessions();

    const state = useChatStore.getState();
    expect(state.currentSessionId).toBeNull();
    expect(state.isSessionLoading).toBe(false);
    expect(state.invalidSessionIds).toContain("broken-session");
    expect(localStorage.getItem("deepanalyze-session")).toBeNull();
  });

  it("discards the selected session when messages return 404", async () => {
    useChatStore.setState({ currentSessionId: "current-session", sessions: [buildSession("current-session")] });
    apiMock.getMessages.mockRejectedValue(new Error("API error: 404 Session not found"));

    await useChatStore.getState().selectSession("missing-session");

    const state = useChatStore.getState();
    expect(state.currentSessionId).toBeNull();
    expect(state.messages).toEqual([]);
    expect(state.isSessionLoading).toBe(false);
    expect(state.error).toBeNull();
    expect(state.invalidSessionIds).toContain("missing-session");
    expect(localStorage.getItem("deepanalyze-session")).toBeNull();
  });

  it("keeps the selected session and records non-404 errors", async () => {
    useChatStore.setState({ currentSessionId: "current-session", sessions: [buildSession("current-session")] });
    apiMock.getMessages.mockRejectedValue(new Error("API error: 500 Internal Server Error"));

    await useChatStore.getState().selectSession("missing-session");

    const state = useChatStore.getState();
    expect(state.currentSessionId).toBe("missing-session");
    expect(state.isSessionLoading).toBe(false);
    expect(state.error).toBe("Error: API error: 500 Internal Server Error");
    expect(state.invalidSessionIds).not.toContain("missing-session");
  });

  it("does not overwrite an optimistic scope with stale session metadata", async () => {
    const sessionId = "optimistic-scope-session";
    const staleSession = { ...buildSession(sessionId), kbScope: null };
    let resolveSession!: (session: SessionInfo | null) => void;
    apiMock.getMessages.mockResolvedValue([]);
    apiMock.getSession.mockImplementation(() => new Promise<SessionInfo | null>((resolve) => {
      resolveSession = resolve;
    }));
    useChatStore.setState({
      currentSessionId: "current-session",
      sessions: [buildSession("current-session"), staleSession],
    });

    const selecting = useChatStore.getState().selectSession(sessionId);
    const optimisticScope = JSON.stringify({
      knowledgeBases: [{ kbId: "kb-default", mode: "all" }],
      webSearch: true,
    });
    useChatStore.getState().updateSessionKbScope(sessionId, optimisticScope);
    resolveSession(staleSession);
    await selecting;

    expect(useChatStore.getState().sessions.find((session) => session.id === sessionId)?.kbScope)
      .toBe(optimisticScope);
  });

  it("does not overwrite an optimistic scope with a stale session list", async () => {
    const sessionId = "optimistic-scope-list-session";
    const staleSession = { ...buildSession(sessionId), kbScope: null };
    let resolveSessions!: (sessions: SessionInfo[]) => void;
    apiMock.listSessions.mockImplementation(() => new Promise<SessionInfo[]>((resolve) => {
      resolveSessions = resolve;
    }));
    apiMock.getMessages.mockResolvedValue([]);
    useChatStore.setState({
      currentSessionId: sessionId,
      sessions: [staleSession],
    });

    const loading = useChatStore.getState().loadSessions();
    const optimisticScope = JSON.stringify({
      knowledgeBases: [{ kbId: "kb-default", mode: "all" }],
      webSearch: true,
    });
    useChatStore.getState().updateSessionKbScope(sessionId, optimisticScope);
    resolveSessions([staleSession]);
    await loading;

    expect(useChatStore.getState().sessions.find((session) => session.id === sessionId)?.kbScope)
      .toBe(optimisticScope);
  });

  it("queues ask_user events and replaces the same tool call in place", () => {
    useChatStore.setState({ currentSessionId: "queue-replace-session" });
    const first: PendingAskUserQuestion = {
      taskId: "task-1",
      question: "第一个问题",
      options: ["允许"],
      toolCallId: "call-1",
    };
    const replacement: PendingAskUserQuestion = {
      taskId: "task-1",
      question: "更新后的问题",
      options: ["拒绝"],
      toolCallId: "call-1",
    };

    useChatStore.getState().setPendingQuestion(first);
    useChatStore.getState().setPendingQuestion(replacement);

    expect(useChatStore.getState().pendingQuestions).toEqual([replacement]);
  });

  it("answers only the selected tool call", async () => {
    useChatStore.setState({
      currentSessionId: "queue-answer-session",
      pendingQuestions: [
        { taskId: "task-1", question: "第一个问题", options: [], toolCallId: "call-1" },
        { taskId: "task-1", question: "第二个问题", options: [], toolCallId: "call-2" },
      ],
    });

    await useChatStore.getState().answerQuestion("task-1", "允许", "call-2");

    expect(apiMock.answerAskUser).toHaveBeenCalledWith("task-1", "允许", "call-2");
    expect(useChatStore.getState().pendingQuestions).toEqual([
      { taskId: "task-1", question: "第一个问题", options: [], toolCallId: "call-1" },
    ]);
  });

  it("resumes a permission confirmation immediately even when the local task is still running", async () => {
    useChatStore.setState({
      currentSessionId: "permission-answer-session",
      agentTasks: [buildAgentTask("permission-running-task")],
      pendingQuestions: [{
        taskId: "permission-running-task",
        question: "Allow write_file?",
        options: ["Allow"],
        toolCallId: "permission-call",
        kind: "permission_confirm",
      }],
    });

    await useChatStore.getState().answerQuestion("permission-running-task", "Allow", "permission-call");

    expect(apiMock.resumeAgentTask).toHaveBeenCalledWith(
      "permission-running-task",
      "Allow",
      expect.any(String),
      "permission-call",
    );
    expect(apiMock.answerAskUser).not.toHaveBeenCalled();
  });

  it("ignores a duplicate ask_user event while the permission resume is in flight", async () => {
    let resolveResume!: (value: unknown) => void;
    apiMock.resumeAgentTask.mockImplementationOnce(() => new Promise((resolve) => {
      resolveResume = resolve;
    }));
    const question: PendingAskUserQuestion = {
      taskId: "permission-inflight-task",
      question: "Allow write_file?",
      options: ["Allow"],
      toolCallId: "inflight-call",
      kind: "permission_confirm",
    };
    useChatStore.setState({
      currentSessionId: "permission-inflight-session",
      agentTasks: [buildAgentTask("permission-inflight-task")],
      pendingQuestions: [question],
    });

    const answered = useChatStore.getState().answerQuestion(
      "permission-inflight-task",
      "Allow",
      "inflight-call",
    );
    useChatStore.getState().setPendingQuestion(question);

    expect(useChatStore.getState().pendingQuestions).toHaveLength(0);

    resolveResume({ taskId: "permission-inflight-task", status: "resumed" });
    await answered;

    expect(useChatStore.getState().pendingQuestions).toHaveLength(0);
    expect(apiMock.resumeAgentTask).toHaveBeenCalledTimes(1);
  });

  it("still queues a different permission while another answer is in flight", async () => {
    let resolveResume!: (value: unknown) => void;
    apiMock.resumeAgentTask.mockImplementationOnce(() => new Promise((resolve) => {
      resolveResume = resolve;
    }));
    useChatStore.setState({
      currentSessionId: "permission-parallel-session",
      agentTasks: [buildAgentTask("permission-parallel-task")],
      pendingQuestions: [{
        taskId: "permission-parallel-task",
        question: "Allow first tool?",
        options: ["Allow"],
        toolCallId: "parallel-call-1",
        kind: "permission_confirm",
      }],
    });

    const answered = useChatStore.getState().answerQuestion(
      "permission-parallel-task",
      "Allow",
      "parallel-call-1",
    );
    useChatStore.getState().setPendingQuestion({
      taskId: "permission-parallel-task",
      question: "Allow second tool?",
      options: ["Allow"],
      toolCallId: "parallel-call-2",
      kind: "permission_confirm",
    });

    expect(useChatStore.getState().pendingQuestions).toEqual([
      expect.objectContaining({ toolCallId: "parallel-call-2" }),
    ]);

    resolveResume({ taskId: "permission-parallel-task", status: "resumed" });
    await answered;

    expect(useChatStore.getState().pendingQuestions).toEqual([
      expect.objectContaining({ toolCallId: "parallel-call-2" }),
    ]);
  });

  it("resumes a permission confirmation when the local task is missing", async () => {
    useChatStore.setState({
      currentSessionId: "missing-task-answer-session",
      pendingQuestions: [{
        taskId: "permission-missing-task",
        question: "Allow bash?",
        options: ["Allow"],
        toolCallId: "missing-call",
        kind: "permission_confirm",
      }],
    });

    await useChatStore.getState().answerQuestion("permission-missing-task", "Allow", "missing-call");

    expect(apiMock.resumeAgentTask).toHaveBeenCalledWith(
      "permission-missing-task",
      "Allow",
      expect.any(String),
      "missing-call",
    );
    // The post-resume reconnect may fetch missing task state. That lookup must
    // not gate routing a known permission answer through the resume endpoint.
    expect(apiMock.resumeAgentTask.mock.invocationCallOrder[0])
      .toBeLessThan(apiMock.getAgentTask.mock.invocationCallOrder[0]);
    expect(apiMock.answerAskUser).not.toHaveBeenCalled();
  });

  it("falls back when randomUUID is unavailable in a non-secure context", async () => {
    const originalDescriptor = Object.getOwnPropertyDescriptor(globalThis, "crypto");
    Object.defineProperty(globalThis, "crypto", {
      value: { getRandomValues: globalThis.crypto.getRandomValues },
      configurable: true,
    });

    try {
      await useChatStore.getState().resumeAgentTask("task-insecure-context", "允许", "call-insecure");

      expect(apiMock.resumeAgentTask).toHaveBeenCalledTimes(1);
      const idempotencyKey = apiMock.resumeAgentTask.mock.calls[0][2] as string;
      expect(idempotencyKey).toMatch(/^resume-\d+-[a-z0-9]+$/);
      expect(useChatStore.getState().error).toBeNull();
    } finally {
      Object.defineProperty(globalThis, "crypto", originalDescriptor!);
    }
  });

  it("reconciles ordinary questions once before using the legacy answer endpoint", async () => {
    useChatStore.setState({
      currentSessionId: "ordinary-answer-session",
      agentTasks: [buildAgentTask("ordinary-task")],
      pendingQuestions: [{
        taskId: "ordinary-task",
        question: "Which option?",
        options: ["A", "B"],
        toolCallId: "ordinary-call",
      }],
    });

    await useChatStore.getState().answerQuestion("ordinary-task", "A", "ordinary-call");

    expect(apiMock.getAgentTask).toHaveBeenCalledWith("ordinary-task");
    expect(apiMock.resumeAgentTask).not.toHaveBeenCalled();
    expect(apiMock.answerAskUser).toHaveBeenCalledWith("ordinary-task", "A", "ordinary-call");
  });

  it("keeps a pending question when answering fails", async () => {
    apiMock.answerAskUser.mockRejectedValueOnce(new Error("API error: 503 Engine unavailable"));
    useChatStore.setState({
      currentSessionId: "queue-failure-session",
      pendingQuestions: [
        { taskId: "task-1", question: "是否继续", options: [], toolCallId: "call-1" },
      ],
    });

    await useChatStore.getState().answerQuestion("task-1", "继续", "call-1");

    expect(useChatStore.getState().pendingQuestions).toHaveLength(1);
    expect(useChatStore.getState().error).toBe("Error: API error: 503 Engine unavailable");
  });

  it("routes the answer through resume when the server reports the task awaiting_answer", async () => {
    // The store entry is written at run start and never learns about the
    // suspension; only the server-side reconciliation knows the task became
    // resumable. Clicking 允许 must reach POST /resume, not POST /message.
    apiMock.getAgentTask.mockResolvedValue({
      id: "task-resume-route",
      agentType: "general",
      status: "awaiting_answer",
      resumable: true,
      input: "",
      output: null,
      error: null,
      parentId: null,
      sessionId: "resume-route-session",
      createdAt: "2026-11-10T00:00:00.000Z",
      completedAt: null,
    });
    apiMock.reconnectAgentStream.mockResolvedValue({ abort: vi.fn(), promise: Promise.resolve() });
    useChatStore.setState({
      currentSessionId: "resume-route-session",
      pendingQuestions: [
        { taskId: "task-resume-route", question: "是否允许写入文件？", options: ["允许"], toolCallId: "call-perm-1", kind: "permission_confirm" },
      ],
      agentTasks: [{
        id: "task-resume-route",
        agentType: "general",
        status: "running",
        input: "",
        output: null,
        error: null,
        parentId: null,
        sessionId: "resume-route-session",
        createdAt: "2026-11-10T00:00:00.000Z",
        completedAt: null,
      }],
    });

    await useChatStore.getState().answerQuestion("task-resume-route", "允许", "call-perm-1");

    expect(apiMock.resumeAgentTask).toHaveBeenCalledWith("task-resume-route", "允许", expect.any(String), "call-perm-1");
    expect(apiMock.answerAskUser).not.toHaveBeenCalled();
    expect(useChatStore.getState().pendingQuestions).toHaveLength(0);
  });

  it("resumes without a status refetch once the store marks the task resumable", async () => {
    apiMock.reconnectAgentStream.mockResolvedValue({ abort: vi.fn(), promise: Promise.resolve() });
    useChatStore.setState({
      currentSessionId: "cached-resume-session",
      pendingQuestions: [
        { taskId: "task-resume-cached", question: "是否继续？", options: [], toolCallId: "call-cached-9" },
      ],
      agentTasks: [{
        id: "task-resume-cached",
        agentType: "general",
        status: "awaiting_answer",
        resumable: true,
        input: "",
        output: null,
        error: null,
        parentId: null,
        sessionId: "cached-resume-session",
        createdAt: "2026-11-10T00:00:00.000Z",
        completedAt: null,
      }],
    });

    await useChatStore.getState().answerQuestion("task-resume-cached", "继续", "call-cached-9");

    expect(apiMock.getAgentTask).not.toHaveBeenCalled();
    expect(apiMock.resumeAgentTask).toHaveBeenCalledWith("task-resume-cached", "继续", expect.any(String), "call-cached-9");
    expect(apiMock.answerAskUser).not.toHaveBeenCalled();
  });

  it("keeps the message fallback for tasks the server does not mark resumable", async () => {
    apiMock.getAgentTask.mockResolvedValue({
      id: "task-fallback-local",
      agentType: "general",
      status: "running",
      resumable: false,
      input: "",
      output: null,
      error: null,
      parentId: null,
      sessionId: "local-engine-session",
      createdAt: "2026-11-10T00:00:00.000Z",
      completedAt: null,
    });
    useChatStore.setState({
      currentSessionId: "local-engine-session",
      pendingQuestions: [
        { taskId: "task-fallback-local", question: "是否继续？", options: [], toolCallId: "call-local-3" },
      ],
    });

    await useChatStore.getState().answerQuestion("task-fallback-local", "继续", "call-local-3");

    expect(apiMock.getAgentTask).toHaveBeenCalledWith("task-fallback-local");
    expect(apiMock.answerAskUser).toHaveBeenCalledWith("task-fallback-local", "继续", "call-local-3");
    expect(apiMock.resumeAgentTask).not.toHaveBeenCalled();
  });

  it("keeps a second identical permission question when replaying after refresh", async () => {
    apiMock.getMessages.mockResolvedValue([{
      id: "assistant-permission-replay",
      role: "assistant",
      content: "",
      createdAt: "2026-10-29T10:00:00.000Z",
      metadata: { taskId: "permission-task" },
    }]);
    apiMock.reconnectAgentStream.mockImplementationOnce((_taskId, callbacks) => {
      callbacks?.onAskUser?.({
        taskId: "permission-task",
        question: "是否允许执行 bash？",
        options: ["允许", "拒绝"],
        toolCallId: "call-1",
      });
      callbacks?.onAskUserAnswered?.({
        taskId: "permission-task",
        answer: "允许",
        toolCallId: "call-1",
      });
      callbacks?.onAskUser?.({
        taskId: "permission-task",
        question: "是否允许执行 bash？",
        options: ["允许", "拒绝"],
        toolCallId: "call-2",
      });
      return { abort: vi.fn(), promise: Promise.resolve() };
    });

    useChatStore.setState({ currentSessionId: "permission-replay-session" });
    await useChatStore.getState().reconnectToRunningTask("permission-task");

    expect(useChatStore.getState().pendingQuestions).toEqual([
      expect.objectContaining({ taskId: "permission-task", toolCallId: "call-2" }),
    ]);
  });

  it("preserves remote questions at awaiting_answer and reconnects after answering", async () => {
    let callbacks: any;
    let settleStream!: () => void;
    apiMock.listSessions.mockResolvedValue([buildSession("remote-wait-session")]);
    apiMock.getMessages.mockResolvedValue([{
      id: "remote-wait-assistant", role: "assistant", content: "",
      createdAt: "2026-11-03T00:00:00.000Z", metadata: { taskId: "remote-wait-task" },
    }]);
    apiMock.runAgentStream.mockImplementationOnce((_session, _input, _agent, handlers) => {
      callbacks = handlers;
      return { abort: vi.fn(), promise: new Promise<void>(resolve => { settleStream = resolve; }) };
    });
    apiMock.reconnectAgentStream.mockImplementationOnce((_task, handlers) => {
      handlers.onDone({ taskId: "remote-wait-task", status: "completed" });
      handlers.onReconnectDone();
      return { abort: vi.fn(), promise: Promise.resolve() };
    });
    useChatStore.setState({ currentSessionId: "remote-wait-session" });
    const sent = useChatStore.getState().sendMessage("synthetic question");
    callbacks.onStart("remote-wait-task", "general");
    callbacks.onAskUser({ taskId: "remote-wait-task", question: "Synthetic choice?", options: ["A", "B"], toolCallId: "wait-call" });
    callbacks.onRawEvent("done", { taskId: "remote-wait-task", status: "awaiting_answer" }, "wait-sse-1", "remote-wait-task");
    callbacks.onDone({ taskId: "remote-wait-task", status: "awaiting_answer" });
    expect(useChatStore.getState().pendingQuestions).toHaveLength(1);
    settleStream();
    await sent;
    await useChatStore.getState().answerQuestion("remote-wait-task", "A", "wait-call");
    await vi.waitFor(() => expect(apiMock.reconnectAgentStream).toHaveBeenCalledWith(
      "remote-wait-task", expect.any(Object), expect.any(Object),
    ));
    expect(useChatStore.getState().pendingQuestions).toHaveLength(0);
  });

  it("rejects only the cancelled permission question and preserves other pending questions", async () => {
    useChatStore.setState({
      currentSessionId: "cancel-question-session",
      pendingQuestions: [
        { taskId: "cancel-task", question: "first", options: [], toolCallId: "cancel-1" },
        { taskId: "cancel-task", question: "second", options: [], toolCallId: "cancel-2" },
        { taskId: "other-task", question: "unrelated", options: [], toolCallId: "other-1" },
      ],
    });
    await useChatStore.getState().cancelQuestion("cancel-task", "cancel-1");
    expect(apiMock.answerAskUser).toHaveBeenCalledWith("cancel-task", "拒绝", "cancel-1");
    expect(apiMock.cancelAgentTask).not.toHaveBeenCalled();
    expect(useChatStore.getState().pendingQuestions).toEqual([
      expect.objectContaining({ taskId: "cancel-task", toolCallId: "cancel-2" }),
      expect.objectContaining({ taskId: "other-task" }),
    ]);
  });

  it("retains an early answer continuation until the current reconnect releases its gate", async () => {
    apiMock.getMessages.mockResolvedValue([{
      id: "early-answer-assistant", role: "assistant", content: "",
      createdAt: "2026-11-03T00:00:00.000Z", metadata: { taskId: "early-answer-task" },
    }]);
    let handlers: any;
    let settle!: () => void;
    apiMock.reconnectAgentStream.mockImplementationOnce((_task, callbacks) => {
      handlers = callbacks;
      return { abort: vi.fn(), promise: new Promise<void>(resolve => { settle = resolve; }) };
    }).mockImplementationOnce((_task, callbacks) => {
      callbacks.onDone({ taskId: "early-answer-task", status: "completed" });
      return { abort: vi.fn(), promise: Promise.resolve() };
    });
    useChatStore.setState({ currentSessionId: "early-answer-session" });
    const initial = useChatStore.getState().reconnectToRunningTask("early-answer-task");
    await vi.waitFor(() => expect(handlers).toBeDefined());
    handlers.onAskUser({ taskId: "early-answer-task", question: "Synthetic confirmation?", options: ["A"], toolCallId: "early-call" });
    await useChatStore.getState().answerQuestion("early-answer-task", "A", "early-call");
    handlers.onDone({ taskId: "early-answer-task", status: "awaiting_answer" });
    await Promise.resolve();
    expect(apiMock.reconnectAgentStream).toHaveBeenCalledTimes(1);
    settle();
    await initial;
    await vi.waitFor(() => expect(apiMock.reconnectAgentStream).toHaveBeenCalledTimes(2));
  });

  it.each([
    { status: "completed" as const, output: "恢复后的完整输出" },
    { status: "cancelled" as const, output: "cancelled by user" },
  ])("recovers a $status stream that ends without a terminal event by polling the task", async ({ status, output }) => {
    apiMock.runAgentStream.mockImplementationOnce((
      _sessionId: string,
      _input: string,
      _agentType: string | undefined,
      callbacks: any,
    ) => {
      callbacks.onStart("task-stream-recovered", "general");
      callbacks.onRawEvent("content_delta", { delta: "部分输出" }, "sse-1", "task-stream-recovered");
      return { abort: vi.fn(), promise: Promise.resolve() };
    });
    apiMock.getAgentTask.mockResolvedValueOnce({
      id: "task-stream-recovered",
      status,
      output,
    });

    useChatStore.setState({ currentSessionId: "stream-recovery-session" });
    await useChatStore.getState().sendMessage("触发断流");

    const message = useChatStore.getState().messages.find((m) => m.role === "assistant");
    expect(message?.content).toBe(output);
    expect(message?.isStreaming).toBe(false);
    expect(useChatStore.getState().isStreaming).toBe(false);
    expect(apiMock.getAgentTask).toHaveBeenCalledWith("task-stream-recovered");
    expect(apiMock.saveMessageEvents).toHaveBeenCalledWith(
      "stream-recovery-session",
      "task-stream-recovered",
      expect.any(Array),
    );
  });

  it.each([
    { status: "completed" as const, output: "runAgent 恢复后的完整输出" },
    { status: "cancelled" as const, output: "runAgent cancelled by user" },
  ])("recovers runAgent $status after a normal EOF without a done event", async ({ status, output }) => {
    const taskId = `run-agent-eof-${status}`;
    apiMock.runAgentStream.mockImplementationOnce((_sessionId, _input, _agentType, callbacks) => {
      callbacks.onStart(taskId, "general");
      return { abort: vi.fn(), promise: Promise.resolve() };
    });
    apiMock.getAgentTask.mockResolvedValueOnce({ id: taskId, status, output });

    useChatStore.setState({ currentSessionId: `run-agent-eof-session-${status}` });
    await useChatStore.getState().runAgent("触发 runAgent 空 EOF");

    const assistant = useChatStore.getState().messages.find((message) =>
      message.role === "assistant" && message.metadata?.taskId === taskId
    );
    expect(assistant?.content).toBe(output);
    expect(assistant?.isStreaming).toBe(false);
    expect(useChatStore.getState().isStreaming).toBe(false);
    expect(useChatStore.getState().isSending).toBe(false);
    expect(apiMock.getAgentTask).toHaveBeenCalledTimes(1);
    expect(apiMock.reconnectAgentStream).not.toHaveBeenCalled();
  });

  it.each(["sendMessage", "runAgent"] as const)("%s does not poll again after a terminal done event", async (entry) => {
    const taskId = `normal-done-${entry}`;
    apiMock.runAgentStream.mockImplementationOnce((_sessionId, _input, _agentType, callbacks) => ({
      abort: vi.fn(),
      promise: Promise.resolve().then(() => {
        callbacks.onStart(taskId, "general");
        callbacks.onDone({ taskId, status: "completed", output: "正常完整输出" });
      }),
    }));

    useChatStore.setState({ currentSessionId: `normal-done-session-${entry}` });
    if (entry === "sendMessage") {
      await useChatStore.getState().sendMessage("正常任务");
    } else {
      await useChatStore.getState().runAgent("正常任务");
    }

    expect(apiMock.getAgentTask).not.toHaveBeenCalled();
    expect(apiMock.reconnectAgentStream).not.toHaveBeenCalled();
    expect(useChatStore.getState().messages.find((message) =>
      message.role === "assistant" && message.metadata?.taskId === taskId
    )?.content).toBe("正常完整输出");
  });

  describe.each(["sendMessage", "runAgent"] as const)("%s interrupted stream recovery", (entry) => {
    it.each(["rejected", "empty"] as const)("retains task recovery after a %s status lookup", async (outcome) => {
      const taskId = `${entry}-lookup-${outcome}`;
      const sessionId = `${entry}-lookup-session-${outcome}`;
      apiMock.runAgentStream.mockImplementationOnce((_sessionId, _input, _agentType, callbacks) => {
        callbacks.onStart(taskId, "general");
        return { abort: vi.fn(), promise: Promise.resolve() };
      });
      if (outcome === "rejected") {
        apiMock.getAgentTask.mockRejectedValueOnce(new Error("temporary lookup failure"));
      } else {
        apiMock.getAgentTask.mockResolvedValueOnce(null);
      }
      useChatStore.setState({ currentSessionId: sessionId });

      await useChatStore.getState()[entry]("保留恢复现场");

      const state = useChatStore.getState();
      expect(state.isStreaming).toBe(false);
      expect(state.isSending).toBe(false);
      expect(state.messages.some((message) => message.role === "user" && message.content === "保留恢复现场")).toBe(true);
      expect(state.messages.find((message) => message.metadata?.taskId === taskId)?.isStreaming).toBe(false);
      expect(sessionStorage.getItem(`deepanalyze-running-task-${sessionId}`)).toBe(taskId);
      expect(apiMock.reconnectAgentStream).not.toHaveBeenCalled();

      const nextTaskId = `${taskId}-next`;
      apiMock.runAgentStream.mockImplementationOnce((_sessionId, _input, _agentType, callbacks) => ({
        abort: vi.fn(),
        promise: Promise.resolve().then(() => {
          callbacks.onStart(nextTaskId, "general");
          callbacks.onDone({ taskId: nextTaskId, status: "completed", output: "后续任务完成" });
        }),
      }));
      await useChatStore.getState()[entry]("后续任务");
      expect(useChatStore.getState().isStreaming).toBe(false);
      expect(useChatStore.getState().isSending).toBe(false);
    });
  });

  it("reconnects a running task after a transport interruption without rerunning it", async () => {
    const taskId = "task-transport-reconnected";
    apiMock.runAgentStream.mockImplementationOnce((
      _sessionId: string,
      _input: string,
      _agentType: string | undefined,
      callbacks: any,
    ) => {
      callbacks.onStart(taskId, "general");
      callbacks.onRawEvent("content_delta", { delta: "断网前的部分输出" }, "sse-before-offline", taskId);
      return { abort: vi.fn(), promise: Promise.reject(new Error("ERR_INCOMPLETE_CHUNKED_ENCODING")) };
    });
    apiMock.getAgentTask.mockResolvedValueOnce({ id: taskId, status: "running" });
    apiMock.getMessages.mockResolvedValue([]);
    apiMock.reconnectAgentStream.mockImplementationOnce((_task, callbacks, options) => ({
      abort: vi.fn(),
      promise: Promise.resolve().then(() => {
        expect(options).toEqual({ fullReplay: false, lastEventId: "sse-before-offline" });
        callbacks.onRawEvent("content_delta", { delta: "断网后的完整输出" }, "sse-after-online", taskId);
        callbacks.onDone({ taskId, status: "completed", output: "断网后的完整输出" });
      }),
    }));

    useChatStore.setState({ currentSessionId: "transport-reconnect-session" });
    await useChatStore.getState().sendMessage("触发传输中断");

    expect(apiMock.runAgentStream).toHaveBeenCalledTimes(1);
    expect(apiMock.reconnectAgentStream).toHaveBeenCalledTimes(1);
    expect(apiMock.reconnectAgentStream.mock.calls[0][0]).toBe(taskId);
    const assistants = useChatStore.getState().messages.filter((message) => message.role === "assistant");
    expect(assistants).toHaveLength(1);
    expect(assistants[0].metadata?.taskId).toBe(taskId);
    expect(assistants[0].content).toBe("断网后的完整输出");
    expect(assistants[0].isStreaming).toBe(false);
    expect(useChatStore.getState().isStreaming).toBe(false);
  });

  it("reconnects runAgent after a transport interruption using the same task and assistant", async () => {
    const taskId = "task-run-agent-transport-reconnected";
    apiMock.runAgentStream.mockImplementationOnce((
      _sessionId: string,
      _input: string,
      _agentType: string | undefined,
      callbacks: any,
    ) => {
      callbacks.onStart(taskId, "general");
      callbacks.onRawEvent("content_delta", { delta: "runAgent 断网前的部分输出" }, "run-agent-sse-before-offline", taskId);
      return { abort: vi.fn(), promise: Promise.reject(new Error("ERR_INCOMPLETE_CHUNKED_ENCODING")) };
    });
    apiMock.getAgentTask.mockResolvedValueOnce({ id: taskId, status: "running" });
    apiMock.getMessages.mockResolvedValue([]);
    apiMock.reconnectAgentStream.mockImplementationOnce((_task, callbacks, options) => ({
      abort: vi.fn(),
      promise: Promise.resolve().then(() => {
        expect(options).toEqual({ fullReplay: false, lastEventId: "run-agent-sse-before-offline" });
        callbacks.onRawEvent("content_delta", { delta: "runAgent 断网后的完整输出" }, "run-agent-sse-after-online", taskId);
        callbacks.onDone({ taskId, status: "completed", output: "runAgent 断网后的完整输出" });
      }),
    }));

    useChatStore.setState({ currentSessionId: "run-agent-transport-reconnect-session" });
    await useChatStore.getState().runAgent("触发 runAgent 传输中断");

    expect(apiMock.runAgentStream).toHaveBeenCalledTimes(1);
    expect(apiMock.reconnectAgentStream).toHaveBeenCalledTimes(1);
    expect(apiMock.reconnectAgentStream.mock.calls[0][0]).toBe(taskId);
    const assistants = useChatStore.getState().messages.filter((message) => message.role === "assistant");
    expect(assistants).toHaveLength(1);
    expect(assistants[0].metadata?.taskId).toBe(taskId);
    expect(assistants[0].content).toBe("runAgent 断网后的完整输出");
    expect(assistants[0].isStreaming).toBe(false);
    expect(useChatStore.getState().isStreaming).toBe(false);
  });

  it.each(["completed", "cancelled"] as const)("reconciles a reconnect empty EOF to %s", async (status) => {
    const taskId = `reconnect-empty-eof-${status}`;
    const output = status === "completed" ? "空 EOF 后恢复的回答" : "cancelled by user";
    apiMock.getAgentTask.mockResolvedValueOnce({ id: taskId, status, output });
    apiMock.reconnectAgentStream.mockImplementationOnce((_task, callbacks) => ({
      abort: vi.fn(),
      promise: Promise.resolve().then(() => callbacks.onReconnectDone()),
    }));
    useChatStore.setState({
      currentSessionId: `reconnect-empty-eof-session-${status}`,
      agentTasks: [buildAgentTask(taskId, "running")],
    });

    await useChatStore.getState().reconnectToRunningTask(taskId);

    expect(apiMock.reconnectAgentStream).toHaveBeenCalledTimes(1);
    expect(apiMock.getAgentTask).toHaveBeenCalledTimes(1);
    expect(useChatStore.getState().messages.find((message) =>
      message.role === "assistant" && message.metadata?.taskId === taskId
    )?.content).toBe(output);
    expect(useChatStore.getState().isStreaming).toBe(false);
    expect(useChatStore.getState().isSending).toBe(false);
  });

  it("stops after three empty-EOF continuations and retains manual recovery information", async () => {
    const taskId = "reconnect-empty-eof-bounded";
    const sessionId = "reconnect-empty-eof-bounded-session";
    apiMock.getAgentTask.mockResolvedValue({ id: taskId, status: "running" });
    apiMock.reconnectAgentStream.mockImplementation((_task, callbacks) => ({
      abort: vi.fn(),
      promise: Promise.resolve().then(() => callbacks.onReconnectDone()),
    }));
    useChatStore.setState({
      currentSessionId: sessionId,
      agentTasks: [buildAgentTask(taskId, "running")],
    });

    await useChatStore.getState().reconnectToRunningTask(taskId);
    await vi.waitFor(() => expect(apiMock.reconnectAgentStream).toHaveBeenCalledTimes(4));
    await vi.waitFor(() => expect(useChatStore.getState().error).toBe("连接已中断，任务仍在后台运行；完成后结果会自动刷新。"));
    await new Promise((resolve) => setTimeout(resolve, 0));

    expect(apiMock.reconnectAgentStream).toHaveBeenCalledTimes(4);
    expect(apiMock.getAgentTask).toHaveBeenCalledTimes(4);
    expect(useChatStore.getState().isStreaming).toBe(false);
    expect(useChatStore.getState().isSending).toBe(false);
    expect(sessionStorage.getItem(`deepanalyze-running-task-${sessionId}`)).toBe(taskId);
    expect(useChatStore.getState().messages.find((message) => message.metadata?.taskId === taskId)?.isStreaming).toBe(false);
  });

  it.each(["completed", "cancelled"] as const)("clears the background recovery notice when a reconnect ends as %s", async (status) => {
    const taskId = `reconnect-recovery-notice-${status}`;
    const sessionId = `reconnect-recovery-notice-${status}-session`;
    apiMock.getAgentTask
      .mockResolvedValueOnce({ id: taskId, status: "running" })
      .mockResolvedValueOnce({ id: taskId, status, output: status === "completed" ? "最终回答" : "" });
    apiMock.reconnectAgentStream.mockImplementation((_task, callbacks) => ({
      abort: vi.fn(),
      promise: Promise.resolve().then(() => callbacks.onReconnectDone()),
    }));
    useChatStore.setState({
      currentSessionId: sessionId,
      agentTasks: [buildAgentTask(taskId, "running")],
    });

    await useChatStore.getState().reconnectToRunningTask(taskId);
    await vi.waitFor(() => expect(useChatStore.getState().error).toBe("连接中断，正在恢复任务..."));

    await useChatStore.getState().reconnectToRunningTask(taskId);
    await vi.waitFor(() => expect(useChatStore.getState().error).toBeNull());
    expect(useChatStore.getState().isStreaming).toBe(false);
    expect(useChatStore.getState().isSending).toBe(false);
  });

  it("resets the empty-EOF retry budget after a valid replay event", async () => {
    const taskId = "reconnect-valid-event-resets-budget";
    let connections = 0;
    apiMock.getAgentTask.mockResolvedValue({ id: taskId, status: "running" });
    apiMock.reconnectAgentStream.mockImplementation((_task, callbacks) => {
      const connection = ++connections;
      return {
        abort: vi.fn(),
        promise: Promise.resolve().then(async () => {
          if (connection === 3) {
            callbacks.onRawEvent("content_delta", { delta: "新的有效输出" }, "valid-event-after-eof", taskId);
            callbacks.onContent("新的有效输出", "新的有效输出", taskId);
          }
          if (connection === 5) {
            callbacks.onDone({ taskId, status: "completed", output: "有效事件后的最终回答" });
          }
          await callbacks.onReconnectDone();
        }),
      };
    });
    useChatStore.setState({
      currentSessionId: "reconnect-valid-event-session",
      agentTasks: [buildAgentTask(taskId, "running")],
    });

    await useChatStore.getState().reconnectToRunningTask(taskId);
    await vi.waitFor(() => expect(apiMock.reconnectAgentStream).toHaveBeenCalledTimes(5));
    await vi.waitFor(() => expect(useChatStore.getState().messages.find((message) =>
      message.metadata?.taskId === taskId
    )?.content).toBe("有效事件后的最终回答"));

    expect(apiMock.getAgentTask).toHaveBeenCalledTimes(4);
    expect(useChatStore.getState().isStreaming).toBe(false);
  });

  it("releases the UI but retains recovery information when the EOF status lookup fails", async () => {
    const taskId = "reconnect-eof-lookup-failed";
    const sessionId = "reconnect-eof-lookup-failed-session";
    apiMock.getAgentTask.mockRejectedValueOnce(new Error("temporary lookup failure"));
    apiMock.reconnectAgentStream.mockImplementationOnce((_task, callbacks) => ({
      abort: vi.fn(),
      promise: Promise.resolve().then(() => callbacks.onReconnectDone()),
    }));
    useChatStore.setState({
      currentSessionId: sessionId,
      agentTasks: [buildAgentTask(taskId, "running")],
    });

    await useChatStore.getState().reconnectToRunningTask(taskId);

    expect(useChatStore.getState().isStreaming).toBe(false);
    expect(useChatStore.getState().isSending).toBe(false);
    expect(useChatStore.getState().error).toBe("连接中断，任务状态核对失败，请稍后从任务列表恢复");
    expect(sessionStorage.getItem(`deepanalyze-running-task-${sessionId}`)).toBe(taskId);
    expect(useChatStore.getState().messages.find((message) => message.metadata?.taskId === taskId)?.isStreaming).toBe(false);
  });

  it("preserves the current user and assistant across empty reconnect snapshots without duplicates", async () => {
    const taskId = "reconnect-empty-snapshot-task";
    const sessionId = "reconnect-empty-snapshot-session";
    const user = {
      id: "reconnect-empty-snapshot-user",
      role: "user" as const,
      content: "保留本轮提问",
      createdAt: "2026-11-12T10:00:00.000Z",
    };
    const assistant = {
      id: "reconnect-empty-snapshot-assistant",
      role: "assistant" as const,
      content: "保留部分回答",
      createdAt: "2026-11-12T10:00:01.000Z",
      isStreaming: true,
      metadata: { taskId, lastEventId: "empty-snapshot-sse-2" },
    };
    apiMock.getMessages
      .mockResolvedValueOnce([])
      .mockResolvedValueOnce([{ ...user, id: "persisted-empty-snapshot-user" }]);
    apiMock.getAgentTask.mockRejectedValue(new Error("temporary lookup failure"));
    useChatStore.setState({ currentSessionId: sessionId, messages: [user, assistant] });

    await useChatStore.getState().reconnectToRunningTask(taskId);
    expect(useChatStore.getState().messages.filter((message) =>
      message.role === "user" && message.content === user.content
    )).toHaveLength(1);
    expect(useChatStore.getState().messages.find((message) =>
      message.metadata?.taskId === taskId
    )?.content).toBe(assistant.content);

    await useChatStore.getState().reconnectToRunningTask(taskId);

    const state = useChatStore.getState();
    expect(state.messages.filter((message) => message.role === "user" && message.content === user.content)).toHaveLength(1);
    expect(state.messages.filter((message) => message.role === "assistant" && message.metadata?.taskId === taskId)).toHaveLength(1);
    expect(state.messages.find((message) => message.metadata?.taskId === taskId)?.content).toBe(assistant.content);
    expect(state.isStreaming).toBe(false);
    expect(state.isSending).toBe(false);
    expect(sessionStorage.getItem(`deepanalyze-running-task-${sessionId}`)).toBe(taskId);
  });

  it("does not reconnect a running runAgent task after a user AbortError", async () => {
    const taskId = "run-agent-user-abort";
    const sessionId = "run-agent-user-abort-session";
    apiMock.runAgentStream.mockImplementationOnce((_sessionId, _input, _agentType, callbacks) => {
      callbacks.onStart(taskId, "general");
      const abortError = new Error("The user aborted a request.");
      abortError.name = "AbortError";
      return { abort: vi.fn(), promise: Promise.reject(abortError) };
    });
    apiMock.getAgentTask.mockResolvedValueOnce({ id: taskId, status: "running" });
    useChatStore.setState({ currentSessionId: sessionId });

    await useChatStore.getState().runAgent("用户主动取消");

    expect(apiMock.reconnectAgentStream).not.toHaveBeenCalled();
    expect(useChatStore.getState().isStreaming).toBe(false);
    expect(useChatStore.getState().isSending).toBe(false);
    expect(useChatStore.getState().error).toBe("连接已中断，任务仍在后台运行；完成后结果会自动刷新。");
    expect(sessionStorage.getItem(`deepanalyze-running-task-${sessionId}`)).toBe(taskId);
  });

  it("fully replays an awaiting task without a question frame at most once", async () => {
    const taskId = "reconnect-awaiting-without-question";
    const sessionId = "reconnect-awaiting-without-question-session";
    apiMock.getAgentTask.mockResolvedValue({ id: taskId, status: "awaiting_answer", output: "" });
    apiMock.reconnectAgentStream.mockImplementation((_task, callbacks, options) => {
      expect(options.fullReplay).toBe(true);
      return {
        abort: vi.fn(),
        promise: Promise.resolve().then(() => callbacks.onReconnectDone()),
      };
    });
    useChatStore.setState({
      currentSessionId: sessionId,
      agentTasks: [buildAgentTask(taskId, "awaiting_answer")],
    });

    await useChatStore.getState().reconnectToRunningTask(taskId);
    await vi.waitFor(() => expect(apiMock.reconnectAgentStream).toHaveBeenCalledTimes(2));
    await vi.waitFor(() => expect(useChatStore.getState().error).toBe("等待确认的问题暂时无法恢复，请稍后从任务列表重试"));
    await new Promise((resolve) => setTimeout(resolve, 0));

    expect(apiMock.reconnectAgentStream).toHaveBeenCalledTimes(2);
    expect(useChatStore.getState().pendingQuestions).toEqual([]);
    expect(useChatStore.getState().isStreaming).toBe(false);
    expect(useChatStore.getState().isSending).toBe(false);
    expect(sessionStorage.getItem(`deepanalyze-running-task-${sessionId}`)).toBe(taskId);
  });

  it("does not leak an unhandled rejection when cancelling an active stream", async () => {
    const unhandled: unknown[] = [];
    const onUnhandled = (reason: unknown) => { unhandled.push(reason); };
    process.on("unhandledRejection", onUnhandled);
    try {
      let rejectStream!: (reason: unknown) => void;
      let streamCallbacks: any;
      const abortError = new DOMException("signal is aborted without reason", "AbortError");
      const abort = vi.fn(() => { rejectStream(abortError); });
      apiMock.runAgentStream.mockImplementationOnce((
        _sessionId: string,
        _input: string,
        _agentType: string | undefined,
        callbacks: any,
      ) => {
        streamCallbacks = callbacks;
        return {
          abort,
          promise: new Promise<void>((_resolve, reject) => { rejectStream = reject; }),
        };
      });
      apiMock.getAgentTask.mockResolvedValue({ id: "task-cancel-cleanup", status: "cancelled" });

      useChatStore.setState({ currentSessionId: "cancel-cleanup-session" });
      const sent = useChatStore.getState().sendMessage("取消这条消息");
      await vi.waitFor(() => expect(streamCallbacks).toBeDefined());
      streamCallbacks.onStart("task-cancel-cleanup", "general");
      useChatStore.getState().stopStreaming();
      await sent;
      await new Promise((resolve) => { setTimeout(resolve, 0); });

      expect(abort).toHaveBeenCalledTimes(1);
      expect(apiMock.cancelAgentTask).toHaveBeenCalledWith("task-cancel-cleanup");
      expect(unhandled).toEqual([]);
    } finally {
      process.off("unhandledRejection", onUnhandled);
    }
  });

  it("marks the streaming assistant message as interruptedByUser on manual stop", () => {
    const assistantMessage = {
      id: "interrupted-assistant",
      role: "assistant" as const,
      content: "partial",
      createdAt: "2026-11-25T00:00:00.000Z",
      isStreaming: true,
      events: [
        { id: "e1", type: "thinking" as const, text: "thinking", status: "streaming" as const },
        { id: "e2", type: "content" as const, text: "partial", status: "complete" as const },
      ],
    };
    useChatStore.setState({
      currentSessionId: "interrupted-session",
      messages: [assistantMessage],
      isStreaming: true,
      isSending: true,
      streamingMessageId: "interrupted-assistant",
    });

    useChatStore.getState().stopStreaming();

    const message = useChatStore.getState().messages.find((m) => m.id === "interrupted-assistant");
    expect(message?.isStreaming).toBe(false);
    expect(message?.interruptedByUser).toBe(true);
    expect(message?.events?.find((e) => e.id === "e1")?.status).toBe("cancelled");
    expect(message?.events?.find((e) => e.id === "e2")?.status).toBe("complete");
    expect(useChatStore.getState().isStreaming).toBe(false);
  });

  it("stopped send cannot overwrite an immediately submitted turn", async () => {
    vi.useFakeTimers();
    try {
      const sessionId = "stopped-send-session";
      const firstTaskId = "stopped-send-first-task";
      const secondTaskId = "stopped-send-second-task";
      const secondOutput = "second turn exact answer";
      const firstStatus = deferred<AgentTaskInfo>();
      const lateMessages = deferred<unknown[]>();
      let firstCallbacks: any;
      let secondCallbacks: any;
      let rejectFirstStream!: (reason: unknown) => void;
      let resolveSecondStream!: () => void;

      apiMock.getAgentTask.mockImplementationOnce(() => firstStatus.promise);
      apiMock.getMessages.mockImplementation(() => lateMessages.promise);
      apiMock.runAgentStream
        .mockImplementationOnce((_sessionId, _input, _agentType, callbacks) => {
          firstCallbacks = callbacks;
          return {
            abort: vi.fn(() => rejectFirstStream(new DOMException("stopped", "AbortError"))),
            promise: new Promise<void>((_resolve, reject) => { rejectFirstStream = reject; }),
          };
        })
        .mockImplementationOnce((_sessionId, _input, _agentType, callbacks) => {
          secondCallbacks = callbacks;
          return {
            abort: vi.fn(),
            promise: new Promise<void>((resolve) => { resolveSecondStream = resolve; }),
          };
        });
      useChatStore.setState({ currentSessionId: sessionId });

      const firstSend = useChatStore.getState().sendMessage("first prompt");
      firstCallbacks.onStart(firstTaskId, "general");
      useChatStore.getState().stopStreaming();
      const secondSend = useChatStore.getState().sendMessage("second prompt");

      firstCallbacks.onContentDelta("stale delta");
      firstCallbacks.onToolCall({ id: "stale-tool", toolName: "synthetic", input: {}, status: "running" });
      firstCallbacks.onRawEvent("content_delta", { delta: "stale raw delta" }, "stale-event", firstTaskId);
      firstCallbacks.onError({ taskId: firstTaskId, error: "stale stream error" });
      firstCallbacks.onDone({ taskId: firstTaskId, status: "recovering" });
      firstStatus.resolve({ ...buildAgentTask(firstTaskId, "cancelled"), sessionId });
      await vi.advanceTimersByTimeAsync(0);

      secondCallbacks.onStart(secondTaskId, "general");
      secondCallbacks.onRawEvent("content_delta", { delta: secondOutput }, "second-event", secondTaskId);
      secondCallbacks.onContentDelta(secondOutput);
      firstCallbacks.onDone({ taskId: firstTaskId, status: "cancelled", output: "stale final answer" });
      expect(useChatStore.getState().isSending).toBe(true);
      expect(useChatStore.getState().isStreaming).toBe(true);
      expect(sessionStorage.getItem(`deepanalyze-running-task-${sessionId}`)).toBe(secondTaskId);
      secondCallbacks.onRawEvent("done", { taskId: secondTaskId, status: "completed" }, "second-done", secondTaskId);
      secondCallbacks.onDone({ taskId: secondTaskId, status: "completed", output: secondOutput });
      resolveSecondStream();
      lateMessages.resolve([{
        id: "stale-persisted-assistant",
        role: "assistant",
        content: "stale persisted answer",
        createdAt: "2026-11-16T10:00:00.000Z",
        metadata: { taskId: firstTaskId },
      }, {
        id: "second-persisted-user",
        role: "user",
        content: "second prompt",
        createdAt: "2026-11-16T10:00:01.000Z",
      }]);

      await Promise.all([firstSend, secondSend]);
      await vi.advanceTimersByTimeAsync(1000);
      await Promise.resolve();

      const state = useChatStore.getState();
      expect(state.messages).toEqual(expect.arrayContaining([
        expect.objectContaining({ role: "user", content: "second prompt" }),
        expect.objectContaining({
          role: "assistant",
          content: secondOutput,
          isStreaming: false,
          metadata: expect.objectContaining({ taskId: secondTaskId }),
        }),
      ]));
      expect(state.messages.find((message) => message.metadata?.taskId === secondTaskId)?.content).toBe(secondOutput);
      expect(state.isSending).toBe(false);
      expect(state.isStreaming).toBe(false);
      expect(state.error).toBeNull();
      expect(sessionStorage.getItem(`deepanalyze-running-task-${sessionId}`)).toBeNull();
      expect(apiMock.reconnectAgentStream).not.toHaveBeenCalled();
    } finally {
      vi.useRealTimers();
    }
  });

  it("stopped reconnect cannot restore its deferred snapshots", async () => {
    const sessionId = "stopped-reconnect-session";
    const firstTaskId = "stopped-reconnect-first-task";
    const secondTaskId = "stopped-reconnect-second-task";
    const secondOutput = "replacement turn exact answer";
    const messageRequest = deferred<unknown[]>();
    const statusRequest = deferred<AgentTaskInfo>();
    let secondCallbacks: any;
    let resolveSecondStream!: () => void;

    apiMock.getMessages
      .mockImplementationOnce(() => messageRequest.promise)
      .mockImplementation(async () => useChatStore.getState().messages);
    apiMock.getAgentTask.mockImplementationOnce(() => statusRequest.promise);
    apiMock.runAgentStream.mockImplementationOnce((_sessionId, _input, _agentType, callbacks) => {
      secondCallbacks = callbacks;
      return {
        abort: vi.fn(),
        promise: new Promise<void>((resolve) => { resolveSecondStream = resolve; }),
      };
    });
    useChatStore.setState({ currentSessionId: sessionId, agentTasks: [] });

    const firstReconnect = useChatStore.getState().reconnectToRunningTask(firstTaskId);
    useChatStore.getState().stopStreaming();
    const secondSend = useChatStore.getState().sendMessage("replacement prompt");
    secondCallbacks.onStart(secondTaskId, "general");
    messageRequest.resolve([{
      id: "stopped-reconnect-assistant",
      role: "assistant",
      content: "stale reconnect answer",
      createdAt: "2026-11-16T10:00:00.000Z",
      isStreaming: true,
      metadata: { taskId: firstTaskId },
    }]);
    statusRequest.resolve({ ...buildAgentTask(firstTaskId), sessionId });
    for (let index = 0; index < 10; index++) { await Promise.resolve(); }

    secondCallbacks.onRawEvent("content_delta", { delta: secondOutput }, "replacement-event", secondTaskId);
    secondCallbacks.onContentDelta(secondOutput);
    secondCallbacks.onRawEvent("done", { taskId: secondTaskId, status: "completed" }, "replacement-done", secondTaskId);
    secondCallbacks.onDone({ taskId: secondTaskId, status: "completed", output: secondOutput });
    resolveSecondStream();
    await Promise.all([firstReconnect, secondSend]);
    await Promise.resolve();

    const state = useChatStore.getState();
    expect(state.messages).toEqual(expect.arrayContaining([
      expect.objectContaining({ role: "user", content: "replacement prompt" }),
      expect.objectContaining({
        role: "assistant",
        content: secondOutput,
        isStreaming: false,
        metadata: expect.objectContaining({ taskId: secondTaskId }),
      }),
    ]));
    expect(state.messages.find((message) => message.metadata?.taskId === secondTaskId)?.content).toBe(secondOutput);
    expect(state.isSending).toBe(false);
    expect(state.isStreaming).toBe(false);
    expect(state.error).toBeNull();
    expect(sessionStorage.getItem(`deepanalyze-running-task-${sessionId}`)).toBeNull();
    expect(apiMock.reconnectAgentStream).not.toHaveBeenCalled();
  });

  it("restores the pending question queue after switching sessions", async () => {
    apiMock.getMessages.mockResolvedValue([]);
    useChatStore.setState({
      currentSessionId: "queue-session-a",
      sessions: [buildSession("queue-session-a"), buildSession("queue-session-b")],
    });
    const question: PendingAskUserQuestion = {
      taskId: "task-1",
      question: "是否继续",
      options: [],
      toolCallId: "call-1",
    };
    useChatStore.getState().setPendingQuestion(question);

    await useChatStore.getState().selectSession("queue-session-b");
    expect(useChatStore.getState().pendingQuestions).toEqual([]);

    await useChatStore.getState().selectSession("queue-session-a");
    expect(useChatStore.getState().pendingQuestions).toEqual([question]);
  });

  it("clears run queue state when streaming finishes", () => {
    useChatStore.setState({
      currentSessionId: "run-queue-session",
      streamingMessageId: "stream-message",
      messages: [{
        id: "stream-message",
        role: "assistant",
        content: "",
        createdAt: "2026-10-22T10:00:00.000Z",
        isStreaming: true,
        runQueue: { reason: "global_limit", ahead: 2, running: 32, limit: 32 },
      }],
    });

    useChatStore.getState().finishStreaming("完成");

    const message = useChatStore.getState().messages[0];
    expect(message.content).toBe("完成");
    expect(message.isStreaming).toBe(false);
    expect(message.runQueue).toBeUndefined();
  });

  it("rebuilds the timeline after refresh and finalizes replayed thinking", async () => {
    const oldThinking = {
      id: "old-thinking",
      type: "thinking" as const,
      text: "刷新前的思考",
      status: "streaming" as const,
      startedAt: 1,
    };
    const persistedMessage = {
      id: "assistant-1",
      role: "assistant",
      content: "刷新前的部分回答",
      createdAt: "2026-10-29T10:00:00.000Z",
      metadata: {
        taskId: "task-1",
        events: [oldThinking],
      },
    };
    apiMock.getMessages.mockResolvedValue([persistedMessage]);

    apiMock.reconnectAgentStream.mockImplementationOnce((_taskId, callbacks) => {
      callbacks?.onRawEvent?.("thinking_start", { turn: 1 }, "sse-1", "task-1");
      callbacks?.onRawEvent?.("thinking_delta", { delta: "新思考" }, "sse-2", "task-1");
      callbacks?.onRawEvent?.("thinking_end", { durationMs: 100 }, "sse-3", "task-1");
      callbacks?.onRawEvent?.("content_start", { turn: 1 }, "sse-4", "task-1");
      callbacks?.onRawEvent?.("content_delta", { delta: "新回答" }, "sse-5", "task-1");
      callbacks?.onRawEvent?.("content_end", { durationMs: 200 }, "sse-6", "task-1");
      callbacks?.onRawEvent?.("done", { taskId: "task-1" }, "sse-7", "task-1");
      callbacks?.onDone?.({ taskId: "task-1", status: "completed" });
      callbacks?.onReconnectDone?.();
      return { abort: vi.fn(), promise: Promise.resolve() };
    });

    useChatStore.setState({ currentSessionId: "reconnect-session" });
    await useChatStore.getState().reconnectToRunningTask("task-1");
    await vi.waitFor(() => {
      expect(useChatStore.getState().isStreaming).toBe(false);
    });

    expect(apiMock.reconnectAgentStream).toHaveBeenCalledWith(
      "task-1",
      expect.objectContaining({ onRawEvent: expect.any(Function) }),
      { fullReplay: true, lastEventId: null },
    );

    const message = useChatStore.getState().messages.find((m) => m.id === "assistant-1");
    expect(message?.events).toHaveLength(2);
    expect(message?.events?.[0]).toMatchObject({ type: "thinking", status: "complete" });
    expect(message?.events?.[1]).toMatchObject({ type: "content", status: "complete", text: "新回答" });
    expect(message?.content).toBe("新回答");
    expect(message?.isStreaming).toBe(false);
    expect(apiMock.saveMessageEvents).toHaveBeenCalledWith(
      "reconnect-session",
      "task-1",
      expect.arrayContaining([
        expect.objectContaining({ type: "thinking", status: "complete" }),
        expect.objectContaining({ type: "content", status: "complete" }),
      ]),
    );
  });

  it.each(["onDone", "onReconnectDone"] as const)("%s preserves one authoritative remote push after full replay", async (terminalCallback) => {
    const taskId = `remote-replay-${terminalCallback}`;
    const card = {
      type: "markdown",
      title: "Authoritative report",
      data: "# one card",
      fileName: "report.md",
      downloadUrl: "/api/sessions/session/output/report.md",
    };
    const serverEvent = {
      id: "remote-replay-push-1",
      type: "pushed" as const,
      text: card.data,
      status: "complete" as const,
      meta: { title: card.title },
    };
    const persistedMessage = {
      id: `assistant-${terminalCallback}`,
      role: "assistant",
      content: "done",
      createdAt: "2026-11-11T00:00:00.000Z",
      pushedContents: [card],
      metadata: {
        taskId,
        firstEventId: "java:1",
        lastEventId: "java:9",
        remoteReplayFrames: [{ id: "java:1", event: "push_content", data: card }],
        events: [serverEvent],
      },
    };
    apiMock.getMessages.mockResolvedValue([persistedMessage]);
    apiMock.getAgentTask.mockResolvedValue({ id: taskId, status: "running" });
    apiMock.reconnectAgentStream.mockImplementationOnce((_task, callbacks, options) => ({
      abort: vi.fn(),
      promise: Promise.resolve().then(() => {
        if (options.fullReplay) {
          callbacks.onPushContent(card);
          callbacks.onRawEvent("push_content", card, undefined, taskId);
        }
        callbacks[terminalCallback](terminalCallback === "onDone"
          ? { taskId, status: "completed" }
          : undefined);
      }),
    }));

    useChatStore.setState({ currentSessionId: "remote-replay-session" });
    await useChatStore.getState().reconnectToRunningTask(taskId);
    await vi.waitFor(() => expect(useChatStore.getState().isStreaming).toBe(false));

    expect(apiMock.reconnectAgentStream).toHaveBeenCalledWith(
      taskId,
      expect.any(Object),
      { fullReplay: true, lastEventId: null },
    );
    const message = useChatStore.getState().messages.find((item) => item.id === persistedMessage.id);
    expect(message?.events).toEqual([serverEvent]);
    expect(message?.pushedContents).toHaveLength(1);
  });

  it.each([true, false])("keeps authoritative server events after sendMessage (current session: %s)", async (staysCurrent) => {
    const sessionId = "send-authoritative-session";
    const taskId = `send-authoritative-${staysCurrent}`;
    const card = { type: "markdown", title: "Server card", data: "# server" };
    const serverEvent = {
      id: "server-push-event",
      type: "pushed" as const,
      text: card.data,
      status: "complete" as const,
      meta: { title: card.title },
    };
    apiMock.listSessions.mockResolvedValue([buildSession(sessionId)]);
    const persistedMessage = {
      id: "server-authoritative-assistant",
      role: "assistant",
      content: "done",
      createdAt: "2026-11-11T00:00:00.000Z",
      isStreaming: !staysCurrent,
      pushedContents: [card],
      metadata: {
        taskId,
        remoteReplayFrames: [{ id: "java:1", event: "push_content", data: card }],
        events: [serverEvent],
      },
    };
    apiMock.getMessages.mockResolvedValue([persistedMessage]);
    let callbacks: any;
    let settleStream!: () => void;
    apiMock.runAgentStream.mockImplementationOnce((_session, _input, _agent, handlers) => {
      callbacks = handlers;
      return {
        abort: vi.fn(),
        promise: new Promise<void>((resolve) => { settleStream = resolve; }),
      };
    });

    useChatStore.setState({ currentSessionId: sessionId });
    const operation = useChatStore.getState().sendMessage("push once");
    await vi.waitFor(() => expect(callbacks).toBeDefined());
    callbacks.onStart(taskId, "general");
    callbacks.onRawEvent("push_content", card, "java:1", taskId);
    callbacks.onPushContent(card);
    if (!staysCurrent) {
      useChatStore.setState({ currentSessionId: "another-session" });
    }
    callbacks.onRawEvent("done", { taskId, status: "completed" }, "java:2", taskId);
    callbacks.onDone({ taskId, status: "completed", output: "done" });
    await vi.waitFor(() => expect(apiMock.getMessages).toHaveBeenCalledWith(sessionId));

    if (staysCurrent) {
      await vi.waitFor(() => {
        const message = useChatStore.getState().messages.find((item) => item.metadata?.taskId === taskId);
        expect(message?.events).toEqual([serverEvent]);
        expect(message?.pushedContents).toEqual([card]);
      });
    } else {
      // Let the background completion update its private session cache, then
      // inspect the synchronous cache restoration before the refresh resolves.
      await Promise.resolve();
      await Promise.resolve();
      const selecting = useChatStore.getState().selectSession(sessionId);
      const cachedMessage = useChatStore.getState().messages.find((item) => item.metadata?.taskId === taskId);
      expect(cachedMessage?.events).toEqual([serverEvent]);
      expect(cachedMessage?.pushedContents).toEqual([card]);
      await selecting;
    }
    settleStream();
    await operation;
  });

  it("fetches missing running task state and appends only events after its persisted cursor", async () => {
    const persistedMessage = {
      id: "assistant-incremental",
      role: "assistant",
      content: "已有回答",
      createdAt: "2026-10-29T10:00:00.000Z",
      metadata: {
        taskId: "incremental-task",
        firstEventId: "inc-sse-1",
        lastEventId: "inc-sse-2",
        events: [{
          id: "old-content",
          type: "content" as const,
          text: "已有回答",
          status: "streaming" as const,
          startedAt: 1,
        }],
      },
    };
    apiMock.getMessages.mockResolvedValue([persistedMessage]);
    apiMock.getAgentTask.mockResolvedValue({ id: "incremental-task", status: "running" });

    apiMock.reconnectAgentStream.mockImplementationOnce((_taskId, callbacks) => {
      callbacks?.onRawEvent?.(
        "content_delta",
        { delta: "，增量回答" },
        "inc-sse-3",
        "incremental-task",
      );
      callbacks?.onRawEvent?.("content_end", {}, "inc-sse-4", "incremental-task");
      callbacks?.onRawEvent?.("done", { taskId: "incremental-task" }, "inc-sse-5", "incremental-task");
      callbacks?.onDone?.({ taskId: "incremental-task", status: "completed" });
      callbacks?.onReconnectDone?.();
      return { abort: vi.fn(), promise: Promise.resolve() };
    });

    useChatStore.setState({ currentSessionId: "incremental-session" });
    await useChatStore.getState().reconnectToRunningTask("incremental-task");
    await vi.waitFor(() => {
      expect(useChatStore.getState().isStreaming).toBe(false);
    });

    expect(apiMock.reconnectAgentStream).toHaveBeenCalledWith(
      "incremental-task",
      expect.objectContaining({ onRawEvent: expect.any(Function) }),
      { fullReplay: false, lastEventId: "inc-sse-2" },
    );
    expect(apiMock.getAgentTask).toHaveBeenCalledWith("incremental-task");

    const message = useChatStore.getState().messages.find((m) => m.id === "assistant-incremental");
    expect(message?.events).toHaveLength(1);
    expect(message?.events?.[0]).toMatchObject({
      type: "content",
      status: "complete",
      text: "已有回答，增量回答",
    });
  });

  it("rebuilds instead of appending when an incremental request falls back to full replay", async () => {
    const persistedMessage = {
      id: "assistant-fallback",
      role: "assistant",
      content: "旧回答",
      createdAt: "2026-10-29T10:00:00.000Z",
      metadata: {
        taskId: "fallback-task",
        firstEventId: "fallback-sse-1",
        lastEventId: "fallback-sse-2",
        events: [{
          id: "old-content",
          type: "content" as const,
          text: "旧回答",
          status: "complete" as const,
          startedAt: 1,
        }],
      },
    };
    apiMock.getMessages.mockResolvedValue([persistedMessage]);

    apiMock.reconnectAgentStream.mockImplementationOnce((_taskId, callbacks) => {
      callbacks?.onRawEvent?.("content_start", { turn: 1 }, "fallback-sse-1", "fallback-task");
      callbacks?.onRawEvent?.("content_delta", { delta: "全量重建回答" }, "fallback-sse-2", "fallback-task");
      callbacks?.onRawEvent?.("content_end", {}, "fallback-sse-3", "fallback-task");
      callbacks?.onRawEvent?.("done", { taskId: "fallback-task" }, "fallback-sse-4", "fallback-task");
      callbacks?.onDone?.({ taskId: "fallback-task", status: "completed" });
      callbacks?.onReconnectDone?.();
      return { abort: vi.fn(), promise: Promise.resolve() };
    });

    useChatStore.setState({ currentSessionId: "fallback-session" });
    await useChatStore.getState().reconnectToRunningTask("fallback-task");
    await vi.waitFor(() => {
      expect(useChatStore.getState().isStreaming).toBe(false);
    });

    const message = useChatStore.getState().messages.find((m) => m.id === "assistant-fallback");
    expect(message?.events).toHaveLength(1);
    expect(message?.events?.[0]).toMatchObject({
      type: "content",
      status: "complete",
      text: "全量重建回答",
    });
  });

  it("creates only one reconnect stream when refresh triggers concurrent recovery", async () => {
    apiMock.getMessages.mockResolvedValue([{
      id: "assistant-race",
      role: "assistant",
      content: "",
      createdAt: "2026-10-29T10:00:00.000Z",
      metadata: { taskId: "race-task" },
    }]);
    apiMock.reconnectAgentStream.mockImplementation(() => ({
      abort: vi.fn(),
      promise: new Promise<void>((resolve) => { setTimeout(resolve, 0); }),
    }));

    useChatStore.setState({ currentSessionId: "race-session" });
    await Promise.all([
      useChatStore.getState().reconnectToRunningTask("race-task"),
      useChatStore.getState().reconnectToRunningTask("race-task"),
    ]);

    expect(apiMock.reconnectAgentStream).toHaveBeenCalledTimes(1);
  });

  it("releases the reconnect gate when switching away during recovery so switching back restores the question", async () => {
    const sessionA = "reconnect-switch-session-a";
    const sessionB = "reconnect-switch-session-b";
    const taskId = "reconnect-switch-awaiting-task";
    const toolCallId = "reconnect-switch-permission-call";
    let releaseFirstWorkflowRead!: () => void;
    const firstWorkflowRead = new Promise<void>((resolve) => { releaseFirstWorkflowRead = resolve; });
    let sessionAWorkflowReads = 0;

    apiMock.getMessages.mockImplementation((sessionId: string) => Promise.resolve(
      sessionId === sessionA
        ? [{
            id: "reconnect-switch-assistant",
            role: "assistant",
            content: "Permission is required",
            createdAt: "2026-11-12T10:00:00.000Z",
            metadata: { taskId, lastEventId: "reconnect-switch-sse-9" },
          }]
        : [],
    ));
    apiMock.getAgentTasks.mockImplementation((sessionId: string) => Promise.resolve(
      sessionId === sessionA ? [{ id: taskId, status: "awaiting_answer" }] : [],
    ));
    apiMock.listSessionWorkflows.mockImplementation((sessionId: string) => {
      sessionAWorkflowReads += sessionId === sessionA ? 1 : 0;
      return sessionId === sessionA && sessionAWorkflowReads === 1
        ? firstWorkflowRead.then(() => ({ workflows: [] }))
        : Promise.resolve({ workflows: [] });
    });
    apiMock.reconnectAgentStream.mockImplementationOnce((_task, callbacks, options) => ({
      abort: vi.fn(),
      promise: Promise.resolve().then(() => {
        expect(options).toEqual({ fullReplay: true, lastEventId: null });
        callbacks.onAskUser({
          taskId,
          question: "Allow the interrupted file push?",
          options: ["Allow"],
          toolCallId,
          kind: "permission_confirm",
        });
        callbacks.onDone({ taskId, status: "awaiting_answer" });
      }),
    }));

    useChatStore.setState({
      sessions: [buildSession(sessionA), buildSession(sessionB)],
      currentSessionId: sessionA,
      agentTasks: [{ id: taskId, status: "awaiting_answer" } as AgentTaskInfo],
    });
    const firstReconnect = useChatStore.getState().reconnectToRunningTask(taskId);
    await vi.waitFor(() => expect(apiMock.listSessionWorkflows).toHaveBeenCalledWith(sessionA));

    await useChatStore.getState().selectSession(sessionB);
    releaseFirstWorkflowRead();
    await firstReconnect;

    await useChatStore.getState().selectSession(sessionA);

    await vi.waitFor(() => expect(apiMock.reconnectAgentStream).toHaveBeenCalledTimes(1));
    await vi.waitFor(() => expect(useChatStore.getState().pendingQuestions).toEqual([
      expect.objectContaining({ taskId, toolCallId, kind: "permission_confirm" }),
    ]));
  });

  it("recovers an awaiting question when a stale streaming flag has no live SSE connection", async () => {
    const sessionId = "stale-streaming-awaiting-session";
    const taskId = "stale-streaming-awaiting-task";
    const toolCallId = "stale-streaming-permission-call";
    apiMock.getMessages.mockResolvedValue([{
      id: "stale-streaming-assistant",
      role: "assistant",
      content: "Permission is required",
      createdAt: "2026-11-12T10:00:00.000Z",
      isStreaming: true,
      metadata: { taskId, lastEventId: "stale-streaming-sse-5" },
    }]);
    apiMock.reconnectAgentStream.mockImplementationOnce((_task, callbacks, options) => ({
      abort: vi.fn(),
      promise: Promise.resolve().then(() => {
        expect(options).toEqual({ fullReplay: true, lastEventId: null });
        callbacks.onAskUser({
          taskId,
          question: "Allow the recovered file write?",
          options: ["Allow"],
          toolCallId,
          kind: "permission_confirm",
        });
        callbacks.onDone({ taskId, status: "awaiting_answer" });
      }),
    }));

    useChatStore.setState({
      currentSessionId: sessionId,
      isSending: true,
      isStreaming: true,
      streamingMessageId: "stale-streaming-assistant",
      agentTasks: [{ id: taskId, status: "awaiting_answer" } as AgentTaskInfo],
    });
    await useChatStore.getState().reconnectToRunningTask(taskId);

    expect(apiMock.reconnectAgentStream).toHaveBeenCalledTimes(1);
    expect(useChatStore.getState().pendingQuestions).toEqual([
      expect.objectContaining({ taskId, toolCallId, kind: "permission_confirm" }),
    ]);
  });

  it("defers awaiting recovery until a live SSE connection settles", async () => {
    const sessionId = "live-stream-awaiting-session";
    const liveTaskId = "live-stream-running-task";
    const awaitingTaskId = "live-stream-awaiting-task";
    const toolCallId = "live-stream-permission-call";
    let liveCallbacks: any;
    let settleLiveStream!: () => void;
    apiMock.listSessions.mockResolvedValue([buildSession(sessionId)]);
    apiMock.getMessages.mockResolvedValue([]);
    apiMock.runAgentStream.mockImplementationOnce((_session, _input, _agent, callbacks) => {
      liveCallbacks = callbacks;
      return {
        abort: vi.fn(),
        promise: new Promise<void>((resolve) => { settleLiveStream = resolve; }),
      };
    });
    apiMock.reconnectAgentStream.mockImplementationOnce((_task, callbacks) => ({
      abort: vi.fn(),
      promise: Promise.resolve().then(() => {
        callbacks.onAskUser({
          taskId: awaitingTaskId,
          question: "Allow the deferred file write?",
          options: ["Allow"],
          toolCallId,
          kind: "permission_confirm",
        });
        callbacks.onDone({ taskId: awaitingTaskId, status: "awaiting_answer" });
      }),
    }));

    useChatStore.setState({ currentSessionId: sessionId });
    useChatStore.getState().stopStreaming();
    useChatStore.setState({
      agentTasks: [{ id: awaitingTaskId, status: "awaiting_answer" } as AgentTaskInfo],
    });
    const sent = useChatStore.getState().sendMessage("Start a live stream");
    liveCallbacks.onStart(liveTaskId, "general");

    await useChatStore.getState().reconnectToRunningTask(awaitingTaskId);

    expect(apiMock.reconnectAgentStream).not.toHaveBeenCalled();
    expect(useChatStore.getState().isStreaming).toBe(true);

    liveCallbacks.onRawEvent("done", { taskId: liveTaskId, status: "completed" }, "live-stream-sse-1", liveTaskId);
    liveCallbacks.onDone({ taskId: liveTaskId, status: "completed" });
    settleLiveStream();
    await sent;

    await vi.waitFor(() => expect(apiMock.reconnectAgentStream).toHaveBeenCalledWith(
      awaitingTaskId,
      expect.any(Object),
      { fullReplay: true, lastEventId: null },
    ));
    await vi.waitFor(() => expect(useChatStore.getState().pendingQuestions).toEqual([
      expect.objectContaining({ taskId: awaitingTaskId, toolCallId, kind: "permission_confirm" }),
    ]));
  });

  it("reconnects a recovering stream without submitting a new task", async () => {
    vi.useFakeTimers();
    apiMock.getMessages.mockResolvedValue([]);
    apiMock.reconnectAgentStream.mockImplementationOnce((_id, callbacks) => {
      queueMicrotask(() => callbacks.onDone({ taskId: "recover-task", status: "recovering" }));
      return { abort: vi.fn(), promise: Promise.resolve() };
    });
    useChatStore.setState({ currentSessionId: "recover-session" });
    await useChatStore.getState().reconnectToRunningTask("recover-task");
    expect(useChatStore.getState().isStreaming).toBe(false);
    expect(useChatStore.getState().error).toBe("连接中断，正在核对任务");
    apiMock.reconnectAgentStream.mockImplementationOnce(() => ({ abort: vi.fn(), promise: Promise.resolve() }));
    await vi.advanceTimersByTimeAsync(1000);
    expect(apiMock.reconnectAgentStream).toHaveBeenCalledTimes(2);
    expect(apiMock.runAgentStream).not.toHaveBeenCalled();
    vi.useRealTimers();
  });

  it("clears the transient recovery error when reconnect completes", async () => {
    const taskId = "recover-completed-task";
    const sessionId = "recover-completed-session";
    apiMock.getMessages.mockResolvedValue([{
      id: "recover-completed-assistant",
      role: "assistant",
      content: "完整回答",
      createdAt: "2026-11-16T10:00:00.000Z",
      metadata: { taskId },
    }]);
    apiMock.reconnectAgentStream.mockImplementationOnce((_id, callbacks) => {
      queueMicrotask(() => callbacks.onDone({ taskId, status: "completed", output: "完整回答" }));
      return { abort: vi.fn(), promise: Promise.resolve() };
    });
    useChatStore.setState({
      currentSessionId: sessionId,
      messages: [{
        id: "recover-completed-assistant",
        role: "assistant",
        content: "部分回答",
        createdAt: "2026-11-16T10:00:00.000Z",
        isStreaming: true,
        metadata: { taskId },
      }],
      isSending: false,
      isStreaming: true,
      streamingMessageId: "recover-completed-assistant",
      streamingContent: "部分回答",
      error: "连接中断，正在核对任务",
    });

    await useChatStore.getState().reconnectToRunningTask(taskId);

    expect(useChatStore.getState().error).toBeNull();
    expect(useChatStore.getState().isSending).toBe(false);
    expect(useChatStore.getState().isStreaming).toBe(false);
    expect(useChatStore.getState().messages[0]).toMatchObject({
      content: "完整回答",
      isStreaming: false,
    });
  });

  it("bounds recovering continuations without mistaking replay for new progress", async () => {
    vi.useFakeTimers();
    const taskId = "recovering-bounded-task";
    const sessionId = "recovering-bounded-session";
    let connections = 0;
    try {
      apiMock.getMessages.mockResolvedValue([]);
      apiMock.reconnectAgentStream.mockImplementation((_id, callbacks) => {
        const connection = ++connections;
        queueMicrotask(() => {
          callbacks.onRawEvent(
            "thinking_delta",
            { delta: connection === 3 ? "new progress" : "replayed thinking", taskId },
            connection === 3 ? "new-business-progress" : "replayed-business-progress",
            taskId,
          );
          callbacks.onRawEvent(
            "done",
            { taskId, status: "recovering" },
            `recovering-control-${connection}`,
            taskId,
          );
          callbacks.onDone({ taskId, status: "recovering" });
        });
        return { abort: vi.fn(), promise: Promise.resolve() };
      });
      useChatStore.setState({
        currentSessionId: sessionId,
        agentTasks: [buildAgentTask(taskId, "running")],
      });

      await useChatStore.getState().reconnectToRunningTask(taskId);
      await vi.advanceTimersByTimeAsync(5000);
      await Promise.resolve();

      expect(apiMock.reconnectAgentStream).toHaveBeenCalledTimes(6);
      expect(useChatStore.getState().error).toBe("任务长时间没有新的执行进展，已暂停自动恢复，可稍后从任务列表恢复");
      expect(useChatStore.getState().isStreaming).toBe(false);
      expect(useChatStore.getState().isSending).toBe(false);
      expect(useChatStore.getState().messages.find((message) => message.metadata?.taskId === taskId)?.isStreaming).toBe(false);
      expect(sessionStorage.getItem(`deepanalyze-running-task-${sessionId}`)).toBe(taskId);
      expect(apiMock.runAgentStream).not.toHaveBeenCalled();
    } finally {
      vi.useRealTimers();
    }
  });

  it("keeps a user answer continuation when the automatic recovery budget is exhausted", async () => {
    vi.useFakeTimers();
    const taskId = "recovering-answer-task";
    const sessionId = "recovering-answer-session";
    const toolCallId = "recovering-answer-call";
    let connections = 0;
    let stalledCallbacks: any;
    try {
      apiMock.getMessages.mockResolvedValue([]);
      apiMock.reconnectAgentStream.mockImplementation((_id, callbacks) => {
        const connection = ++connections;
        if (connection === 4) {
          stalledCallbacks = callbacks;
          return { abort: vi.fn(), promise: Promise.resolve() };
        }
        queueMicrotask(() => {
          if (connection === 5) {
            callbacks.onDone({ taskId, status: "completed", output: "回答后续接完成" });
            return;
          }
          callbacks.onRawEvent(
            "thinking_delta",
            { delta: "replayed thinking", taskId },
            "replayed-recovering-answer-event",
            taskId,
          );
          callbacks.onDone({ taskId, status: "recovering" });
        });
        return { abort: vi.fn(), promise: Promise.resolve() };
      });
      useChatStore.setState({
        currentSessionId: sessionId,
        agentTasks: [buildAgentTask(taskId, "running")],
      });

      const initial = useChatStore.getState().reconnectToRunningTask(taskId);
      await vi.advanceTimersByTimeAsync(3000);
      await Promise.resolve();
      expect(connections).toBe(4);
      expect(stalledCallbacks).toBeDefined();

      stalledCallbacks.onAskUser({
        taskId,
        question: "Allow the resumed tool?",
        options: ["Allow"],
        toolCallId,
        kind: "permission_confirm",
      });
      await useChatStore.getState().answerQuestion(taskId, "Allow", toolCallId);
      expect(apiMock.reconnectAgentStream).toHaveBeenCalledTimes(4);

      stalledCallbacks.onDone({ taskId, status: "recovering" });
      await initial;
      await vi.advanceTimersByTimeAsync(0);
      await Promise.resolve();

      expect(apiMock.resumeAgentTask).toHaveBeenCalledWith(
        taskId,
        "Allow",
        expect.any(String),
        toolCallId,
      );
      expect(apiMock.reconnectAgentStream).toHaveBeenCalledTimes(5);
      expect(useChatStore.getState().messages.find((message) =>
        message.metadata?.taskId === taskId
      )?.content).toBe("回答后续接完成");
      expect(useChatStore.getState().isStreaming).toBe(false);
      expect(useChatStore.getState().isSending).toBe(false);
    } finally {
      vi.useRealTimers();
    }
  });

  it("rebuilds tool events and ignores duplicate full-replay events", async () => {
    apiMock.getMessages.mockResolvedValue([{
      id: "assistant-tool",
      role: "assistant",
      content: "",
      createdAt: "2026-10-29T10:00:00.000Z",
      metadata: { taskId: "tool-task" },
    }]);

    apiMock.reconnectAgentStream.mockImplementationOnce((_taskId, callbacks) => {
      callbacks?.onRawEvent?.(
        "tool_call",
        { id: "tool-1", toolName: "search", input: { q: "案件" }, turn: 1 },
        "tool-sse-1",
        "tool-task",
      );
      callbacks?.onRawEvent?.(
        "tool_result",
        { id: "tool-1", output: "搜索结果" },
        "tool-sse-2",
        "tool-task",
      );
      callbacks?.onRawEvent?.(
        "tool_call",
        { id: "tool-1", toolName: "search", input: { q: "案件" }, turn: 1 },
        "tool-sse-1",
        "tool-task",
      );
      callbacks?.onRawEvent?.("done", { taskId: "tool-task" }, "tool-sse-3", "tool-task");
      callbacks?.onDone?.({ taskId: "tool-task", status: "completed" });
      callbacks?.onReconnectDone?.();
      return { abort: vi.fn(), promise: Promise.resolve() };
    });

    useChatStore.setState({ currentSessionId: "tool-session" });
    await useChatStore.getState().reconnectToRunningTask("tool-task");
    await vi.waitFor(() => {
      expect(useChatStore.getState().isStreaming).toBe(false);
    });

    const message = useChatStore.getState().messages.find((m) => m.id === "assistant-tool");
    expect(message?.events).toHaveLength(2);
    expect(message?.events?.[0]).toMatchObject({
      type: "tool_call",
      status: "complete",
      meta: { toolCallId: "tool-1", toolName: "search" },
    });
    expect(message?.events?.[1]).toMatchObject({
      type: "tool_result",
      status: "complete",
      text: "搜索结果",
    });
  });

  it.each(["error", "cancelled"] as const)(
    "finalizes all streaming timeline events after %s",
    async (terminalEvent) => {
      apiMock.getMessages.mockResolvedValue([{
        id: `assistant-${terminalEvent}`,
        role: "assistant",
        content: "",
        createdAt: "2026-10-29T10:00:00.000Z",
        metadata: { taskId: `${terminalEvent}-task` },
      }]);

      apiMock.reconnectAgentStream.mockImplementationOnce((_taskId, callbacks) => {
        callbacks?.onRawEvent?.("thinking_start", { turn: 1 }, "t-sse-1", `${terminalEvent}-task`);
        callbacks?.onRawEvent?.("content_start", { turn: 1 }, "t-sse-2", `${terminalEvent}-task`);
        callbacks?.onRawEvent?.(terminalEvent, { taskId: `${terminalEvent}-task` }, "t-sse-3", `${terminalEvent}-task`);
        callbacks?.onDone?.({ taskId: `${terminalEvent}-task`, status: terminalEvent });
        callbacks?.onReconnectDone?.();
        return { abort: vi.fn(), promise: Promise.resolve() };
      });

      useChatStore.setState({ currentSessionId: `${terminalEvent}-session` });
      await useChatStore.getState().reconnectToRunningTask(`${terminalEvent}-task`);
      await vi.waitFor(() => {
        expect(useChatStore.getState().isStreaming).toBe(false);
      });

      const message = useChatStore.getState().messages
        .find((m) => m.id === `assistant-${terminalEvent}`);
      expect(message?.events).toHaveLength(2);
      expect(message?.events?.every((event) => event.status === "cancelled")).toBe(true);
      expect(message?.isStreaming).toBe(false);
    },
  );

  it("ignores raw events from another task during reconnect", async () => {
    apiMock.getMessages.mockResolvedValue([{
      id: "assistant-routing",
      role: "assistant",
      content: "",
      createdAt: "2026-10-29T10:00:00.000Z",
      metadata: { taskId: "routing-task" },
    }]);

    apiMock.reconnectAgentStream.mockImplementationOnce((_taskId, callbacks) => {
      callbacks?.onRawEvent?.("thinking_start", { turn: 1 }, "route-sse-1", "other-task");
      callbacks?.onRawEvent?.("thinking_start", { turn: 1 }, "route-sse-2", "routing-task");
      callbacks?.onRawEvent?.("done", { taskId: "routing-task" }, "route-sse-3", "routing-task");
      callbacks?.onDone?.({ taskId: "routing-task", status: "completed" });
      callbacks?.onReconnectDone?.();
      return { abort: vi.fn(), promise: Promise.resolve() };
    });

    useChatStore.setState({ currentSessionId: "routing-session" });
    await useChatStore.getState().reconnectToRunningTask("routing-task");
    await vi.waitFor(() => {
      expect(useChatStore.getState().isStreaming).toBe(false);
    });

    const message = useChatStore.getState().messages.find((m) => m.id === "assistant-routing");
    expect(message?.events).toHaveLength(1);
    expect(message?.events?.[0]).toMatchObject({ type: "thinking", status: "cancelled" });
  });
});
