// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it, vi } from "vitest";
import { RemoteEmbeddingReindexWorker, embeddingReindexJobId } from "../remote-embedding-reindex.js";
import type { platformCronRequest } from "../../cron/platform-pull.js";

function setup(profile = "knowledge") {
  let intent = { generation: "generation-a", providerId: "synthetic-embedding", state: "pending", requestedAt: "2026-11-05T00:00:00Z" };
  const request = vi.fn(async (_url: string, _tenant: string, _path: string, _init?: RequestInit) => ({}));
  const query = vi.fn(async (_sql: string, values: unknown[]) => {
    if (values[2] === intent.generation && intent.state === "pending") intent = { ...intent, ...JSON.parse(String(values[1])) };
    return { rowCount: 1, rows: [] };
  });
  const repos = vi.fn(async () => ({ settings: {
    get: async () => JSON.stringify(intent), getProviderSettings: async () => ({ defaults: { embedding: "synthetic-embedding" } }),
  }, knowledgeBase: { list: async () => [{ id: "kb-a", tenantId: "tenant-a" }, { id: "kb-b", tenantId: "tenant-b" }] } }));
  const worker = new RemoteEmbeddingReindexWorker({ repos: repos as never, pool: async () => ({ query }) as never,
    request: request as unknown as typeof platformCronRequest, profile: () => profile, platformUrl: () => "http://platform.example.com" });
  return { worker, request, query, repos, state: () => intent, replace: (generation: string) => { intent = { ...intent, generation, state: "pending" }; } };
}

describe("durable remote embedding dispatch", () => {
  it("binds stable maintenance identities to generation, tenant and KB", () => {
    expect(embeddingReindexJobId("g", "a", "kb")).toBe(embeddingReindexJobId("g", "a", "kb"));
    expect(embeddingReindexJobId("g", "a", "kb")).not.toBe(embeddingReindexJobId("g", "b", "kb"));
    expect(embeddingReindexJobId("g", "a", "kb")).not.toBe(embeddingReindexJobId("g2", "a", "kb"));
  });
  it("dispatches each owned tenant through the shared platform client and marks only that generation", async () => {
    const fixture = setup(); await fixture.worker.flush();
    expect(fixture.request).toHaveBeenCalledTimes(2);
    expect(fixture.request.mock.calls[0]?.[1]).toBe("tenant-a");
    expect(fixture.request.mock.calls[1]?.[1]).toBe("tenant-b");
    expect(fixture.state().state).toBe("dispatched");
    expect(fixture.query.mock.calls[0]?.[0]).toContain("value->>'generation'=$3");
  });
  it("retains pending after a lost dispatch ACK and retries the same idempotency identity", async () => {
    const fixture = setup(); fixture.request.mockRejectedValueOnce(new Error("synthetic lost ACK"));
    await fixture.worker.flush(); const first = fixture.request.mock.calls[0];
    expect(fixture.state().state).toBe("pending");
    await fixture.worker.flush();
    expect(fixture.request.mock.calls[1]).toEqual(first);
    expect(fixture.state().state).toBe("dispatched");
  });
  it("does not overwrite a newer generation when a previous dispatch finishes", async () => {
    const fixture = setup(); fixture.request.mockImplementation(async () => { fixture.replace("generation-new"); return {}; });
    await fixture.worker.flush();
    expect(fixture.state()).toMatchObject({ generation: "generation-new", state: "pending" });
  });
  for (const profile of ["setup", "chat"]) {
    it(`${profile} never starts knowledge maintenance side effects`, async () => {
      const fixture = setup(profile); fixture.worker.start(); await fixture.worker.flush(); fixture.worker.stop();
      expect(fixture.repos).not.toHaveBeenCalled(); expect(fixture.request).not.toHaveBeenCalled();
    });
  }
});
