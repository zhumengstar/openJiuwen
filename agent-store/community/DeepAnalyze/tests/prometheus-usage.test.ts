import { describe, expect, it, vi } from "vitest";
import { queryLlmUsage } from "../src/services/telemetry/prometheus-usage.js";

function prometheusResponse(result: Array<{ metric?: Record<string, string>; value: [number, string] }>) {
  return new Response(JSON.stringify({ status: "success", data: { result } }), {
    status: 200,
    headers: { "Content-Type": "application/json" },
  });
}

describe("OTel usage queries", () => {
  it("aggregates scoped counters without double-counting cached input", async () => {
    const fetchMock = vi.fn(async (input: string) => {
      const query = new URL(input).searchParams.get("query") ?? "";
      if (query.includes("openjiuwen_llm_token_usage_total")) {
        return prometheusResponse([
          { metric: { gen_ai_token_type: "input" }, value: [0, "100"] },
          { metric: { gen_ai_token_type: "output" }, value: [0, "40"] },
          { metric: { gen_ai_token_type: "cached_input" }, value: [0, "60"] },
        ]);
      }
      if (query.includes("openjiuwen_llm_cost_usd_total")) {
        return prometheusResponse([{ value: [0, "0.125"] }]);
      }
      if (query.includes("openjiuwen_llm_cost_unknown_price_total")) {
        return prometheusResponse([{ value: [0, "2"] }]);
      }
      if (query.includes("openjiuwen_llm_usage_missing_total")) {
        return prometheusResponse([{ value: [0, "1"] }]);
      }
      if (query.includes("openjiuwen_llm_usage_invalid_total")) {
        return prometheusResponse([]);
      }
      if (query.includes("openjiuwen_llm_usage_overflow_total")) {
        return prometheusResponse([{ value: [0, "3"] }]);
      }
      throw new Error(`Unexpected query: ${query}`);
    });

    const summary = await queryLlmUsage(
      { sessionId: "session-1", taskId: "task-1" },
      "http://metrics:9090",
      fetchMock as typeof fetch,
    );
    expect(summary).toEqual({
      source: "prometheus",
      scope: { sessionId: "session-1", taskId: "task-1" },
      inputTokens: 100,
      outputTokens: 40,
      cachedInputTokens: 60,
      knownCostUsd: 0.125,
      completeness: "partial",
      unknownPriceCalls: 2,
      missingUsageCalls: 1,
      invalidUsageCalls: 0,
      serviceOverflowCalls: 3,
    });

    const queries = fetchMock.mock.calls.map(([url]) =>
      new URL(url as string).searchParams.get("query") ?? "");
    for (const query of queries.filter((item) => !item.includes("usage_overflow"))) {
      expect(query).toContain('session_id="session-1"');
      expect(query).toContain('openjiuwen_task_id="task-1"');
    }
    const overflow = queries.find((item) => item.includes("usage_overflow"));
    expect(overflow).not.toContain("session_id");
    expect(overflow).not.toContain("openjiuwen_task_id");
  });

  it("does not claim completeness when service-level overflow cannot be attributed", async () => {
    const fetchMock = vi.fn(async (input: string) => {
      const query = new URL(input).searchParams.get("query") ?? "";
      return prometheusResponse(query.includes("usage_overflow") ? [{ value: [0, "1"] }] : []);
    });
    const summary = await queryLlmUsage(
      { sessionId: "session-1" },
      "http://metrics:9090",
      fetchMock as typeof fetch,
    );
    expect(summary.completeness).toBe("unknown");
    expect(summary.serviceOverflowCalls).toBe(1);
    expect(summary.knownCostUsd).toBe(0);
  });

  it("escapes label values and rejects non-finite samples", async () => {
    const fetchMock = vi.fn(async () => prometheusResponse([{ value: [0, "NaN"] }]));
    await expect(queryLlmUsage(
      { sessionId: 'session"\\\n1' },
      "http://metrics:9090",
      fetchMock as typeof fetch,
    )).rejects.toThrow("non-finite");
    const firstQuery = new URL(fetchMock.mock.calls[0][0] as string).searchParams.get("query") ?? "";
    expect(firstQuery).toContain('session_id="session\\"\\\\\\n1"');
  });

  it("fails honestly when no query backend is configured", async () => {
    await expect(queryLlmUsage({ sessionId: "session-1" }, "")).rejects.toThrow(
      "OTEL_METRICS_QUERY_URL is not configured",
    );
  });
});
