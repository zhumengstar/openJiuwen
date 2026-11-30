import { afterEach, describe, expect, it, vi } from "vitest";
import { AgentEngineClient } from "../src/services/agent/engine/agent-engine-client.js";
import { redactCredentials } from "../src/utils/redact.js";

afterEach(() => {
  vi.unstubAllGlobals();
});

describe("remote model configuration", () => {
  it("reports a settings rejection returned with HTTP 200", async () => {
    const fetchMock = vi.fn().mockResolvedValue(new Response(JSON.stringify({
      accepted: false,
      source: "deployment",
      effectiveVersion: null,
      reason: "connection keys missing: [api_key]",
    }), { status: 200, headers: { "Content-Type": "application/json" } }));
    vi.stubGlobal("fetch", fetchMock);

    const result = await new AgentEngineClient("http://engine", 1000, "secret")
      .reloadModelConfig("2026-11-09T01:02:03.456Z");
    expect(result).toEqual({
      accepted: false,
      source: "deployment",
      effectiveVersion: null,
      reason: "connection keys missing: [api_key]",
    });
    const [url, init] = fetchMock.mock.calls[0] as [string, RequestInit];
    expect(url).toBe("http://engine/api/agents/internal/model-config/reload");
    expect(init.headers).toMatchObject({ "X-Engine-Secret": "secret" });
    expect(JSON.parse(init.body as string)).toEqual({
      key: "providers",
      version: "2026-11-09T01:02:03.456Z",
    });
  });

  it("uses the engine provider probe and maps its business failure", async () => {
    const fetchMock = vi.fn().mockResolvedValue(new Response(JSON.stringify({
      success: false,
      status: 503,
      error: "upstream unavailable",
    }), { status: 200, headers: { "Content-Type": "application/json" } }));
    vi.stubGlobal("fetch", fetchMock);

    const result = await new AgentEngineClient("http://engine", 1000, "secret")
      .testProvider("provider-1", "tenant-1");
    expect(result).toEqual({
      success: false,
      status: 503,
      models: [],
      error: "upstream unavailable",
    });
    expect(fetchMock.mock.calls[0][0]).toBe("http://engine/api/agents/providers/provider-1/test");
    expect(fetchMock.mock.calls[0][1].headers).toMatchObject({ "X-Da-Tenant-Id": "tenant-1" });
  });

  it("redacts only returned copies of credential values", () => {
    const apiKey = "secret-key";
    const endpoint = "https://user:password@example.test/models?api_key=query-secret";
    const message = `failed for ${endpoint} using ${apiKey}`;
    expect(redactCredentials(message, [apiKey, endpoint, "password", "query-secret"]))
      .toBe("failed for [redacted] using [redacted]");
    expect(apiKey).toBe("secret-key");
    expect(endpoint).toContain("query-secret");
  });
});
