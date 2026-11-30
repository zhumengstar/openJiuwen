import { afterAll, beforeEach, describe, expect, it, vi } from "vitest";
import { DEEPANALYZE_CONFIG } from "../../../core/config.js";
import { createAgentRoutes } from "../agents.js";

// Synthetic repositories and engine responses only; this suite never opens a database.
const mocks = vi.hoisted(() => ({
  sessionGet: vi.fn(),
  getTaskStatus: vi.fn(),
  queryLlmUsage: vi.fn(),
}));

vi.mock("../../../store/repos/index.js", () => ({
  getRepos: vi.fn(async () => ({
    forTenant: () => ({ session: { get: mocks.sessionGet } }),
  })),
}));

vi.mock("../../../services/telemetry/prometheus-usage.js", () => ({
  queryLlmUsage: mocks.queryLlmUsage,
}));

const telemetryConfig = DEEPANALYZE_CONFIG.telemetry as { metricsQueryUrl: string };
const originalMetricsQueryUrl = telemetryConfig.metricsQueryUrl;
const usage = {
  source: "prometheus",
  scope: { sessionId: "session-1", taskId: "task-1" },
  inputTokens: 100,
  outputTokens: 40,
  cachedInputTokens: 60,
  knownCostUsd: 0.125,
  completeness: "complete",
  unknownPriceCalls: 0,
  missingUsageCalls: 0,
  invalidUsageCalls: 0,
  serviceOverflowCalls: 0,
};

function request(path: string) {
  return createAgentRoutes({ getTaskStatus: mocks.getTaskStatus } as any).request(path);
}

describe("agent usage availability", () => {
  beforeEach(() => {
    vi.clearAllMocks();
    telemetryConfig.metricsQueryUrl = "http://metrics:9090";
    mocks.sessionGet.mockResolvedValue({ id: "session-1" });
    mocks.getTaskStatus.mockResolvedValue({ id: "task-1", sessionId: "session-1" });
    mocks.queryLlmUsage.mockResolvedValue(usage);
  });

  afterAll(() => {
    telemetryConfig.metricsQueryUrl = originalMetricsQueryUrl;
  });

  it("returns a non-error unavailable result when metrics are not configured", async () => {
    telemetryConfig.metricsQueryUrl = "";

    const response = await request("/usage/session-1");

    expect(response.status).toBe(200);
    expect(await response.json()).toEqual({
      available: false,
      code: "METRICS_NOT_CONFIGURED",
    });
    expect(mocks.queryLlmUsage).not.toHaveBeenCalled();
  });

  it("preserves task ownership checks when metrics are not configured", async () => {
    telemetryConfig.metricsQueryUrl = "";
    mocks.getTaskStatus.mockResolvedValue(null);

    const response = await request("/usage/session-1?taskId=task-1");

    expect(response.status).toBe(404);
    expect(await response.json()).toEqual({ error: "Task not found" });
    expect(mocks.getTaskStatus).toHaveBeenCalledWith("task-1", "session-1", "default-user");
    expect(mocks.queryLlmUsage).not.toHaveBeenCalled();
  });

  it("degrades query failures without a 503 response", async () => {
    mocks.queryLlmUsage.mockRejectedValue(new Error("upstream timeout"));

    const response = await request("/usage/session-1");

    expect(response.status).toBe(200);
    expect(await response.json()).toEqual({
      available: false,
      code: "METRICS_QUERY_UNAVAILABLE",
    });
  });

  it("degrades remote task-status failures without leaking upstream errors", async () => {
    mocks.getTaskStatus.mockRejectedValue(new Error("private upstream detail"));

    const response = await request("/usage/session-1?taskId=task-1");

    expect(response.status).toBe(200);
    expect(await response.json()).toEqual({
      available: false,
      code: "METRICS_QUERY_UNAVAILABLE",
    });
    expect(mocks.queryLlmUsage).not.toHaveBeenCalled();
  });

  it("preserves the complete usage result and task ownership check", async () => {
    const response = await request("/usage/session-1?taskId=task-1");

    expect(response.status).toBe(200);
    expect(await response.json()).toEqual(usage);
    expect(mocks.getTaskStatus).toHaveBeenCalledWith("task-1", "session-1", "default-user");
    expect(mocks.queryLlmUsage).toHaveBeenCalledWith({ sessionId: "session-1", taskId: "task-1" });
  });

  it("keeps a missing session as 404", async () => {
    mocks.sessionGet.mockResolvedValue(undefined);

    const response = await request("/usage/missing");

    expect(response.status).toBe(404);
    expect(mocks.queryLlmUsage).not.toHaveBeenCalled();
  });

  it.each([null, { id: "task-1", sessionId: "another-session" }])(
    "keeps a missing or foreign task as 404",
    async (task) => {
      mocks.getTaskStatus.mockResolvedValue(task);

      const response = await request("/usage/session-1?taskId=task-1");

      expect(response.status).toBe(404);
      expect(mocks.queryLlmUsage).not.toHaveBeenCalled();
    },
  );
});
