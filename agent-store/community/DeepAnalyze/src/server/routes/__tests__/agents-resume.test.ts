import { describe, expect, it, vi, beforeEach, afterEach } from "vitest";
import { createAgentRoutes } from "../agents.js";
import { taskEventBuffer } from "../../../services/agent/task-event-buffer.js";

vi.mock("../agent-stream-adapter.js", () => ({
  proxyRemoteStream: vi.fn(),
}));

function jsonInit(method: string, body?: unknown, headers?: Record<string, string>): RequestInit {
  return {
    method,
    headers: {
      "Content-Type": "application/json",
      ...headers,
    },
    body: body === undefined ? undefined : JSON.stringify(body),
  };
}

describe("POST /resume/:taskId stream handoff", () => {
  beforeEach(() => {
    taskEventBuffer.destroy();
    vi.restoreAllMocks();
  });

  afterEach(() => {
    taskEventBuffer.destroy();
    vi.restoreAllMocks();
  });

  it("switches new stream connections to Java after a successful resume", async () => {
    const taskId = "task-ts";
    taskEventBuffer.push(taskId, "done", { status: "awaiting_answer" }, "java-paused");
    taskEventBuffer.markCompleted(taskId);

    const engine = {
      getTaskStatus: vi.fn().mockResolvedValue({ id: taskId, sessionId: "session-1" }),
      resumeTask: vi.fn().mockResolvedValue({
        taskId: "task-java",
        status: "resumed",
        duplicate: false,
      }),
    };
    const clearCompleted = vi.spyOn(taskEventBuffer, "clearCompleted");

    const response = await createAgentRoutes(engine as any).request(
      `/resume/${taskId}`,
      jsonInit("POST", { answer: "允许", toolCallId: "tool-1" }, { "Idempotency-Key": "idem-1" }),
    );

    expect(response.status).toBe(202);
    expect(clearCompleted).toHaveBeenCalledWith(taskId);
    expect(taskEventBuffer.has(taskId)).toBe(false);
  });

  it("keeps the local paused buffer when Java rejects the resume", async () => {
    const taskId = "task-ts-rejected";
    taskEventBuffer.push(taskId, "done", { status: "awaiting_answer" }, "java-paused");
    taskEventBuffer.markCompleted(taskId);

    const engine = {
      getTaskStatus: vi.fn().mockResolvedValue({ id: taskId, sessionId: "session-1" }),
      resumeTask: vi.fn().mockRejectedValue(new Error("engine unavailable")),
    };
    const clearCompleted = vi.spyOn(taskEventBuffer, "clearCompleted");

    const response = await createAgentRoutes(engine as any).request(
      `/resume/${taskId}`,
      jsonInit("POST", { answer: "允许" }, { "Idempotency-Key": "idem-2" }),
    );

    expect(response.status).toBe(500);
    expect(clearCompleted).not.toHaveBeenCalled();
    expect(taskEventBuffer.has(taskId)).toBe(true);
  });

  it("requests the authoritative Java replay for a task that completes before reconnect", async () => {
    const { proxyRemoteStream } = await import("../agent-stream-adapter.js");
    vi.mocked(proxyRemoteStream).mockImplementation(async () => new Response(
      "event: tool_call\ndata: {}\n\nevent: done\ndata: {}\n\n",
      { headers: { "Content-Type": "text/event-stream" } },
    ));
    const engine = {
      getTaskStatus: vi.fn().mockResolvedValue({
        id: "task-fast-completion",
        sessionId: "session-fast",
        status: "completed",
      }),
    };

    const response = await createAgentRoutes(engine as any).request("/stream/task-fast-completion");

    expect(response.status).toBe(200);
    expect(proxyRemoteStream).toHaveBeenCalledWith(
      expect.anything(),
      "task-fast-completion",
      null,
      "session-fast",
      "default-user",
    );
  });

  it("falls back to the terminal-only frame when Java has dropped the replay", async () => {
    const { proxyRemoteStream } = await import("../agent-stream-adapter.js");
    vi.mocked(proxyRemoteStream).mockImplementation(async () => new Response(
      JSON.stringify({ error: "Task not found" }),
      { status: 404, headers: { "Content-Type": "application/json" } },
    ));
    const engine = {
      getTaskStatus: vi.fn().mockResolvedValue({
        id: "task-late-replay",
        sessionId: "session-late",
        status: "completed",
        output: "done",
      }),
    };

    const response = await createAgentRoutes(engine as any).request("/stream/task-late-replay");

    expect(response.status).toBe(200);
    const body = await response.text();
    expect(body).toContain('"status":"completed"');
    expect(body).toContain("reconnect_done");
  });
});
