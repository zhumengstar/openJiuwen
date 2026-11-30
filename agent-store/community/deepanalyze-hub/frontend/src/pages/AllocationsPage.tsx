// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { useEffect, useState, useCallback } from "react";
import type { CSSProperties } from "react";
import { Link } from "react-router-dom";
import { api, type AllocationGroup, type AllocationWorker } from "../api/client.js";
import { StatusBadge } from "../components/hub/StatusBadge.js";

type GroupBy = "user" | "org" | "host";

const GROUP_OPTIONS: Array<{ value: GroupBy; label: string }> = [
  { value: "user", label: "按用户" },
  { value: "org", label: "按组织" },
  { value: "host", label: "按机器" },
];

const pageStyle: CSSProperties = { padding: "var(--space-6)" };
const groupCardStyle: CSSProperties = {
  marginBottom: "var(--space-4)",
  padding: "var(--space-4)",
  background: "var(--bg-elevated)",
  border: "1px solid var(--border-default)",
  borderRadius: "var(--radius-md)",
};
const tableStyle: CSSProperties = { width: "100%", borderCollapse: "collapse", marginTop: "var(--space-2)" };
const thStyle: CSSProperties = {
  textAlign: "left", padding: "var(--space-2)",
  borderBottom: "1px solid var(--border-default)", fontSize: "var(--text-sm)",
};
const tdStyle: CSSProperties = {
  padding: "var(--space-2)", borderBottom: "1px solid var(--border-subtle)",
};

function WorkerRow({ w }: { w: AllocationWorker }) {
  return (
    <tr>
      <td style={tdStyle}><Link to={`/workers/${w.id}`}>{w.hostname}</Link></td>
      <td style={tdStyle}><StatusBadge status={w.status} /></td>
      <td style={tdStyle}>{w.imageTag ?? "—"}</td>
      <td style={tdStyle}>{w.gpuDevice !== null ? `#${w.gpuDevice}` : "—"}</td>
      <td style={tdStyle}>{w.orgId ?? "—"}</td>
      <td style={tdStyle}>{w.hostId ?? "—"}</td>
    </tr>
  );
}

export function AllocationsPage() {
  const [groupBy, setGroupBy] = useState<GroupBy>("user");
  const [groups, setGroups] = useState<AllocationGroup[]>([]);
  const [loading, setLoading] = useState(true);

  const fetch = useCallback(async () => {
    setLoading(true);
    try {
      const r = await api.getWorkerAllocations(groupBy);
      setGroups(r.groups);
    } catch (err) {
      console.error("[Allocations] failed:", err);
    } finally { setLoading(false); }
  }, [groupBy]);

  useEffect(() => { fetch(); }, [fetch]);

  const emptyGroups = groups.filter(g => g.workerCount === 0);
  const busyGroups = groups.filter(g => g.workerCount > 0);

  return (
    <div style={pageStyle}>
      <div style={{ display: "flex", justifyContent: "space-between", alignItems: "center", marginBottom: "var(--space-4)" }}>
        <h1 style={{ fontSize: "var(--text-2xl)" }}>DA 分配视图</h1>
        <div style={{ display: "flex", gap: "var(--space-2)" }}>
          {GROUP_OPTIONS.map(o => (
            <button
              key={o.value}
              onClick={() => setGroupBy(o.value)}
              style={{
                padding: "var(--space-1) var(--space-3)",
                background: groupBy === o.value ? "var(--accent)" : "var(--bg-muted)",
                color: groupBy === o.value ? "white" : "var(--text-primary)",
                border: "1px solid var(--border-default)",
                borderRadius: "var(--radius-sm)",
                cursor: "pointer",
              }}
            >{o.label}</button>
          ))}
        </div>
      </div>

      {loading ? (
        <div>加载中…</div>
      ) : (
        <>
          {emptyGroups.length > 0 && (
            <div style={{
              padding: "var(--space-3)", marginBottom: "var(--space-4)",
              background: "var(--warning-bg, rgba(255,193,7,0.1))",
              border: "1px solid var(--warning)",
              borderRadius: "var(--radius-md)",
            }}>
              <strong>未分配 DA 的 {groupBy === "user" ? "用户" : groupBy === "org" ? "组织" : "主机"}：</strong>{" "}
              {emptyGroups.map(g => g.label).join("、")}
            </div>
          )}

          {busyGroups.map(g => (
            <div key={g.key} style={groupCardStyle}>
              <div style={{ display: "flex", justifyContent: "space-between" }}>
                <strong>{g.label}</strong>
                <span style={{ color: "var(--text-secondary)" }}>{g.workerCount} 个 DA</span>
              </div>
              {g.workers.length > 0 && (
                <table style={tableStyle}>
                  <thead>
                    <tr>
                      <th style={thStyle}>Hostname</th>
                      <th style={thStyle}>状态</th>
                      <th style={thStyle}>镜像</th>
                      <th style={thStyle}>GPU</th>
                      <th style={thStyle}>组织</th>
                      <th style={thStyle}>主机</th>
                    </tr>
                  </thead>
                  <tbody>
                    {g.workers.map(w => <WorkerRow key={w.id} w={w} />)}
                  </tbody>
                </table>
              )}
            </div>
          ))}
        </>
      )}
    </div>
  );
}
