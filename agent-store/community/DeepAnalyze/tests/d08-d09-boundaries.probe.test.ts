import { Hono } from "hono";
import { beforeEach, describe, expect, it, vi } from "vitest";
import { proxyRemoteStream } from "../src/server/routes/agent-stream-adapter.js";
import { createAgentRoutes } from "../src/server/routes/agents.js";
import type { ReplayFrame } from "../src/server/routes/replay-metadata.js";
import {
  AGENT_ENGINE_ERROR_CODES,
  AgentEngineError,
} from "../src/services/agent/engine/agent-engine-errors.js";
import {
  clearAgentEngineTaskIds,
  setAgentEngineTaskId,
} from "../src/services/agent/engine/agent-task-id-mapper.js";

const proxyStreamMock = vi.hoisted(() => vi.fn());
const reposMock = vi.hoisted(() => ({
  agentTask: { get: vi.fn(), updateStatus: vi.fn() },
  message: { list: vi.fn(), updateContent: vi.fn() },
}));

vi.mock("../src/store/repos/index.js", () => ({
  getRepos: async () => ({ ...reposMock, forTenant: () => reposMock }),
}));

vi.mock("../src/services/agent/engine/agent-task-id-mapper.js", async (importOriginal) => {
  const actual = await importOriginal<typeof import("../src/services/agent/engine/agent-task-id-mapper.js")>();
  return {
    ...actual,
    resolveAgentEngineTaskMapping: async (taskId: string) => {
      const engineTaskId = actual.getAgentEngineTaskId(taskId);
      return engineTaskId
        ? { engineTaskId, sessionId: actual.getAgentEngineTaskSessionId(taskId) }
        : undefined;
    },
  };
});

vi.mock("../src/services/agent/engine/agent-engine-client.js", async (importOriginal) => ({
  ...await importOriginal<typeof import("../src/services/agent/engine/agent-engine-client.js")>(),
  AgentEngineClient: class {
    proxyStream = proxyStreamMock;
  },
}));

// Keep this probe focused on replay identity, not local artifact materialization.
vi.mock("../src/services/session/pushed-content-store.js", () => ({
  materializePushedContentCard: (card: unknown) => card,
}));

function createStreamApp() {
  const app = new Hono();
  app.get("/stream/:taskId", (c) => proxyRemoteStream(
    c,
    c.req.param("taskId"),
    c.req.header("Last-Event-ID"),
    c.req.query("sessionId"),
    c.req.query("tenantId"),
  ));
  return app;
}

function syntheticIncrement(output: string) {
  const card = { type: "markdown", title: "D08 identical push", data: "same body" };
  return new Response([
    `event: push_content\ndata: ${JSON.stringify(card)}`,
    `event: done\ndata: ${JSON.stringify({ taskId: "task-java", status: "completed", output })}`,
    "",
  ].join("\n\n"), { headers: { "Content-Type": "text/event-stream" } });
}

function emittedPushCount(body: string) {
  return body.split(/\r?\n\r?\n/).filter((frame) => /^event: push_content$/m.test(frame)).length;
}

function waitingTask() {
  return {
    id: "task-d09",
    agentType: "general",
    status: "running",
    input: "synthetic multi-permission task",
    output: null,
    error: null,
    parentId: null,
    sessionId: "session-d09",
    createdAt: new Date(0).toISOString(),
    completedAt: null,
    resumeState: "awaiting_answer",
    resumable: true,
    lastEventId: "task-d09-9",
    progress: [],
  };
}

describe("D08/D09 isolated boundary probes", () => {
  beforeEach(() => {
    vi.clearAllMocks();
    clearAgentEngineTaskIds();
  });

  it("D08 independent no-ID increments retain both identical push occurrences and replay stays idempotent", async () => {
    setAgentEngineTaskId("task-d08", "task-java", "session-d08");
    reposMock.agentTask.get.mockResolvedValue({ id: "task-d08", sessionId: "session-d08" });
    let persistedMetadata: Record<string, unknown> = { taskId: "task-d08", events: [] };
    let persistedContent = "";
    reposMock.message.list.mockImplementation(async () => [{
      id: "assistant-d08",
      role: "assistant",
      content: persistedContent,
      metadata: JSON.stringify(persistedMetadata),
    }]);
    proxyStreamMock.mockResolvedValueOnce(syntheticIncrement("first"));
    const app = createStreamApp();

    const firstResponse = await app.request("/stream/task-d08?sessionId=session-d08");
    const firstBody = await firstResponse.text();
    const firstMetadata = structuredClone(reposMock.message.updateContent.mock.calls.at(-1)![2]);
    const firstPushFrames = firstMetadata.remoteReplayFrames.filter(
      (frame: ReplayFrame) => frame.event === "push_content",
    );

    persistedMetadata = firstMetadata;
    persistedContent = "first";
    proxyStreamMock.mockResolvedValueOnce(syntheticIncrement("second"));
    const secondResponse = await app.request("/stream/task-d08?sessionId=session-d08", {
      headers: { "Last-Event-ID": "synthetic-first-increment" },
    });
    const secondBody = await secondResponse.text();
    const secondMetadata = reposMock.message.updateContent.mock.calls.at(-1)![2];
    const secondPushFrames = secondMetadata.remoteReplayFrames.filter(
      (frame: ReplayFrame) => frame.event === "push_content",
    );
    const secondIncrementPushFrame = secondPushFrames.find(
      (frame: ReplayFrame) => !firstPushFrames.some((firstFrame: ReplayFrame) => firstFrame.id === frame.id),
    );
    const actual = {
      streamedPushCards: emittedPushCount(firstBody) + emittedPushCount(secondBody),
      firstPersistedPushFrames: firstPushFrames.length,
      secondPersistedPushFrames: secondPushFrames.length,
      secondPersistedCards: secondMetadata.pushedContents.length,
      secondPersistedPushEvents: secondMetadata.events.filter((event: any) => event.type === "pushed").length,
      distinctPersistedPushFrameIds: new Set(secondPushFrames.map((frame: ReplayFrame) => frame.id)).size,
      occurrenceCollision: !secondIncrementPushFrame,
      firstPushFrameId: firstPushFrames[0]?.id,
      secondIncrementPushFrameId: secondIncrementPushFrame?.id,
      persistedPushFrameIds: secondPushFrames.map((frame: ReplayFrame) => frame.id),
    };
    console.log(`D08_ACTUAL ${JSON.stringify(actual)}`);

    expect(actual).toMatchObject({
      streamedPushCards: 2,
      firstPersistedPushFrames: 1,
      secondPersistedPushFrames: 2,
      secondPersistedCards: 2,
      secondPersistedPushEvents: 2,
      distinctPersistedPushFrameIds: 2,
      occurrenceCollision: false,
    });

    persistedMetadata = secondMetadata;
    persistedContent = "second";
    const card = { type: "markdown", title: "D08 identical push", data: "same body" };
    proxyStreamMock.mockResolvedValueOnce(new Response([
      `event: push_content\ndata: ${JSON.stringify(card)}`,
      `event: push_content\ndata: ${JSON.stringify(card)}`,
      `event: done\ndata: ${JSON.stringify({ taskId: "task-java", status: "completed", output: "second" })}`,
      "",
    ].join("\n\n"), { headers: { "Content-Type": "text/event-stream" } }));
    const replayResponse = await app.request("/stream/task-d08?sessionId=session-d08");
    await replayResponse.text();
    const replayedMetadata = reposMock.message.updateContent.mock.calls.at(-1)![2];
    expect(replayedMetadata.remoteReplayFrames.filter((frame: ReplayFrame) => frame.event === "push_content")).toHaveLength(2);
    expect(replayedMetadata.pushedContents).toHaveLength(2);
    expect(replayedMetadata.events.filter((event: any) => event.type === "pushed")).toHaveLength(2);
  });

  it("D09 forwards the target-required engine error when a generic resume omits toolCallId", async () => {
    const engine = {
      getTaskStatus: vi.fn().mockResolvedValue(waitingTask()),
      resumeTask: vi.fn().mockRejectedValue(new AgentEngineError(
        AGENT_ENGINE_ERROR_CODES.toolCallTargetRequired,
        "Multiple pending confirmations require toolCallId",
      )),
    };
    const app = new Hono();
    app.route("/api/agents", createAgentRoutes(engine as any));

    const response = await app.request("http://local/api/agents/resume/task-d09", {
      method: "POST",
      headers: { "Content-Type": "application/json", "Idempotency-Key": "d09-missing-target" },
      body: JSON.stringify({ answer: "允许" }),
    });

    expect(response.status).toBe(409);
    await expect(response.json()).resolves.toMatchObject({
      code: "ENGINE_TOOL_CALL_TARGET_REQUIRED",
      error: "Multiple pending confirmations require toolCallId",
    });
    expect(engine.resumeTask).toHaveBeenCalledWith(
      "task-d09", "允许", "d09-missing-target", "session-d09", "default-user", undefined,
    );
  });

  it.each(["call-1", "call-2"])("D09 resumes the explicitly selected pending permission %s", async (toolCallId) => {
    const engine = {
      getTaskStatus: vi.fn().mockResolvedValue(waitingTask()),
      resumeTask: vi.fn().mockResolvedValue({
        taskId: "task-d09",
        status: "resumed",
        duplicate: false,
        streamUrl: "/api/agents/stream/task-d09",
      }),
    };
    const app = new Hono();
    app.route("/api/agents", createAgentRoutes(engine as any));

    const response = await app.request("http://local/api/agents/resume/task-d09", {
      method: "POST",
      headers: { "Content-Type": "application/json", "Idempotency-Key": `d09-${toolCallId}` },
      body: JSON.stringify({ answer: "允许", toolCallId }),
    });

    expect(response.status).toBe(202);
    await expect(response.json()).resolves.toMatchObject({ taskId: "task-d09", status: "resumed" });
    expect(engine.resumeTask).toHaveBeenCalledWith(
      "task-d09", "允许", `d09-${toolCallId}`, "session-d09", "default-user", toolCallId,
    );
  });
});
