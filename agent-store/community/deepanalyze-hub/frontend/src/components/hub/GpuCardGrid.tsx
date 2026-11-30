// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { useEffect, useState, useCallback } from "react";
import { api, type GpuCardStatus } from "../../api/client.js";

const cardStyle: React.CSSProperties = {
  padding: "var(--space-3)",
  background: "var(--bg-elevated)",
  border: "1px solid var(--border-default)",
  borderRadius: "var(--radius-md)",
};

const barWrapStyle: React.CSSProperties = {
  height: "8px",
  background: "var(--bg-muted)",
  borderRadius: "4px",
  marginTop: "var(--space-2)",
  overflow: "hidden",
};

function barFillStyle(pct: number, color: string): React.CSSProperties {
  return { width: `${Math.min(pct, 100)}%`, height: "100%", background: color, transition: "width 0.3s" };
}

const colorByClass: Record<GpuCardStatus["classifiedAs"], string> = {
  free: "var(--success)",
  da: "var(--info)",
  external: "var(--warning)",
};

const labelByClass: Record<GpuCardStatus["classifiedAs"], string> = {
  free: "空闲",
  da: "DA 占用",
  external: "外部占用",
};

export function GpuCardGrid({ hostId }: { hostId: string }) {
  const [cards, setCards] = useState<GpuCardStatus[] | null>(null);
  const [loading, setLoading] = useState(true);

  const fetchCards = useCallback(async () => {
    try {
      setCards(await api.getHostGpuStatus(hostId));
    } catch (err) {
      console.error("[GpuCardGrid] failed:", err);
    } finally {
      setLoading(false);
    }
  }, [hostId]);

  useEffect(() => {
    fetchCards();
  }, [fetchCards]);

  if (loading) return <div>加载 GPU 状态中…</div>;
  if (!cards || cards.length === 0) {
    return <div style={{ color: "var(--text-tertiary)" }}>该主机无 GPU 或尚未探测（等待 60s）</div>;
  }

  return (
    <div style={{ display: "flex", flexDirection: "column", gap: "var(--space-3)" }}>
      {cards.map((c) => {
        const total = c.totalMemoryMb ?? 0;
        const used = c.usedMemoryMb ?? 0;
        const pct = total > 0 ? (used / total) * 100 : 0;
        return (
          <div key={c.deviceId} style={cardStyle}>
            <div style={{ display: "flex", justifyContent: "space-between", alignItems: "center" }}>
              <div>
                <strong>卡 #{c.deviceId}</strong>{" "}
                <span style={{ color: "var(--text-secondary)" }}>{c.model ?? "(未知型号)"}</span>
              </div>
              <span
                style={{
                  padding: "2px var(--space-2)",
                  borderRadius: "var(--radius-sm)",
                  background: `${colorByClass[c.classifiedAs]}22`,
                  color: colorByClass[c.classifiedAs],
                  fontSize: "var(--text-xs)",
                }}
              >
                ● {labelByClass[c.classifiedAs]}
                {c.daModule ? ` · ${c.daModule}` : ""}
              </span>
            </div>
            <div
              style={{
                display: "flex",
                gap: "var(--space-4)",
                marginTop: "var(--space-2)",
                fontSize: "var(--text-sm)",
                color: "var(--text-secondary)",
              }}
            >
              <span>
                显存 {used} / {total} MB
              </span>
              <span>进程数 {c.processes.length}</span>
            </div>
            <div style={barWrapStyle}>
              <div style={barFillStyle(pct, colorByClass[c.classifiedAs])} />
            </div>
            {c.classifiedAs === "external" && (
              <div
                style={{
                  marginTop: "var(--space-2)",
                  fontSize: "var(--text-xs)",
                  color: "var(--warning)",
                }}
              >
                ⚠ 该卡被非 DA 进程占用，DA 不可使用
              </div>
            )}
          </div>
        );
      })}
    </div>
  );
}
