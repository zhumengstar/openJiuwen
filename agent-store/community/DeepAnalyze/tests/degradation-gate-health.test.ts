import { afterEach, describe, expect, it, vi } from "vitest";
import { AgentEngineClient } from "../src/services/agent/engine/agent-engine-client.js";
import { buildEngineGateBanners, updateEngineGateBanners } from "../frontend/src/components/common/degradation-gate.js";

afterEach(() => {
  vi.unstubAllGlobals();
});

describe("engine degradation-gate health", () => {
  it("reads the authenticated instance snapshot", async () => {
    const fetchMock = vi.fn().mockResolvedValue(new Response(JSON.stringify({
      status: "degraded",
      degradationGate: {
        enabled: true,
        state: "OPEN",
        instanceId: "engine-a",
        sampleCount: 20,
        systemFailureCount: 12,
        systemFailureRate: 0.6,
        probeInFlight: false,
        retryAfterSeconds: 37,
      },
    }), { status: 200, headers: { "Content-Type": "application/json" } }));
    vi.stubGlobal("fetch", fetchMock);

    const gate = await new AgentEngineClient("http://engine", 1000, "secret")
      .getDegradationGateHealth();
    expect(gate).toMatchObject({
      state: "OPEN",
      instanceId: "engine-a",
      retryAfterSeconds: 37,
      systemFailureRate: 0.6,
    });
    expect(fetchMock.mock.calls[0][0]).toBe("http://engine/v1/health/detail");
    expect(fetchMock.mock.calls[0][1].headers).toMatchObject({ "X-Engine-Secret": "secret" });
  });

  it("keeps OPEN and HALF_OPEN visible and clears only CLOSED instances", () => {
    expect(buildEngineGateBanners([
      { enabled: true, state: "CLOSED", instanceId: "engine-a" },
      { enabled: true, state: "OPEN", instanceId: "engine-b", retryAfterSeconds: 12.2 },
      { enabled: true, state: "HALF_OPEN", instanceId: "engine-c" },
    ])).toEqual([
      {
        kind: "engine_gate_open",
        instanceId: "engine-b",
        message: "执行引擎实例 engine-b 已暂停接收新任务。预计 13 秒后进入恢复探测。",
      },
      {
        kind: "engine_gate_half_open",
        instanceId: "engine-c",
        message: "执行引擎实例 engine-c 正在通过真实任务探测恢复，仅放行少量探针。",
      },
    ]);
  });

  it("clears only instances reported CLOSED and retains unreported instances", () => {
    const previous = buildEngineGateBanners([
      { enabled: true, state: "OPEN", instanceId: "engine-a" },
      { enabled: true, state: "HALF_OPEN", instanceId: "engine-b" },
    ]);
    const next = updateEngineGateBanners(previous, [
      { enabled: true, state: "CLOSED", instanceId: "engine-a" },
    ]);
    expect(next.map((banner) => banner.instanceId)).toEqual(["engine-b"]);
    expect(updateEngineGateBanners(previous, undefined)).toEqual(previous);
  });

  it("returns no warning for a closed gate", () => {
    expect(buildEngineGateBanners([
      { enabled: true, state: "CLOSED", instanceId: "engine-a" },
    ])).toEqual([]);
  });
});
