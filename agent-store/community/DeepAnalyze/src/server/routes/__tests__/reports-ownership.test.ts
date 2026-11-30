import { Hono } from "hono";
import { beforeEach, describe, expect, it, vi } from "vitest";
import { createReportRoutes } from "../reports.js";

// Entirely synthetic identities and records; no database is opened.
const fixture = vi.hoisted(() => ({
  sessionGet: vi.fn(), messageList: vi.fn(), pageGet: vi.fn(), kbGet: vi.fn(), query: vi.fn(), anchorGet: vi.fn(), docGet: vi.fn(),
}));
vi.mock("../../../store/repos/index.js", () => ({ getRepos: async () => ({
  message: { list: fixture.messageList }, wikiPage: { getById: fixture.pageGet },
  anchor: { getById: fixture.anchorGet }, document: { getById: fixture.docGet },
  forTenant: () => ({ session: { get: fixture.sessionGet }, knowledgeBase: { get: fixture.kbGet } }),
}) }));
vi.mock("../../../store/pg.js", () => ({ getPool: async () => ({ query: fixture.query }) }));
vi.mock("../../../services/display-resolver.js", () => ({ DisplayResolver: class { async resolveBatch() { return {}; } } }));

function app() {
  const app = new Hono<{ Variables: { user: { orgId: string } } }>();
  app.use("*", async (c, next) => { c.set("user", { orgId: "tenant-a" }); await next(); });
  app.route("/", createReportRoutes());
  return app;
}
beforeEach(() => {
  vi.clearAllMocks();
  fixture.sessionGet.mockResolvedValue(undefined);
  fixture.query.mockResolvedValue({ rows: [] });
});

describe("report BFF ownership", () => {
  it("rejects a foreign session before reading any messages or reports", async () => {
    const res = await app().request("/sessions/session-b/reports");
    expect(res.status).toBe(404);
    expect(fixture.messageList).not.toHaveBeenCalled();
    expect(fixture.pageGet).not.toHaveBeenCalled();
  });
  it("does not expose a foreign KB report referenced in an owned session", async () => {
    fixture.sessionGet.mockResolvedValue({ id: "session-a" });
    fixture.messageList.mockResolvedValue([{ role: "assistant", metadata: { reportId: "report-b" } }]);
    fixture.pageGet.mockResolvedValue({ id: "report-b", kb_id: "kb-b", page_type: "report" });
    fixture.kbGet.mockResolvedValue(undefined);
    const res = await app().request("/sessions/session-a/reports");
    expect(await res.json()).toMatchObject({ reports: [], totalCount: 0 });
  });
  it("restricts pushed contents by session tenant inside SQL", async () => {
    expect((await app().request("/pushed-by-kb")).status).toBe(200);
    expect(fixture.query).toHaveBeenCalledWith(expect.stringContaining("s.tenant_id = $1"), ["tenant-a"]);
  });
  it("keeps same-tenant cross-KB sources while omitting foreign-tenant references", async () => {
    fixture.pageGet.mockResolvedValue({ id: "report-a", kb_id: "kb-report", page_type: "report", content: "[own](#anchor:anchor-own) [foreign](#anchor:anchor-foreign)" });
    fixture.kbGet.mockImplementation(async (id) => ["kb-report", "kb-source"].includes(id) ? { id } : undefined);
    fixture.anchorGet.mockImplementation(async (id) => ({ id, doc_id: id === "anchor-own" ? "doc-own" : "doc-foreign", content_preview: id }));
    fixture.docGet.mockImplementation(async (id) => ({ id, kb_id: id === "doc-own" ? "kb-source" : "kb-foreign" }));
    const response = await app().request("/reports/report-a/sources");
    expect(response.status).toBe(200);
    expect(await response.json()).toMatchObject({ sources: [{ docId: "doc-own", anchors: [{ id: "anchor-own" }] }] });
    expect(fixture.kbGet).toHaveBeenCalledWith("kb-source");
    expect(fixture.kbGet).toHaveBeenCalledWith("kb-foreign");
  });
});
