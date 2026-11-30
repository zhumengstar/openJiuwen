import { beforeEach, describe, expect, it, vi } from "vitest";
import { mcpRoutes } from "../mcp.js";

const mocks = vi.hoisted(() => ({
  get: vi.fn(),
  set: vi.fn(),
  connectMcp: vi.fn(),
  getMcpStatus: vi.fn(),
}));

vi.mock("../../../store/repos/index.js", () => ({
  getRepos: vi.fn(async () => ({ settings: { get: mocks.get, set: mocks.set } })),
}));
vi.mock("../../../services/agent/engine/agent-engine-factory.js", () => ({
  getAgentEngine: vi.fn(async () => ({
    connectMcp: mocks.connectMcp,
    getMcpStatus: mocks.getMcpStatus,
  })),
}));

const validServer = {
  id: "synthetic-mcp",
  name: "Synthetic MCP",
  type: "streamable-http",
  url: "http://mcp.internal/mcp",
  enabled: true,
};

function post(data: unknown) {
  return mcpRoutes.request("/", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(data),
  });
}

function persistedServer(call = 0): Record<string, any> {
  const [key, raw] = mocks.set.mock.calls[call];
  expect(key).toBe("mcp_servers");
  return JSON.parse(raw)[0];
}

function nestedParams(depth: number): Record<string, unknown> {
  let value: Record<string, unknown> = {};
  for (let index = 0; index < depth; index += 1) {
    value = { value };
  }
  return value;
}

describe("MCP configuration contract", () => {
  beforeEach(() => {
    vi.clearAllMocks();
    mocks.get.mockResolvedValue(null);
    mocks.set.mockResolvedValue(undefined);
  });

  it("persists the complete Java snapshot fields while masking secrets in API responses", async () => {
    const response = await post({
      ...validServer,
      authHeaders: { Authorization: "Bearer synthetic-auth-secret" },
      env: { MCP_TOKEN: "synthetic-env-secret" },
      callTimeoutSeconds: 12.5,
      params: { region: "cn-test", nested: { retries: 2 } },
    });

    expect(response.status).toBe(200);
    expect(await response.json()).toMatchObject({
      ...validServer,
      authHeaders: { Authorization: "" },
      env: { MCP_TOKEN: "" },
      callTimeoutSeconds: 12.5,
      params: { region: "cn-test", nested: { retries: 2 } },
    });
    expect(persistedServer()).toMatchObject({
      authHeaders: { Authorization: "Bearer synthetic-auth-secret" },
      env: { MCP_TOKEN: "synthetic-env-secret" },
      callTimeoutSeconds: 12.5,
      params: { region: "cn-test", nested: { retries: 2 } },
    });

    mocks.get.mockResolvedValue(mocks.set.mock.calls[0][1]);
    const list = await mcpRoutes.request("/");
    const body = await list.text();
    expect(body).not.toContain("synthetic-auth-secret");
    expect(body).not.toContain("synthetic-env-secret");
    expect(JSON.parse(body)[0]).toMatchObject({
      authHeaders: { Authorization: "" },
      env: { MCP_TOKEN: "" },
      callTimeoutSeconds: 12.5,
    });
  });

  it("preserves masked or omitted secrets on edit and supports explicit clearing", async () => {
    mocks.get.mockResolvedValue(JSON.stringify([{
      ...validServer,
      authHeaders: { Authorization: "Bearer original-secret" },
      env: { MCP_TOKEN: "original-env-secret" },
      callTimeoutSeconds: 20,
      params: { original: true },
    }]));

    const rotated = await post({
      ...validServer,
      name: "Edited MCP",
      authHeaders: { Authorization: "", "X-Api-Key": "rotated-secret" },
      env: { MCP_TOKEN: "" },
      callTimeoutSeconds: 30,
      params: { updated: true },
    });
    expect(rotated.status).toBe(200);
    expect(persistedServer()).toMatchObject({
      name: "Edited MCP",
      authHeaders: { Authorization: "Bearer original-secret", "X-Api-Key": "rotated-secret" },
      env: { MCP_TOKEN: "original-env-secret" },
      callTimeoutSeconds: 30,
      params: { updated: true },
    });

    mocks.get.mockResolvedValue(mocks.set.mock.calls[0][1]);
    const omitted = await post({ ...validServer, enabled: false });
    expect(omitted.status).toBe(200);
    expect(persistedServer(1)).toMatchObject({
      enabled: false,
      authHeaders: { Authorization: "Bearer original-secret", "X-Api-Key": "rotated-secret" },
      env: { MCP_TOKEN: "original-env-secret" },
    });

    mocks.get.mockResolvedValue(mocks.set.mock.calls[1][1]);
    const cleared = await post({
      ...validServer,
      authHeaders: {},
      env: {},
    });
    expect(cleared.status).toBe(200);
    expect(persistedServer(2).authHeaders).toBeUndefined();
    expect(persistedServer(2).env).toBeUndefined();
  });

  it("does not return legacy unknown secret fields to browser clients", async () => {
    mocks.get.mockResolvedValue(JSON.stringify([{
      ...validServer,
      legacyToken: "synthetic-legacy-secret",
      authHeaders: { Authorization: "Bearer synthetic-header-secret" },
    }]));
    const response = await mcpRoutes.request("/");
    const body = await response.text();
    expect(body).not.toContain("legacyToken");
    expect(body).not.toContain("synthetic-legacy-secret");
    expect(body).not.toContain("synthetic-header-secret");
  });

  it("does not return legacy params.env secrets to browser clients", async () => {
    mocks.get.mockResolvedValue(JSON.stringify([{
      ...validServer,
      params: {
        region: "cn-test",
        env: { MCP_TOKEN: "synthetic-params-env-secret" },
      },
    }]));
    const response = await mcpRoutes.request("/");
    const body = await response.text();
    expect(response.status).toBe(200);
    expect(body).not.toContain("synthetic-params-env-secret");
    expect(JSON.parse(body)[0].params).toEqual({ region: "cn-test" });
  });

  it.each([
    ["authHeaders array", { authHeaders: [] }],
    ["non-string auth header", { authHeaders: { Authorization: 42 } }],
    ["unknown empty secret", { authHeaders: { Authorization: "" } }],
    ["too many auth headers", { authHeaders: Object.fromEntries(Array.from({ length: 51 }, (_, i) => [`X-${i}`, "value"])) }],
    ["oversized auth header", { authHeaders: { Authorization: "x".repeat(8193) } }],
    ["zero timeout", { callTimeoutSeconds: 0 }],
    ["non-numeric timeout", { callTimeoutSeconds: "30" }],
    ["excessive timeout", { callTimeoutSeconds: 3601 }],
    ["params array", { params: [] }],
    ["params scalar", { params: "invalid" }],
    ["params.env secrets", { params: { env: { MCP_TOKEN: "synthetic-secret" } } }],
    ["oversized params", { params: { value: "x".repeat(64 * 1024) } }],
    ["excessively nested params", { params: nestedParams(11) }],
    ["oversized request body", { padding: "x".repeat(128 * 1024) }],
    ["non-boolean enabled", { enabled: "true" }],
  ])("rejects %s before persistence", async (_label, override) => {
    const response = await post({ ...validServer, ...override });
    expect(response.status).toBe(400);
    expect(mocks.set).not.toHaveBeenCalled();
  });

  it("keeps connection confirmation explicitly unverified", async () => {
    mocks.get.mockResolvedValue(JSON.stringify([validServer]));
    mocks.connectMcp.mockResolvedValue({
      success: true,
      status: { id: validServer.id, name: validServer.name, status: "configured", toolCount: 0 },
      verification: "unverified",
      effectiveAt: "next_task",
    });
    const response = await mcpRoutes.request(`/connect/${validServer.id}`, { method: "POST" });
    expect(response.status).toBe(200);
    const body = await response.text();
    expect(JSON.parse(body)).toMatchObject({
      success: true,
      status: { status: "configured" },
    });
    expect(body).not.toContain('"connected"');
  });

  it("returns configured status without claiming a live connection", async () => {
    mocks.getMcpStatus.mockResolvedValue([{
      id: validServer.id,
      name: validServer.name,
      status: "configured",
      toolCount: 0,
    }]);

    const response = await mcpRoutes.request("/status");

    expect(response.status).toBe(200);
    expect(await response.json()).toEqual([expect.objectContaining({ status: "configured" })]);
  });

  it("does not collapse a status query failure into an empty successful result", async () => {
    mocks.getMcpStatus.mockRejectedValue(new Error("synthetic status outage"));

    const response = await mcpRoutes.request("/status");

    expect(response.status).toBe(500);
    expect(await response.json()).toEqual({
      error: "Failed to query MCP status: synthetic status outage",
    });
  });

  it("deletes an existing configuration and reports a missing configuration", async () => {
    mocks.get.mockResolvedValue(JSON.stringify([validServer]));

    const deleted = await mcpRoutes.request(`/${validServer.id}`, { method: "DELETE" });
    expect(deleted.status).toBe(200);
    expect(await deleted.json()).toEqual({ success: true });
    expect(mocks.set).toHaveBeenCalledWith("mcp_servers", "[]");

    mocks.get.mockResolvedValue("[]");
    const missing = await mcpRoutes.request(`/${validServer.id}`, { method: "DELETE" });
    expect(missing.status).toBe(404);
    expect(await missing.json()).toEqual({ error: "Server not found" });
    expect(mocks.set).toHaveBeenCalledTimes(1);
  });
});
