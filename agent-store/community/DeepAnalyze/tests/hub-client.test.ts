// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { describe, test, expect, vi, beforeEach, afterEach } from "vitest";

// Shared mock objects so we can assert against them after clearAllMocks()
const mockSettingsSet = vi.fn(async () => {});
const mockSettingsGet = vi.fn(async () => null);
const mockSettingsSaveProviderSettings = vi.fn(async () => {});
const mockRepos = {
  settings: {
    get: mockSettingsGet,
    set: mockSettingsSet,
    saveProviderSettings: mockSettingsSaveProviderSettings,
  },
};

// Mock getRepos before importing HubClient (it's used inside methods)
vi.mock("../src/store/repos/index.js", () => ({
  getRepos: vi.fn(async () => mockRepos),
}));

// Mock bumpConfigVersion for applyRecommendedConfig hot-reload path.
vi.mock("../src/models/router.js", () => ({
  bumpConfigVersion: vi.fn(),
}));

import { HubClient } from "../src/services/hub/hub-client.js";
import { bumpConfigVersion } from "../src/models/router.js";

describe("HubClient extensions", () => {
  let origFetch: typeof globalThis.fetch;

  beforeEach(() => {
    origFetch = globalThis.fetch;
    vi.clearAllMocks();
  });

  afterEach(() => {
    globalThis.fetch = origFetch;
  });

  function makeClient(): HubClient {
    return new HubClient({
      runMode: "worker",
      serverUrl: "",
      workerId: "test-worker",
      workerToken: "",
    } as any);
  }

  test("connectToHub stores worker token and marks reachable", async () => {
    globalThis.fetch = vi.fn(async (url: any, init: any) => {
      if (url.includes("/workers/register")) {
        return new Response(JSON.stringify({
          worker_id: "wkr_test",
          worker_token: "wkt_test",
        }), { status: 200, headers: { "content-type": "application/json" } });
      }
      return new Response("", { status: 404 });
    }) as any;

    const client = makeClient();
    const result = await client.connectToHub("http://hub:22000", "djt_xxx");

    expect(result.workerToken).toBe("wkt_test");
    expect(result.workerId).toBe("wkr_test");
    expect(client.isConnected()).toBe(true);

    // Verify settings.set was called with a JSON string containing the connection details
    expect(mockSettingsSet).toHaveBeenCalledTimes(1);
    const [key, value] = mockSettingsSet.mock.calls[0];
    expect(key).toBe("hub_connection");
    expect(typeof value).toBe("string");
    const parsed = JSON.parse(value as string);
    expect(parsed).toMatchObject({
      connected: true,
      hubUrl: "http://hub:22000",
      workerId: "wkr_test",
      workerToken: "wkt_test",
    });

    client.stopHeartbeat();
  });

  test("connectToHub throws on registration failure", async () => {
    globalThis.fetch = vi.fn(async () =>
      new Response(JSON.stringify({ error: "invalid join_token" }), {
        status: 400,
        headers: { "content-type": "application/json" },
      }),
    ) as any;

    const client = makeClient();
    await expect(client.connectToHub("http://hub:22000", "bad_token"))
      .rejects.toThrow("Hub registration failed: invalid join_token");
    expect(client.isConnected()).toBe(false);
  });

  test("disconnectFromHub clears config and marks unreachable", async () => {
    globalThis.fetch = vi.fn(async (url: any) => {
      if (url.includes("/deactivate")) {
        return new Response("", { status: 204 });
      }
      return new Response("", { status: 404 });
    }) as any;

    const client = makeClient();
    // Simulate connected state
    (client as any).config.serverUrl = "http://hub:22000";
    (client as any).config.workerToken = "wkt_test";
    (client as any).syncState.serverReachable = true;

    await client.disconnectFromHub();

    expect(client.isConnected()).toBe(false);

    expect(mockSettingsSet).toHaveBeenCalledWith(
      "hub_connection",
      JSON.stringify({ connected: false }),
    );
  });

  test("disconnectFromHub is safe when already disconnected", async () => {
    const client = makeClient();
    // Already disconnected (default state)
    await client.disconnectFromHub();
    expect(client.isConnected()).toBe(false);
  });

  test("fetchModelManifest returns null when not connected", async () => {
    const client = makeClient();
    const manifest = await client.fetchModelManifest("bge-m3");
    expect(manifest).toBeNull();
  });

  test("fetchModelManifest returns parsed JSON when connected", async () => {
    globalThis.fetch = vi.fn(async () =>
      new Response(JSON.stringify({ name: "bge-m3", size: 1024 }), {
        status: 200,
        headers: { "content-type": "application/json" },
      }),
    ) as any;

    const client = makeClient();
    (client as any).config.serverUrl = "http://hub:22000";
    (client as any).config.workerToken = "wkt_test";

    const manifest = await client.fetchModelManifest("bge-m3");
    expect(manifest).toEqual({ name: "bge-m3", size: 1024 });
  });

  test("fetchModelBlob returns null when not connected", async () => {
    const client = makeClient();
    const blob = await client.fetchModelBlob("abc123");
    expect(blob).toBeNull();
  });

  test("fetchModelBlob returns Buffer when connected", async () => {
    const testData = new Uint8Array([1, 2, 3, 4, 5]);
    globalThis.fetch = vi.fn(async () =>
      new Response(testData, { status: 200 }),
    ) as any;

    const client = makeClient();
    (client as any).config.serverUrl = "http://hub:22000";
    (client as any).config.workerToken = "wkt_test";

    const blob = await client.fetchModelBlob("abc123");
    expect(blob).toBeInstanceOf(Buffer);
    expect(blob?.length).toBe(5);
  });

  // ─── Config sync: fetchMergedTemplate / fetchConfigVersion / applyRecommendedConfig ───

  test("fetchMergedTemplate hits /api/v1/config-templates/by-worker/merged and unwraps { content }", async () => {
    const mergedContent = {
      version: "v9",
      updatedAt: "2026-07-05T00:00:00Z",
      providers: { providers: [], defaults: { main: "p1" } },
      agentSettings: { temperature: 0.5 },
    };
    const fetchMock = vi.fn(async (url: any) => {
      expect(String(url)).toContain(
        "/api/v1/config-templates/by-worker/merged",
      );
      return new Response(JSON.stringify({ content: mergedContent }), {
        status: 200,
        headers: { "content-type": "application/json" },
      });
    });
    globalThis.fetch = fetchMock as any;

    const client = makeClient();
    (client as any).config.serverUrl = "http://hub:22000";
    (client as any).config.workerToken = "wkt_test";

    const result = await client.fetchMergedTemplate();
    expect(result).toEqual(mergedContent);
    // Confirms the { content: unknown } wrapper was unwrapped, not passed through verbatim.
    expect(fetchMock).toHaveBeenCalledTimes(1);
  });

  test("fetchConfigVersion hits /api/v1/config/versions and returns version info", async () => {
    const versionInfo = {
      latestVersion: "v42",
      updatedAt: "2026-07-05T12:00:00Z",
      description: "July baseline",
    };
    globalThis.fetch = vi.fn(async (url: any) => {
      expect(String(url)).toContain("/api/v1/config/versions");
      return new Response(JSON.stringify(versionInfo), {
        status: 200,
        headers: { "content-type": "application/json" },
      });
    }) as any;

    const client = makeClient();
    (client as any).config.serverUrl = "http://hub:22000";
    (client as any).config.workerToken = "wkt_test";

    const result = await client.fetchConfigVersion();
    expect(result?.latestVersion).toBe("v42");
    expect(result?.updatedAt).toBe("2026-07-05T12:00:00Z");
  });

  test("applyRecommendedConfig writes available settings keys + triggers bumpConfigVersion", async () => {
    const config = {
      version: "v5",
      updatedAt: "2026-07-05T00:00:00Z",
      providers: { providers: [{ id: "openai" }], defaults: { main: "openai" } },
      agentSettings: { temperature: 0.7 },
      enhancedModels: [{ id: "gpt-5" }],
      hooks: [{ event: "on_start", action: "log" }],
    };

    const client = makeClient();
    // applyRecommendedConfig uses dynamic import for repos and router,
    // which we already mock at the top of this file.
    await client.applyRecommendedConfig(config as any);

    // providers → saveProviderSettings
    expect(mockSettingsSaveProviderSettings).toHaveBeenCalledTimes(1);
    expect(mockSettingsSaveProviderSettings).toHaveBeenCalledWith(config.providers);

    // The other available keys → settings.set with JSON-stringified values.
    const setCalls = mockSettingsSet.mock.calls;
    const setKeys = setCalls.map((c) => c[0]);
    expect(setKeys).toEqual(
      expect.arrayContaining([
        "agent_settings",
        "enhanced_models",
        "agent_hooks",
      ]),
    );
    // Spot-check one value round-trips through JSON.
    const agentCall = setCalls.find((c) => c[0] === "agent_settings");
    expect(JSON.parse(agentCall![1])).toEqual({ temperature: 0.7 });

    // bumpConfigVersion was called exactly once for hot-reload.
    expect(bumpConfigVersion).toHaveBeenCalledTimes(1);
  });
});
