import { useEffect, useState } from "react";
import { api } from "../../api/client";
import type { AgentUsageSummary } from "../../types/index";

interface UsageSummaryProps {
  sessionId: string;
  taskId?: string;
}

function formatNumber(value: number): string {
  return value.toLocaleString("zh-CN", { maximumFractionDigits: 2 });
}

/** Display OTel-derived usage without presenting priced subsets as full cost. */
export function UsageSummary({ sessionId, taskId }: UsageSummaryProps) {
  const [usage, setUsage] = useState<AgentUsageSummary | null>(null);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    let cancelled = false;
    setUsage(null);
    setError(null);
    api.getAgentUsage(sessionId, taskId)
      .then((result) => {
        if (cancelled) { return; }
        if ("available" in result) {
          setError(result.code);
          return;
        }
        setUsage(result);
      })
      .catch((err) => {
        if (!cancelled) { setError(err instanceof Error ? err.message : String(err)); }
      });
    return () => { cancelled = true; };
  }, [sessionId, taskId]);

  const title = taskId ? "任务用量与成本（OTel）" : "会话用量与成本（OTel）";
  if (error) {
    const notConfigured = error.includes("METRICS_NOT_CONFIGURED");
    return (
      <div role="status" style={{ fontSize: "var(--text-xs)", color: "var(--text-tertiary)" }}>
        {title}：{notConfigured ? "尚未配置指标查询源。" : "指标查询暂不可用。"}
      </div>
    );
  }
  if (!usage) {
    return <div style={{ fontSize: "var(--text-xs)", color: "var(--text-tertiary)" }}>{title}：读取中...</div>;
  }

  const incomplete: string[] = [];
  if (usage.unknownPriceCalls > 0) { incomplete.push(`无价目 ${formatNumber(usage.unknownPriceCalls)} 次`); }
  if (usage.missingUsageCalls > 0) { incomplete.push(`用量缺失 ${formatNumber(usage.missingUsageCalls)} 次`); }
  if (usage.invalidUsageCalls > 0) { incomplete.push(`非法用量 ${formatNumber(usage.invalidUsageCalls)} 次`); }

  return (
    <div style={{
      display: "flex",
      flexDirection: "column",
      gap: "var(--space-1)",
      padding: "var(--space-2) var(--space-3)",
      border: "1px solid var(--border-primary)",
      borderRadius: "var(--radius-md)",
      background: "var(--bg-secondary)",
      fontSize: "var(--text-xs)",
      color: "var(--text-secondary)",
    }}>
      <span style={{ fontWeight: "var(--font-medium)", color: "var(--text-primary)" }}>{title}</span>
      <span>
        输入 {formatNumber(usage.inputTokens)} tokens（其中缓存 {formatNumber(usage.cachedInputTokens)}），
        输出 {formatNumber(usage.outputTokens)} tokens
      </span>
      <span>
        {usage.completeness === "complete" ? "折算成本" : "已记录成本（完整性受限）"}: ${usage.knownCostUsd.toFixed(6)} USD
      </span>
      {incomplete.length > 0 && (
        <span style={{ color: "var(--warning)" }}>
          完整成本不可得：{incomplete.join("；")}未计入上方成本。
        </span>
      )}
      {usage.serviceOverflowCalls > 0 && (
        <span style={{ color: "var(--warning)" }}>
          服务级容量丢弃 {formatNumber(usage.serviceOverflowCalls)} 次；该指标没有任务或会话标签，不能归因到当前范围。
        </span>
      )}
    </div>
  );
}
