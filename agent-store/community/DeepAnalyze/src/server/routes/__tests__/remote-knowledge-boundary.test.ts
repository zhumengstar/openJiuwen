// SPDX-License-Identifier: Apache-2.0
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { Hono } from "hono";
import { randomBytes } from "node:crypto";
import type { AgentEngine } from "../../../services/agent/engine/agent-engine.js";
import { mountKnowledgeServiceProxy } from "../../knowledge-service.js";
import { knowledgePreprocessRoutes } from "../knowledge-preprocess.js";
import { createAgentRoutes } from "../agents.js";

const fixture = vi.hoisted(() => ({
  kbGet: vi.fn(), sessionGet: vi.fn(), sessionList: vi.fn(), sessionCreate: vi.fn(), messageCreate: vi.fn(),
  listTasks: vi.fn(), cancel: vi.fn(), runSingle: vi.fn(), ingest: vi.fn(),
  config: { knowledgeServiceUrl: "http://knowledge.example.com", dataDir: "/synthetic-data" },
}));
vi.mock("../../../core/config.js", () => ({ DEEPANALYZE_CONFIG: fixture.config }));
vi.mock("../../../store/repos/index.js", () => ({ getRepos: async () => ({
  forTenant: () => ({ knowledgeBase: { get: fixture.kbGet }, session: { get: fixture.sessionGet, list: fixture.sessionList } }),
  session: { create: fixture.sessionCreate }, message: { create: fixture.messageCreate },
}) }));
vi.mock("../../../services/agent/engine/agent-engine-factory.js", () => ({ getAgentEngine: async () => ({
  listSessionTasks: fixture.listTasks, cancel: fixture.cancel, runSingle: fixture.runSingle,
}) }));
vi.mock("../../../services/session/media-store.js", () => ({ MediaStore: { getMeta: async (_dir: string, _session: string, mediaId: string) => ({ mediaId, fileName: "synthetic.txt", mimeType: "text/plain", size: 1 }) } }));
vi.mock("../../knowledge-service.js", async (original) => ({ ...await original<typeof import("../../knowledge-service.js")>(), createSessionAttachmentKnowledgeBase: fixture.ingest }));

beforeEach(() => {
  vi.clearAllMocks();
  fixture.config.knowledgeServiceUrl = "http://knowledge.example.com";
  vi.stubEnv("KNOWLEDGE_SERVICE_SECRET", randomBytes(32).toString("hex"));
  fixture.kbGet.mockResolvedValue({ id: "kb-a", name: "Synthetic KB" });
  fixture.sessionGet.mockResolvedValue({ id: "session-a", title: "Synthetic session" });
  fixture.sessionList.mockResolvedValue([]);
  fixture.sessionCreate.mockResolvedValue({ id: "session-a" });
  fixture.messageCreate.mockResolvedValue({ id: "message-a" });
  fixture.listTasks.mockResolvedValue([]);
  fixture.ingest.mockRejectedValue(new Error("Synthetic knowledge outage"));
});
afterEach(() => { vi.unstubAllEnvs(); vi.unstubAllGlobals(); });

function app() {
  const instance = new Hono<{ Variables: { user: { id: string; orgId: string } } }>();
  instance.use("*", async (c, next) => { c.set("user", { id: "synthetic-user", orgId: "tenant-a" }); await next(); });
  return instance as unknown as Hono;
}

describe("remote-only knowledge execution boundary", () => {
  it("fails closed without a service URL instead of falling through to local knowledge execution", async () => {
    const instance = app();
    mountKnowledgeServiceProxy(instance, "");
    const local = vi.fn();
    instance.all("/api/knowledge/*", () => { local(); return new Response("local"); });
    expect((await instance.request("/api/knowledge/kbs")).status).toBe(503);
    expect((await instance.request("/api/preview/anchor/a")).status).toBe(503);
    expect((await instance.request("/api/search/knowledge/search?query=synthetic")).status).toBe(503);
    expect(local).not.toHaveBeenCalled();
  });

  it("keeps only exact Agent preprocessing paths in the authenticated BFF", async () => {
    const instance = app();
    mountKnowledgeServiceProxy(instance, "http://knowledge.example.com");
    instance.route("/api/knowledge", knowledgePreprocessRoutes);
    fixture.kbGet.mockResolvedValue(undefined);
    const remote = vi.fn(async () => new Response("{}")); vi.stubGlobal("fetch", remote);
    expect((await instance.request("/api/knowledge/kbs/kb-b/preprocess/status")).status).toBe(404);
    expect(remote).not.toHaveBeenCalled();
    await instance.request("/api/knowledge/kbs/kb-a/preprocess/unrelated");
    expect(remote).toHaveBeenCalledOnce();
  });

  it("refuses a new preprocessing task when the remote task state cannot be checked", async () => {
    const instance = app(); instance.route("/api/knowledge", knowledgePreprocessRoutes);
    fixture.sessionList.mockResolvedValue([{ id: "session-a", title: "[预处理] synthetic", kbScope: JSON.stringify({ kbId: "kb-a" }) }]);
    fixture.listTasks.mockRejectedValue(new Error("Synthetic engine outage"));
    const response = await instance.request("/api/knowledge/kbs/kb-a/preprocess", { method: "POST" });
    expect(response.status).toBe(503);
    expect(fixture.sessionCreate).not.toHaveBeenCalled();
    expect(fixture.runSingle).not.toHaveBeenCalled();
  });

  it("awaits the tenant/session-bound remote cancellation result", async () => {
    const instance = app(); instance.route("/api/knowledge", knowledgePreprocessRoutes);
    fixture.sessionList.mockResolvedValue([{ id: "session-a", title: "[预处理] synthetic", kbScope: JSON.stringify({ kbId: "kb-a" }) }]);
    fixture.listTasks.mockResolvedValue([{ id: "task-a", status: "running" }]);
    fixture.cancel.mockResolvedValue(false);
    const response = await instance.request("/api/knowledge/kbs/kb-a/preprocess/cancel", { method: "POST" });
    expect(await response.json()).toMatchObject({ cancelled: false });
    expect(fixture.cancel).toHaveBeenCalledWith("task-a", "session-a", "tenant-a");
  });

  for (const [path, method] of [["status", "GET"], ["cancel", "POST"]]) {
    it(`returns retryable unavailability for ${path} instead of inventing an idle task state`, async () => {
      const instance = app(); instance.route("/api/knowledge", knowledgePreprocessRoutes);
      fixture.sessionList.mockResolvedValue([{ id: "session-a", title: "[预处理] synthetic", kbScope: JSON.stringify({ kbId: "kb-a" }) }]);
      fixture.listTasks.mockRejectedValue(new Error("Synthetic engine outage"));
      const response = await instance.request(`/api/knowledge/kbs/kb-a/preprocess/${path}`, { method });
      expect(response.status).toBe(503);
      expect(await response.json()).toEqual({ error: "Agent task state unavailable", retryable: true });
      expect(fixture.cancel).not.toHaveBeenCalled();
    });
  }

  for (const path of ["/run", "/run-stream"]) {
    it(`${path} does not persist messages or submit Java without required document ingestion`, async () => {
      const instance = app();
      const engine = { runSingle: fixture.runSingle } as unknown as AgentEngine;
      instance.route("/api/agents", createAgentRoutes(engine));
      const response = await instance.request("/api/agents" + path, { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ sessionId: "session-a", input: "synthetic question", mediaIds: ["media-a"] }) });
      expect(response.status).toBe(503);
      expect(await response.json()).toMatchObject({ code: "ATTACHMENT_INGESTION_FAILED", retryable: true });
      expect(fixture.runSingle).not.toHaveBeenCalled();
      expect(fixture.messageCreate).not.toHaveBeenCalled();
    });
  }
});
