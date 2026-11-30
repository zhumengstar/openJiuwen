import { afterEach, describe, expect, it, vi } from "vitest";
import { AgentEngineClient } from "../src/services/agent/engine/agent-engine-client.js";
import { AgentEngineError } from "../src/services/agent/engine/agent-engine-errors.js";
import { RemoteAgentEngine } from "../src/services/agent/engine/remote-agent-engine.js";
import type { AgentTask } from "../src/services/agent/types.js";

afterEach(() => {
  vi.unstubAllGlobals();
  vi.restoreAllMocks();
});

describe("remote task continuation", () => {
  it("forwards the answer, target and idempotency key with request ownership", async () => {
    const fetchMock = vi.fn().mockResolvedValue(new Response(JSON.stringify({
      taskId: "task-1",
      status: "resumed",
      duplicate: false,
      streamUrl: "/api/agents/stream/task-1",
    }), { status: 202, headers: { "Content-Type": "application/json" } }));
    vi.stubGlobal("fetch", fetchMock);
    const client = new AgentEngineClient("http://engine", 1000, "secret");

    await expect(client.resumeTask(
      "task-1",
      "允许",
      "resume-key-1",
      "session-1",
      "tenant-1",
      "tool-1",
    )).resolves.toEqual({
      taskId: "task-1",
      status: "resumed",
      duplicate: false,
      streamUrl: "/api/agents/stream/task-1",
    });

    const [url, init] = fetchMock.mock.calls[0] as [string, RequestInit];
    expect(url).toBe("http://engine/api/agents/resume/task-1");
    expect(init.headers).toMatchObject({
      "X-Engine-Secret": "secret",
      "X-Da-Session-Id": "session-1",
      "X-Da-Tenant-Id": "tenant-1",
      "Idempotency-Key": "resume-key-1",
    });
    expect(JSON.parse(init.body as string)).toEqual({ answer: "允许", toolCallId: "tool-1" });
  });

  it("preserves resume-specific conflict codes and HTTP status", async () => {
    vi.stubGlobal("fetch", vi.fn().mockResolvedValue(new Response(JSON.stringify({
      error: "another continuation is already running",
      code: "ENGINE_RESUME_IN_FLIGHT",
    }), { status: 409, headers: { "Content-Type": "application/json" } })));
    const client = new AgentEngineClient("http://engine", 1000, "secret");

    const error = await client.resumeTask("task-1", "继续", "resume-key-2").catch((err) => err);
    expect(error).toBeInstanceOf(AgentEngineError);
    expect(error).toMatchObject({ code: "ENGINE_RESUME_IN_FLIGHT", httpStatus: 409 });
  });

  it("keeps remote continuation fields on an active task", async () => {
    const engine = Object.create(RemoteAgentEngine.prototype) as any;
    engine.client = {
      getTaskStatus: vi.fn().mockResolvedValue({
        status: "running",
        resumeState: "awaiting_answer",
        resumable: true,
        lastEventId: "task-1-17",
      }),
    };
    const local: AgentTask = {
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
      progress: [],
    };

    await expect(engine.reconcileTask(local, "tenant-1")).resolves.toMatchObject({
      id: "task-1",
      status: "running",
      resumeState: "awaiting_answer",
      resumable: true,
      lastEventId: "task-1-17",
    });
  });
});
