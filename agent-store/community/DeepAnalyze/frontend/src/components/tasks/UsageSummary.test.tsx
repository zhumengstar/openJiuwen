import { render, screen } from "@testing-library/react";
import { beforeEach, describe, expect, it, vi } from "vitest";
import { UsageSummary } from "./UsageSummary";

const mocks = vi.hoisted(() => ({ getAgentUsage: vi.fn() }));

vi.mock("../../api/client", () => ({
  api: { getAgentUsage: mocks.getAgentUsage },
}));

describe("UsageSummary", () => {
  beforeEach(() => {
    vi.clearAllMocks();
  });

  it("explains an unconfigured metrics source without displaying fabricated usage", async () => {
    mocks.getAgentUsage.mockResolvedValue({
      available: false,
      code: "METRICS_NOT_CONFIGURED",
    });

    render(<UsageSummary sessionId="session-1" />);

    expect(await screen.findByRole("status")).toHaveTextContent(
      "会话用量与成本（OTel）：尚未配置指标查询源。",
    );
    expect(screen.queryByText(/tokens/)).not.toBeInTheDocument();
  });

  it("explains temporarily unavailable task metrics", async () => {
    mocks.getAgentUsage.mockResolvedValue({
      available: false,
      code: "METRICS_QUERY_UNAVAILABLE",
    });

    render(<UsageSummary sessionId="session-1" taskId="task-1" />);

    expect(await screen.findByRole("status")).toHaveTextContent(
      "任务用量与成本（OTel）：指标查询暂不可用。",
    );
  });

  it("continues to render a successful usage summary", async () => {
    mocks.getAgentUsage.mockResolvedValue({
      source: "prometheus",
      scope: { sessionId: "session-1" },
      inputTokens: 100,
      outputTokens: 40,
      cachedInputTokens: 60,
      knownCostUsd: 0.125,
      completeness: "complete",
      unknownPriceCalls: 0,
      missingUsageCalls: 0,
      invalidUsageCalls: 0,
      serviceOverflowCalls: 0,
    });

    render(<UsageSummary sessionId="session-1" />);

    expect(await screen.findByText(/输入 100 tokens/)).toHaveTextContent(
      /输入 100 tokens（其中缓存 60），\s*输出 40 tokens/,
    );
    expect(screen.getByText("折算成本: $0.125000 USD")).toBeInTheDocument();
  });
});
