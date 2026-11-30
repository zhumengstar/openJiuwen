import { describe, expect, it, vi } from "vitest";
import { Hono } from "hono";
import { createAgentRoutes } from "../src/server/routes/agents.js";
import { taskEventBuffer } from "../src/services/agent/task-event-buffer.js";

function task() {
  return {
    id: "task-1",
    agentType: "general",
    status: "running",
    input: "input",
    output: null,
    error: null,
    parentId: null,
    sessionId: "session-1",
    createdAt: new Date(0).toISOString(),
    completedAt: null,
    resumeState: "awaiting_answer",
    resumable: true,
    lastEventId: "task-1-9",
    progress: [],
  };
}

describe("task resume route", () => {
  it("returns 202 and forwards the idempotency key to the engine", async () => {
    taskEventBuffer.push("task-1", "done", { taskId: "task-1", status: "awaiting_answer" });
    const engine = {
      getTaskStatus: vi.fn().mockResolvedValue(task()),
      resumeTask: vi.fn().mockResolvedValue({
        taskId: "task-1",
        status: "resumed",
        duplicate: false,
        streamUrl: "/api/agents/stream/task-1",
      }),
    };
    const app = new Hono();
    app.route("/api/agents", createAgentRoutes(engine as any));

    const response = await app.request("http://local/api/agents/resume/task-1", {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        "Idempotency-Key": "resume-key-1",
      },
      body: JSON.stringify({ answer: "继续", toolCallId: "tool-1" }),
    });
    expect(response.status).toBe(202);
    await expect(response.json()).resolves.toMatchObject({
      taskId: "task-1",
      status: "resumed",
      duplicate: false,
    });
    expect(taskEventBuffer.has("task-1")).toBe(false);
    expect(engine.resumeTask).toHaveBeenCalledWith(
      "task-1",
      "继续",
      "resume-key-1",
      "session-1",
      "default-user",
      "tool-1",
    );
  });

  it("rejects a missing idempotency key before invoking the engine", async () => {
    const engine = {
      getTaskStatus: vi.fn(),
      resumeTask: vi.fn(),
    };
    const app = new Hono();
    app.route("/api/agents", createAgentRoutes(engine as any));

    const response = await app.request("http://local/api/agents/resume/task-1", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ answer: "继续" }),
    });
    expect(response.status).toBe(400);
    await expect(response.json()).resolves.toMatchObject({ code: "ENGINE_VALIDATION" });
    expect(engine.getTaskStatus).not.toHaveBeenCalled();
    expect(engine.resumeTask).not.toHaveBeenCalled();
  });

  it("projects continuation fields in task responses", async () => {
    const engine = {
      listSessionTasks: vi.fn().mockResolvedValue([task()]),
    };
    const app = new Hono();
    app.route("/api/agents", createAgentRoutes(engine as any));

    const response = await app.request("http://local/api/agents/tasks/session-1");
    expect(response.status).toBe(200);
    await expect(response.json()).resolves.toEqual([expect.objectContaining({
      resumeState: "awaiting_answer",
      resumable: true,
      lastEventId: "task-1-9",
    })]);
  });
});
