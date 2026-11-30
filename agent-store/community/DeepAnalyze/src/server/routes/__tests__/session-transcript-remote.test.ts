import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { mkdtempSync, mkdirSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { sessionRoutes } from "../sessions.js";
import { DEEPANALYZE_CONFIG } from "../../../core/config.js";
import { getTranscriptPath } from "../../../services/session/session-paths.js";

const fixture = vi.hoisted(() => ({
  sessionGet: vi.fn(),
  taskGet: vi.fn(),
  messageList: vi.fn(),
}));

vi.mock("../../../store/repos/index.js", () => ({
  getRepos: async () => ({
    forTenant: () => ({
      session: { get: fixture.sessionGet },
      agentTask: { get: fixture.taskGet },
    }),
    message: { list: fixture.messageList },
  }),
}));

const sessionId = "session-1";
const taskId = "task-1";
const assistant = {
  id: "assistant-1",
  sessionId,
  role: "assistant",
  content: "final answer",
  createdAt: "2026-11-11T00:00:01.000Z",
  metadata: JSON.stringify({
    taskId,
    events: [
      { type: "thinking", text: "reasoning", startedAt: 1000, meta: { turn: 1 } },
      { type: "tool_call", text: "", startedAt: 1100, meta: { turn: 1, toolCallId: "call-1", toolName: "expand", toolArgs: { docId: "doc-1" } } },
      { type: "tool_result", text: "complete tool output", startedAt: 1200, meta: { toolCallId: "call-1" } },
      { type: "content", text: "final answer", startedAt: 1300, meta: { turn: 1 } },
      { type: "usage", text: "", startedAt: 1400, meta: { turn: 1, usage: { inputTokens: 5, outputTokens: 2 } } },
    ],
  }),
};

describe("remote task transcript route", () => {
  let testRoot: string;

  beforeEach(() => {
    vi.clearAllMocks();
    testRoot = mkdtempSync(join(tmpdir(), "da-session-transcript-route-"));
    vi.spyOn(DEEPANALYZE_CONFIG, "dataDir", "get").mockReturnValue(testRoot);
    fixture.sessionGet.mockResolvedValue({ id: sessionId });
    fixture.taskGet.mockResolvedValue({
      id: taskId,
      sessionId,
      input: "question",
      output: "final answer",
      createdAt: "2026-11-11T00:00:00.000Z",
    });
    fixture.messageList.mockResolvedValue([
      { id: "user-1", sessionId, role: "user", content: "question", metadata: null, createdAt: "2026-11-11T00:00:00.100Z" },
      assistant,
    ]);
  });

  afterEach(() => {
    vi.restoreAllMocks();
    rmSync(testRoot, { recursive: true, force: true });
  });

  it("returns a complete transcript from persisted remote messages when JSONL is absent", async () => {
    const response = await sessionRoutes.request(`/${sessionId}/transcript/${taskId}`);
    expect(response.status).toBe(200);
    const entries = await response.json();
    expect(entries.map((entry: any) => entry.type)).toEqual([
      "user", "thinking", "tool_use", "tool_result", "assistant", "turn_usage",
    ]);
    expect(entries[2]).toMatchObject({ input: { docId: "doc-1" }, toolName: "expand" });
    expect(entries[3]).toMatchObject({ output: "complete tool output", toolName: "expand", turn: 1 });
    expect(entries[5]).toMatchObject({ usage: { inputTokens: 5, outputTokens: 2 } });
    expect(fixture.messageList).toHaveBeenCalledWith(sessionId);
  });

  it("keeps JSONL authoritative and does not require an assistant metadata fallback", async () => {
    const transcriptPath = getTranscriptPath(testRoot, sessionId, taskId);
    mkdirSync(dirname(transcriptPath), { recursive: true });
    const jsonlEntry = {
      uuid: "jsonl-1",
      parentUuid: null,
      timestamp: "2026-11-11T00:00:00.000Z",
      type: "user",
      content: "JSONL question",
      sessionId,
    };
    writeFileSync(transcriptPath, `${JSON.stringify(jsonlEntry)}\n`, "utf8");
    fixture.messageList.mockRejectedValue(new Error("fallback must not run"));

    const response = await sessionRoutes.request(`/${sessionId}/transcript/${taskId}`);
    expect(response.status).toBe(200);
    expect(await response.json()).toEqual([jsonlEntry]);
    expect(fixture.messageList).not.toHaveBeenCalled();
  });

  it("returns 404 for an unknown task before reading unscoped messages", async () => {
    fixture.taskGet.mockResolvedValue(undefined);
    const response = await sessionRoutes.request(`/${sessionId}/transcript/missing`);
    expect(response.status).toBe(404);
    expect(fixture.messageList).not.toHaveBeenCalled();
  });

  it("returns 404 for a task belonging to another session", async () => {
    fixture.taskGet.mockResolvedValue({ id: taskId, sessionId: "other-session" });
    const response = await sessionRoutes.request(`/${sessionId}/transcript/${taskId}`);
    expect(response.status).toBe(404);
    expect(fixture.messageList).not.toHaveBeenCalled();
  });

  it("returns 404 for another tenant session before reading the task or messages", async () => {
    fixture.sessionGet.mockResolvedValue(undefined);
    const response = await sessionRoutes.request(`/foreign-session/transcript/${taskId}`);
    expect(response.status).toBe(404);
    expect(fixture.taskGet).not.toHaveBeenCalled();
    expect(fixture.messageList).not.toHaveBeenCalled();
  });

  it("returns 404 when no assistant message is bound to the requested task", async () => {
    fixture.messageList.mockResolvedValue([{ ...assistant, metadata: JSON.stringify({ taskId: "other-task" }) }]);
    const response = await sessionRoutes.request(`/${sessionId}/transcript/${taskId}`);
    expect(response.status).toBe(404);
  });
});
