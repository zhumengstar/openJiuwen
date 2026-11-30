// Copyright 2025-2026 钟河东 <zhonghedong@qq.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — Phase 8: 路由委托测试改为真实 HTTP 请求验证；Phase 9: Provider 测试不再委托 AgentEngine；合入 923 租户仓储测试桩与租户透传断言

import { describe, it, expect, vi, beforeEach } from "vitest";
import { createPluginRoutes } from "../plugins.js";
import { createAgentRoutes } from "../agents.js";
import { mcpRoutes } from "../mcp.js";
import { createSettingsRoutes } from "../settings.js";
import { sessionRoutes } from "../sessions.js";
import { taskEventBuffer } from '../../../services/agent/task-event-buffer.js';

let mockEngine: any;
let mockRepos: any;

vi.mock("../../../services/agent/engine/agent-engine-factory.js", () => ({
  getAgentEngine: vi.fn(async () => mockEngine),
}));

vi.mock("../../../store/repos/index.js", () => ({
  getRepos: vi.fn(async () => mockRepos),
}));

function request(router: any, path: string, init?: RequestInit) {
  return router.request(path, init);
}

function jsonInit(method: string, body?: unknown): RequestInit {
  return {
    method,
    headers: { "Content-Type": "application/json" },
    body: body === undefined ? undefined : JSON.stringify(body),
  };
}

const pluginState = {
  id: "p1",
  name: "Analysis Plugin",
  version: "1.0.0",
  description: "Analysis capabilities",
  author: "DeepAnalyze",
  enabled: true,
  loaded: true,
  config: {},
  toolNames: ["analyze"],
  agentTypes: ["analyst"],
  loadedAt: "2026-01-01T00:00:00.000Z",
  error: null,
};

const skillInfo = { id: "s1", name: "Deep Analysis", version: "1.0.0", loaded: true };
const skillDetail = {
  id: "s1",
  name: "Deep Analysis",
  prompt: "Analyze deeply",
  tools: ["analyze"],
  variables: ["topic"],
};

describe("Route -> Engine delegation", () => {
  beforeEach(() => {
    vi.clearAllMocks();
    mockEngine = {
      listPlugins: vi.fn().mockResolvedValue([pluginState]),
      getPlugin: vi.fn().mockResolvedValue(pluginState),
      registerPlugin: vi.fn().mockResolvedValue(pluginState),
      installPlugin: vi.fn().mockResolvedValue({ pluginId: "p1", installed: true }),
      installPluginZip: vi.fn().mockResolvedValue({ pluginId: "uploaded-plugin", installed: true }),
      discoverPlugins: vi.fn().mockResolvedValue([{ id: "d1", name: "Discovered", version: "1.0.0" }]),
      reloadPlugin: vi.fn(),
      unregisterPlugin: vi.fn(),
      updatePluginConfig: vi.fn(),
      listSkills: vi.fn().mockResolvedValue([skillInfo]),
      getSkill: vi.fn().mockResolvedValue(skillDetail),
      listTools: vi.fn().mockResolvedValue([{ name: "analyze", description: "Analyze", deferred: false, readOnly: true }]),
      connectMcp: vi.fn().mockResolvedValue({ success: true, status: { id: "srv1", status: "connected" } }),
      getMcpStatus: vi.fn().mockResolvedValue([{ id: "srv1", name: "MCP", status: "connected", toolCount: 2 }]),
      listWorkflows: vi.fn().mockResolvedValue([{
        workflowId: "wf-1",
        id: "wf-1",
        sessionId: "sess-1",
        goal: "Analyze",
        status: "completed",
        startTime: 1000,
        endTime: 2000,
        durationMs: 1000,
      }]),
      runSkill: vi.fn(() => ({
        next: vi.fn()
          .mockResolvedValueOnce({ value: { type: "progress" }, done: false })
          .mockResolvedValueOnce({
            value: {
              taskId: "task-skill",
              output: "Skill result",
              turnsUsed: 1,
              usage: { inputTokens: 10, outputTokens: 5 },
            },
            done: true,
          }),
      })),
    };
    mockRepos = {
      settings: {
        get: vi.fn().mockResolvedValue(JSON.stringify([{ id: "srv1", name: "MCP" }])),
        getProviderSettings: vi.fn().mockResolvedValue({
          providers: [{ id: "pv1", name: "GLM", endpoint: "https://example", apiKey: "key", enabled: true }],
          defaults: {},
        }),
      },
      session: {
        get: vi.fn().mockResolvedValue({ id: "sess-1", title: "Session" }),
      },
      message: {
        create: vi.fn().mockResolvedValue(undefined),
      },
      forTenant: vi.fn(() => mockRepos),
    };
  });

  it("GET /plugins delegates to engine.listPlugins()", async () => {
    const response = await request(createPluginRoutes(), "/plugins");
    expect(response.status).toBe(200);
    expect(await response.json()).toEqual({ plugins: [pluginState] });
    expect(mockEngine.listPlugins).toHaveBeenCalledTimes(1);
  });

  it("GET /plugins/:id delegates to engine.getPlugin()", async () => {
    const response = await request(createPluginRoutes(), "/plugins/p1");
    expect(response.status).toBe(200);
    expect(await response.json()).toEqual(pluginState);
    expect(mockEngine.getPlugin).toHaveBeenCalledWith("p1");
  });

  it("POST /plugins/register delegates to engine.registerPlugin()", async () => {
    const body = { id: "p1", name: "Analysis Plugin", version: "1.0.0", description: "Analysis capabilities" };
    const response = await request(createPluginRoutes(), "/plugins/register", jsonInit("POST", body));
    expect(response.status).toBe(201);
    expect(await response.json()).toEqual(pluginState);
    expect(mockEngine.registerPlugin).toHaveBeenCalledWith({
      id: "p1",
      name: "Analysis Plugin",
      version: "1.0.0",
      description: "Analysis capabilities",
      author: undefined,
      agents: undefined,
      defaultConfig: undefined,
    });
  });

  it("POST /plugins/:id/enable preserves the Java activation state", async () => {
    const result = {
      pluginId: "p1",
      success: true,
      desiredEnabled: true,
      enabled: true,
      active: false,
      activationStatus: "pending",
      generation: 4,
      updatedAt: "2026-11-17T01:02:03Z",
    };
    mockEngine.reloadPlugin.mockResolvedValue(result);

    const response = await request(createPluginRoutes(), "/plugins/p1/enable", jsonInit("POST"));

    expect(response.status).toBe(200);
    expect(await response.json()).toEqual(result);
    expect(mockEngine.reloadPlugin).toHaveBeenCalledWith("p1", "enable", "default-user");
  });

  it("DELETE /plugins/:id preserves the Java deletion state", async () => {
    const result = {
      pluginId: "p1",
      deleted: true,
      activationStatus: "deleted",
      active: false,
    };
    mockEngine.unregisterPlugin.mockResolvedValue(result);

    const response = await request(createPluginRoutes(), "/plugins/p1", { method: "DELETE" });

    expect(response.status).toBe(200);
    expect(await response.json()).toEqual(result);
    expect(mockEngine.unregisterPlugin).toHaveBeenCalledWith("p1", "default-user");
  });

  it("PUT /plugins/:id/config identifies TS-only metadata persistence", async () => {
    const result = {
      pluginId: "p1",
      success: true,
      config: { endpoint: "https://example.test" },
      configPersistence: "ts_metadata",
      runtimeApplied: false,
    };
    mockEngine.updatePluginConfig.mockResolvedValue(result);

    const response = await request(
      createPluginRoutes(),
      "/plugins/p1/config",
      jsonInit("PUT", { config: result.config }),
    );

    expect(response.status).toBe(200);
    expect(await response.json()).toEqual(result);
    expect(mockEngine.updatePluginConfig).toHaveBeenCalledWith("p1", result.config);
  });

  it("GET /skills delegates to engine.listSkills(pluginId)", async () => {
    const response = await request(createPluginRoutes(), "/skills?pluginId=p1");
    expect(response.status).toBe(200);
    expect(await response.json()).toEqual({ skills: [skillInfo] });
    expect(mockEngine.listSkills).toHaveBeenCalledWith("p1");
  });

  it("GET /skills/:id delegates to engine.getSkill()", async () => {
    const response = await request(createPluginRoutes(), "/skills/s1");
    expect(response.status).toBe(200);
    expect(await response.json()).toEqual(skillDetail);
    expect(mockEngine.getSkill).toHaveBeenCalledWith("s1");
  });

  it("POST /plugins/upload forwards multipart ZIP bytes without UTF-8 conversion", async () => {
    const form = new FormData();
    form.append("file", new File([new Uint8Array([0x50, 0x4b, 0xff])], "plugin.zip", { type: "application/zip" }));
    const response = await request(createPluginRoutes(), "/plugins/upload", { method: "POST", body: form });

    expect(response.status).toBe(201);
    expect(await response.json()).toEqual({ pluginId: "uploaded-plugin", installed: true });
    expect(Array.from(mockEngine.installPluginZip.mock.calls[0][0])).toEqual([0x50, 0x4b, 0xff]);
  });

  it("POST /plugins/upload rejects a non-ZIP file before invoking the engine", async () => {
    const form = new FormData();
    form.append("file", new File(["not zip"], "plugin.txt"));
    const response = await request(createPluginRoutes(), "/plugins/upload", { method: "POST", body: form });

    expect(response.status).toBe(400);
    expect(mockEngine.installPluginZip).not.toHaveBeenCalled();
  });

  it("POST /plugins/install delegates to engine.installPlugin(packagePath)", async () => {
    const response = await request(createPluginRoutes(), "/plugins/install", jsonInit("POST", { package: "/plugins/p1" }));
    expect(response.status).toBe(201);
    expect(await response.json()).toEqual({ pluginId: "p1", installed: true });
    expect(mockEngine.installPlugin).toHaveBeenCalledWith("/plugins/p1");
  });

  it("POST /plugins/discover delegates to engine.discoverPlugins(searchPaths)", async () => {
    const response = await request(createPluginRoutes(), "/plugins/discover", jsonInit("POST", { searchPaths: ["/plugins"] }));
    expect(response.status).toBe(200);
    expect(await response.json()).toEqual({ plugins: [{ id: "d1", name: "Discovered", version: "1.0.0" }] });
    expect(mockEngine.discoverPlugins).toHaveBeenCalledWith(["/plugins"]);
  });

  it("GET /tools delegates to engine.listTools()", async () => {
    const response = await request(createAgentRoutes(mockEngine), "/tools");
    expect(response.status).toBe(200);
    expect(await response.json()).toEqual({ tools: [{ name: "analyze", description: "Analyze", deferred: false, readOnly: true }] });
    expect(mockEngine.listTools).toHaveBeenCalledTimes(1);
  });

  it("POST /run-skill delegates execution to engine.runSkill()", async () => {
    const body = {
      sessionId: "sess-1",
      skillId: "s1",
      variables: { topic: "deep analysis" },
      input: "Analyze the repository",
      kbId: "kb-1",
    };
    const response = await request(createAgentRoutes(mockEngine), "/run-skill", jsonInit("POST", body));

    expect(response.status).toBe(200);
    expect(await response.json()).toMatchObject({
      taskId: "task-skill",
      status: "completed",
      output: "Skill result",
      skillName: "Deep Analysis",
    });
    expect(mockEngine.getSkill).toHaveBeenCalledWith("s1", "default-user");
    expect(mockEngine.runSkill).toHaveBeenCalledWith({
      sessionId: "sess-1",
      tenantId: "default-user",
      skillId: "s1",
      variables: { topic: "deep analysis" },
      input: "Analyze the repository",
      kbId: "kb-1",
      useAgentSkills: undefined,
    });
    expect(mockRepos.message.create).toHaveBeenCalledWith("sess-1", "user", "[Skill: Deep Analysis] Analyze the repository");
    expect(mockRepos.message.create).toHaveBeenCalledWith("sess-1", "assistant", "Skill result");
  });

  it("POST /run-skill rejects a disabled agent skill before execution or message writes", async () => {
    mockRepos.agentSkill = {
      get: vi.fn().mockResolvedValue({ id: "disabled-skill", name: "Disabled", isActive: false }),
    };

    const response = await request(
      createAgentRoutes(mockEngine),
      "/run-skill",
      jsonInit("POST", {
        sessionId: "sess-1",
        skillId: "disabled-skill",
        useAgentSkills: true,
        input: "This must not execute",
      }),
    );

    expect(response.status).toBe(409);
    expect(await response.json()).toEqual({ error: 'Agent skill "disabled-skill" is disabled.' });
    expect(mockRepos.agentSkill.get).toHaveBeenCalledWith("disabled-skill");
    expect(mockEngine.runSkill).not.toHaveBeenCalled();
    expect(mockRepos.message.create).not.toHaveBeenCalled();
  });

  it("POST /run persists an assistant message when Java is awaiting an answer", async () => {
    mockEngine.runSingle = vi.fn().mockResolvedValue({
      taskId: "task-await",
      status: "awaiting_answer",
      output: "",
      question: "Which source should I search?",
      options: ["Knowledge base", "Web"],
      toolCallsCount: 0,
      turnsUsed: 1,
      usage: { inputTokens: 10, outputTokens: 5 },
    });

    const response = await request(
      createAgentRoutes(mockEngine),
      "/run",
      jsonInit("POST", { sessionId: "sess-1", input: "Search the knowledge base" }),
    );

    expect(response.status).toBe(200);
    expect(await response.json()).toMatchObject({
      taskId: "task-await",
      status: "awaiting_answer",
      output: "",
      question: "Which source should I search?",
      options: ["Knowledge base", "Web"],
    });
    expect(mockRepos.message.create).toHaveBeenNthCalledWith(
      2,
      "sess-1",
      "assistant",
      "Which source should I search?",
      {
        draft: false,
        taskId: "task-await",
        awaitingAnswer: true,
        options: ["Knowledge base", "Web"],
      },
    );
  });

  it("POST /cancel/:taskId maps an engine rejection to 404", async () => {
    mockEngine.cancel = vi.fn().mockResolvedValue(false);
    mockEngine.getTaskStatus = vi.fn().mockResolvedValue({ id: 'not-found', sessionId: 'owned-session' });

    const response = await request(
      createAgentRoutes(mockEngine),
      "/cancel/not-found",
      jsonInit("POST"),
    );

    expect(response.status).toBe(404);
    expect(mockEngine.cancel).toHaveBeenCalledWith("not-found", 'owned-session', 'default-user');
  });

  it('rejects buffered replay and control actions when the task is not owned', async () => {
    taskEventBuffer.push('foreign-task', 'content_delta', { delta: 'private' }, 'java-cursor');
    mockEngine.getTaskStatus = vi.fn().mockResolvedValue(null);
    mockEngine.cancel = vi.fn();
    mockEngine.resolveUserAnswer = vi.fn();
    mockEngine.injectMessage = vi.fn();
    const router = createAgentRoutes(mockEngine);
    for (const [path, init] of [
      ['/stream/foreign-task', undefined],
      ['/cancel/foreign-task', jsonInit('POST')],
      ['/message/foreign-task', jsonInit('POST', { answer: 'yes' })],
      ['/inject/foreign-task', jsonInit('POST', { message: 'continue' })],
    ] as const) {
      const response = await request(router, path, init);
      expect(response.status).toBe(404);
      expect(await response.text()).not.toContain('private');
    }
    expect(mockEngine.cancel).not.toHaveBeenCalled();
    expect(mockEngine.resolveUserAnswer).not.toHaveBeenCalled();
    expect(mockEngine.injectMessage).not.toHaveBeenCalled();
  });

  it("POST /mcp/connect/:id delegates to engine.connectMcp()", async () => {
    const response = await request(mcpRoutes, "/connect/srv1", jsonInit("POST"));
    expect(response.status).toBe(200);
    expect(await response.json()).toEqual({ success: true, status: { id: "srv1", status: "connected" } });
    expect(mockEngine.connectMcp).toHaveBeenCalledWith("srv1");
  });

  it("GET /mcp/status delegates to engine.getMcpStatus()", async () => {
    const response = await request(mcpRoutes, "/status");
    expect(response.status).toBe(200);
    expect(await response.json()).toEqual([{ id: "srv1", name: "MCP", status: "connected", toolCount: 2 }]);
    expect(mockEngine.getMcpStatus).toHaveBeenCalledTimes(1);
  });

  it("GET /sessions/:id/workflows delegates to engine.listWorkflows()", async () => {
    const response = await request(sessionRoutes, "/sess-1/workflows");
    expect(response.status).toBe(200);
    const body = await response.json();
    expect(body.sessionId).toBe("sess-1");
    expect(body.workflows[0].workflowId).toBe("wf-1");
    expect(mockEngine.listWorkflows).toHaveBeenCalledWith("sess-1", "default-user");
  });
});
