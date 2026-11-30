export interface DegradationGateStatus {
  enabled: boolean;
  state: "OPEN" | "HALF_OPEN" | "CLOSED";
  instanceId: string;
  retryAfterSeconds?: number;
}

export interface EngineGateBanner {
  kind: "engine_gate_open" | "engine_gate_half_open";
  instanceId: string;
  message: string;
}

/** Merge one polling snapshot without clearing instances absent from it. */
export function updateEngineGateBanners(
  previous: EngineGateBanner[],
  gates?: DegradationGateStatus[],
): EngineGateBanner[] {
  if (gates === undefined) { return previous; }
  const reportedInstances = new Set(gates.map((gate) => gate.instanceId));
  return [
    ...previous.filter((banner) => !reportedInstances.has(banner.instanceId)),
    ...buildEngineGateBanners(gates),
  ];
}

/** Build user-facing warnings only for instances that are not closed. */
export function buildEngineGateBanners(gates: DegradationGateStatus[]): EngineGateBanner[] {
  const byInstance = new Map<string, EngineGateBanner>();
  for (const gate of gates) {
    if (gate.state === "OPEN") {
      const retry = typeof gate.retryAfterSeconds === "number"
        ? `预计 ${Math.max(0, Math.ceil(gate.retryAfterSeconds))} 秒后进入恢复探测。`
        : "等待静默窗口结束后进入恢复探测。";
      byInstance.set(gate.instanceId, {
        kind: "engine_gate_open",
        instanceId: gate.instanceId,
        message: `执行引擎实例 ${gate.instanceId} 已暂停接收新任务。${retry}`,
      });
    } else if (gate.state === "HALF_OPEN") {
      byInstance.set(gate.instanceId, {
        kind: "engine_gate_half_open",
        instanceId: gate.instanceId,
        message: `执行引擎实例 ${gate.instanceId} 正在通过真实任务探测恢复，仅放行少量探针。`,
      });
    } else {
      byInstance.delete(gate.instanceId);
    }
  }
  return Array.from(byInstance.values());
}
