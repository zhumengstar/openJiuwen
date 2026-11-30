import { beforeAll, beforeEach, describe, expect, it, vi } from "vitest";

const apiMock = vi.hoisted(() => ({
  getAgentTask: vi.fn(),
  answerAskUser: vi.fn(),
  resumeAgentTask: vi.fn(),
  reconnectAgentStream: vi.fn(),
}));

vi.mock("../api/client.js", () => ({ api: apiMock }));

let useChatStore: typeof import("./chat.js").useChatStore;

function createStorageStub(): Storage {
  const values = new Map<string, string>();
  return {
    getItem: (key: string) => values.get(key) ?? null,
    setItem: (key: string, value: string) => values.set(key, value),
    removeItem: (key: string) => values.delete(key),
  } as unknown as Storage;
}

describe("D09 selected-permission resume probe", () => {
  beforeAll(async () => {
    vi.stubGlobal("localStorage", createStorageStub());
    vi.stubGlobal("sessionStorage", createStorageStub());
    ({ useChatStore } = await import("./chat.js"));
  });

  beforeEach(() => {
    vi.clearAllMocks();
    apiMock.resumeAgentTask.mockResolvedValue({
      taskId: "task-d09",
      status: "resumed",
      duplicate: false,
      streamUrl: "/api/agents/stream/task-d09",
    });
    useChatStore.setState({
      currentSessionId: "session-d09",
      messages: [],
      sessions: [],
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
      agentTasks: [{
        id: "task-d09",
        sessionId: "session-d09",
        agentType: "general",
        status: "awaiting_answer",
        input: "synthetic multi-permission task",
        output: null,
        error: null,
        parentId: null,
        createdAt: new Date(0).toISOString(),
        completedAt: null,
        resumable: true,
      }],
      pendingQuestions: [
        { taskId: "task-d09", question: "允许读取卷宗？", options: ["允许"], toolCallId: "call-1" },
        { taskId: "task-d09", question: "允许写入报告？", options: ["允许"], toolCallId: "call-2" },
      ],
      reconnectToRunningTask: vi.fn().mockResolvedValue(undefined),
    });
  });

  it("resumes only call-2 and leaves call-1 pending", async () => {
    await useChatStore.getState().answerQuestion("task-d09", "允许", "call-2");

    expect(apiMock.resumeAgentTask).toHaveBeenCalledWith(
      "task-d09", "允许", expect.any(String), "call-2",
    );
    expect(apiMock.answerAskUser).not.toHaveBeenCalled();
    expect(useChatStore.getState().pendingQuestions).toEqual([
      expect.objectContaining({ taskId: "task-d09", toolCallId: "call-1" }),
    ]);
  });
});
