// SPDX-License-Identifier: Apache-2.0
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { Hono } from "hono";
import { randomBytes } from "node:crypto";
import { knowledgePreprocessRoutes } from "../knowledge-preprocess.js";

const fixture = vi.hoisted(() => ({
  config: { knowledgeServiceUrl: "http://knowledge.example.com", dataDir: "/synthetic-data" },
  kbGet: vi.fn(),
  sessionList: vi.fn(),
  sessionCreate: vi.fn(),
  messageList: vi.fn(),
  messageCreate: vi.fn(),
  listTasks: vi.fn(),
  runSingle: vi.fn(),
  cancel: vi.fn(),
}));

vi.mock("../../../core/config.js", () => ({ DEEPANALYZE_CONFIG: fixture.config }));
vi.mock("../../../store/repos/index.js", () => ({
  getRepos: async () => ({
    forTenant: () => ({
      knowledgeBase: { get: fixture.kbGet },
      session: { list: fixture.sessionList },
      message: { list: fixture.messageList },
    }),
    session: { create: fixture.sessionCreate },
    message: { create: fixture.messageCreate },
  }),
}));
vi.mock("../../../services/agent/engine/agent-engine-factory.js", () => ({
  getAgentEngine: async () => ({
    listSessionTasks: fixture.listTasks,
    runSingle: fixture.runSingle,
    cancel: fixture.cancel,
  }),
}));

beforeEach(() => {
  vi.clearAllMocks();
  vi.stubEnv("KNOWLEDGE_SERVICE_SECRET", randomBytes(32).toString("hex"));
  fixture.kbGet.mockResolvedValue({ id: "kb-a", name: "Synthetic KB" });
  fixture.sessionList.mockResolvedValue([]);
  fixture.sessionCreate.mockResolvedValue({ id: "session-a" });
  fixture.messageList.mockResolvedValue([]);
  fixture.listTasks.mockResolvedValue([]);
});

afterEach(() => {
  vi.unstubAllEnvs();
  vi.unstubAllGlobals();
});

function app() {
  const instance = new Hono<{ Variables: { user: { id: string; orgId: string } } }>();
  instance.use("*", async (c, next) => {
    c.set("user", { id: "synthetic-user", orgId: "tenant-a" });
    await next();
  });
  instance.route("/api/knowledge", knowledgePreprocessRoutes);
  return instance as unknown as Hono;
}

describe("knowledge preprocessing status normalization", () => {
  it("does not start a second task while Java is awaiting an answer", async () => {
    const instance = app();
    fixture.sessionList.mockResolvedValue([
      { id: "session-a", title: "[预处理] Synthetic KB", kbScope: JSON.stringify({ kbId: "kb-a" }) },
    ]);
    fixture.listTasks.mockResolvedValue([{ id: "task-a", status: "awaiting_answer" }]);

    const response = await instance.request("/api/knowledge/kbs/kb-a/preprocess", { method: "POST" });

    expect(response.status).toBe(409);
    expect(fixture.sessionCreate).not.toHaveBeenCalled();
    expect(fixture.runSingle).not.toHaveBeenCalled();
  });

  it("keeps resumeState active in preprocessing status", async () => {
    const instance = app();
    fixture.sessionList.mockResolvedValue([
      { id: "session-a", title: "[预处理] Synthetic KB", kbScope: JSON.stringify({ kbId: "kb-a" }) },
    ]);
    fixture.listTasks.mockResolvedValue([
      { id: "task-a", status: "completed", resumeState: "awaiting_answer" },
    ]);

    const response = await instance.request("/api/knowledge/kbs/kb-a/preprocess/status");

    expect(response.status).toBe(200);
    expect(await response.json()).toMatchObject({ running: true, sessionId: "session-a" });
  });

  it("does not treat an awaiting_answer resolution as preprocessing completion", async () => {
    const instance = app();
    const fetchMock = vi.fn();
    vi.stubGlobal("fetch", fetchMock);
    fixture.runSingle.mockResolvedValue({
      taskId: "task-a",
      status: "awaiting_answer",
      output: "",
      toolCallsCount: 0,
      turnsUsed: 1,
      usage: { inputTokens: 1, outputTokens: 1 },
    });

    const response = await instance.request("/api/knowledge/kbs/kb-a/preprocess", { method: "POST" });
    await new Promise((resolve) => setImmediate(resolve));

    expect(response.status).toBe(200);
    expect(fixture.messageCreate).toHaveBeenCalledOnce();
    expect(fetchMock).not.toHaveBeenCalled();
  });

  it("scopes the remote run without sending dead toolsOverride data", async () => {
    const instance = app();

    await instance.request("/api/knowledge/kbs/kb-a/preprocess", { method: "POST" });

    expect(fixture.runSingle.mock.calls[0]?.[0]).toEqual({
      input: expect.stringContaining("全量深度预处理"),
      agentType: "general",
      sessionId: "session-a",
      tenantId: "tenant-a",
      scope: { kbIds: ["kb-a"] },
    });
  });
});
