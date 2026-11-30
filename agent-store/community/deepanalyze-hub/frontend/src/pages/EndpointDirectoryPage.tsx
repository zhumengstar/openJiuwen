// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { useEffect, useState, useCallback, type CSSProperties } from "react";
import { api, type EndpointEntry, type EndpointQuery } from "../api/client.js";

const MODULE_OPTIONS = ["", "embedding", "asr", "ocr", "mineru", "docling", "vlm", "other"];
const HEALTH_OPTIONS: Array<{ value: EndpointQuery["health"]; label: string }> = [
  { value: "any", label: "全部" },
  { value: "healthy", label: "健康" },
  { value: "unhealthy", label: "不健康" },
  { value: "unknown", label: "未知" },
];

const HEALTH_COLOR: Record<EndpointEntry["healthStatus"], string> = {
  healthy: "var(--success)",
  unhealthy: "var(--error)",
  unknown: "var(--text-tertiary)",
};

const pageStyle: CSSProperties = { padding: "var(--space-6)" };
const filterRowStyle: CSSProperties = {
  display: "flex", gap: "var(--space-3)", marginBottom: "var(--space-4)", flexWrap: "wrap",
};
const tableStyle: CSSProperties = { width: "100%", borderCollapse: "collapse" };
const thStyle: CSSProperties = {
  textAlign: "left", padding: "var(--space-2)",
  borderBottom: "1px solid var(--border-default)", fontSize: "var(--text-sm)",
};
const tdStyle: CSSProperties = {
  padding: "var(--space-2)", borderBottom: "1px solid var(--border-subtle)",
};

export function EndpointDirectoryPage() {
  const [module, setModule] = useState("");
  const [health, setHealth] = useState<EndpointQuery["health"]>("any");
  const [entries, setEntries] = useState<EndpointEntry[]>([]);
  const [loading, setLoading] = useState(true);

  const fetchEntries = useCallback(async () => {
    setLoading(true);
    try {
      const q: EndpointQuery = { health };
      if (module) q.module = module;
      setEntries(await api.queryEndpoints(q));
    } catch (err) {
      console.error("[Endpoints] failed:", err);
    } finally {
      setLoading(false);
    }
  }, [module, health]);

  useEffect(() => {
    fetchEntries();
  }, [fetchEntries]);

  return (
    <div style={pageStyle}>
      <h1 style={{ fontSize: "var(--text-2xl)", marginBottom: "var(--space-4)" }}>端点目录</h1>

      <div style={filterRowStyle}>
        <label>
          模块{" "}
          <select value={module} onChange={(e) => setModule(e.target.value)}>
            {MODULE_OPTIONS.map((m) => (
              <option key={m} value={m}>
                {m || "全部"}
              </option>
            ))}
          </select>
        </label>
        <label>
          健康{" "}
          <select
            value={health}
            onChange={(e) => setHealth(e.target.value as EndpointQuery["health"])}
          >
            {HEALTH_OPTIONS.map((h) => (
              <option key={h.value} value={h.value}>
                {h.label}
              </option>
            ))}
          </select>
        </label>
        <button onClick={fetchEntries}>刷新</button>
      </div>

      {loading ? (
        <div>加载中…</div>
      ) : entries.length === 0 ? (
        <div style={{ color: "var(--text-tertiary)" }}>无符合条件的端点</div>
      ) : (
        <table style={tableStyle}>
          <thead>
            <tr>
              <th style={thStyle}>模块</th>
              <th style={thStyle}>端点 URL</th>
              <th style={thStyle}>Host</th>
              <th style={thStyle}>Worker</th>
              <th style={thStyle}>健康</th>
              <th style={thStyle}>GPU</th>
              <th style={thStyle}>显存</th>
              <th style={thStyle}>模型</th>
              <th style={thStyle}>最近心跳</th>
            </tr>
          </thead>
          <tbody>
            {entries.map((e) => (
              <tr key={e.id}>
                <td style={tdStyle}>{e.module}</td>
                <td style={tdStyle}>
                  <a href={e.endpointUrl} target="_blank" rel="noreferrer">
                    {e.endpointUrl}
                  </a>
                </td>
                <td style={tdStyle}>{e.hostId ?? "—"}</td>
                <td style={tdStyle}>{e.workerId}</td>
                <td style={{ ...tdStyle, color: HEALTH_COLOR[e.healthStatus] }}>
                  ● {e.healthStatus}
                </td>
                <td style={tdStyle}>{e.isLocalGpu ? `#${e.deviceId ?? "?"}` : "API"}</td>
                <td style={tdStyle}>{e.memoryUsedMb ? `${e.memoryUsedMb} MB` : "—"}</td>
                <td style={tdStyle}>{e.modelName ?? "—"}</td>
                <td style={tdStyle}>{new Date(e.lastHeartbeat).toLocaleString()}</td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
    </div>
  );
}
