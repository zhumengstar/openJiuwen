import { beforeEach, describe, expect, it, vi } from "vitest";
import { Hono } from "hono";
import { createSettingsRoutes } from "../settings.js";

const mocks = vi.hoisted(() => ({
  get: vi.fn(), set: vi.fn(), reloadConfig: vi.fn(), reloadHooks: vi.fn(),
}));
vi.mock("../../../store/repos/index.js", () => ({
  getRepos: vi.fn(async () => ({ settings: { get: mocks.get, set: mocks.set } })),
}));
vi.mock("../../../services/agent/engine/agent-engine-factory.js", () => ({
  getAgentEngine: vi.fn(async () => ({ reloadConfig: mocks.reloadConfig, reloadHooks: mocks.reloadHooks })),
}));

function save(path: string, value: unknown) {
  return createSettingsRoutes().request(path, {
    method: "PUT", headers: { "Content-Type": "application/json" }, body: JSON.stringify(value),
  });
}

describe("Remote settings activation", () => {
  beforeEach(() => {
    vi.clearAllMocks();
    mocks.get.mockResolvedValue(null);
    mocks.set.mockResolvedValue(undefined);
    mocks.reloadConfig.mockResolvedValue({ reloaded: true });
    mocks.reloadHooks.mockResolvedValue({ success: true });
  });

  it("reports runtime activation after persisting the settings", async () => {
    const response = await save("/agent", { maxTurns: 42 });
    expect(response.status).toBe(200);
    expect(await response.json()).toMatchObject({ success: true, applied: true, settings: { maxTurns: 42 } });
    expect(mocks.set).toHaveBeenCalledWith("agent_settings", expect.any(String));
    expect(mocks.reloadConfig).toHaveBeenCalledWith("runtime", expect.any(Headers));
    expect(mocks.set.mock.invocationCallOrder[0]).toBeLessThan(mocks.reloadConfig.mock.invocationCallOrder[0]);
  });

  it("keeps saved values but reports pending activation when Java is unavailable", async () => {
    mocks.reloadConfig.mockRejectedValue(new Error("unavailable"));
    const response = await save("/agent", { maxTurns: 42 });
    expect(response.status).toBe(200);
    expect(await response.json()).toMatchObject({ success: true, applied: false });
    expect(mocks.set).toHaveBeenCalledTimes(1);
  });

  it("does not claim activation when Java did not confirm a reload", async () => {
    mocks.reloadConfig.mockResolvedValue({ reloaded: false });
    const response = await save("/evolution", { enabled: false });
    expect(await response.json()).toMatchObject({ success: true, applied: false });
    expect(mocks.reloadConfig).toHaveBeenCalledWith("evolution", expect.any(Headers));
  });

  it("reports saved hooks as pending for the next task without a Java ACK", async () => {
    const hooks = [{ event: "before_tool", command: "synthetic_hook" }];
    const response = await save("/hooks", { hooks });
    expect(await response.json()).toMatchObject({
      success: true,
      applied: false,
      status: "configured",
      activation: "pending_reload",
      effectiveAt: "next_task",
      count: 1,
    });
    expect(mocks.reloadHooks).not.toHaveBeenCalled();
  });

  it("keeps saved hooks even without an activation acknowledgement", async () => {
    expect(await (await save("/hooks", { hooks: [] })).json()).toMatchObject({
      success: true,
      applied: false,
      activation: "pending_reload",
      effectiveAt: "next_task",
    });
    expect(mocks.set).toHaveBeenCalledWith("agent_hooks", "[]");
  });

  it.each(["/agent", "/evolution"])("does not activate %s when persistence fails", async path => {
    mocks.set.mockRejectedValueOnce(new Error("synthetic persist failure"));
    expect((await save(path, {})).status).toBe(500);
    expect(mocks.reloadConfig).not.toHaveBeenCalled();
  });

  it("does not use a local hook validation result as a Java acknowledgement", async () => {
    mocks.reloadHooks.mockResolvedValueOnce({ success: "true" });
    expect(await (await save("/hooks", { hooks: [] })).json()).toMatchObject({ applied: false, activation: "pending_reload" });
    expect(mocks.reloadHooks).not.toHaveBeenCalled();
  });

  it.each([["agent_settings", "runtime"], ["self_evolution_config", "evolution"], ["mcp_servers", "mcp"]])("activates runtime configuration saved via generic key %s", async (key, scope) => {
    expect(await (await save("/key/" + key, { value: { enabled: false } })).json()).toMatchObject({ applied: true });
    expect(mocks.reloadConfig).toHaveBeenCalledWith(scope, expect.any(Headers));
  });

  it("also reports generic hooks as pending for the next task", async () => {
    const hooks = [{ event: "synthetic" }];
    expect(await (await save("/key/agent_hooks", { value: hooks })).json()).toMatchObject({
      applied: false,
      activation: "pending_reload",
      effectiveAt: "next_task",
    });
    expect(mocks.reloadHooks).not.toHaveBeenCalled();
  });

  it("derives delegated identity from authenticated context and discards spoofed headers", async () => {
    const app = new Hono<{ Variables: { user: { id: string; orgId: string } } }>();
    app.use("*", async (c, next) => {
      c.set("user", { id: "trusted-user", orgId: "trusted-tenant" });
      await next();
    });
    app.route("/", createSettingsRoutes());
    await app.request("/agent", { method: "PUT", headers: { "Content-Type": "application/json", "x-da-auth-user": "spoof", "x-da-tenant-id": "spoof", "x-da-user-id": "spoof", "Authorization": "synthetic-private" }, body: "{}" });
    const headers = mocks.reloadConfig.mock.calls[0][1] as Headers;
    expect(headers.get("x-da-tenant-id")).toBe("trusted-tenant");
    expect(headers.get("x-da-user-id")).toBe("trusted-user");
    expect(headers.get("x-da-auth-user")).toContain("trusted-user");
    expect(headers.has("authorization")).toBe(false);
  });
});
