// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { useEffect, useState, useCallback } from "react";
import { Link } from "react-router-dom";
import { api, type DashboardStats } from "../../api/client.js";

const panelStyle: React.CSSProperties = {
  display: "grid",
  gridTemplateColumns: "repeat(auto-fit, minmax(220px, 1fr))",
  gap: "var(--space-4)",
  marginBottom: "var(--space-6)",
};

const cardStyle: React.CSSProperties = {
  padding: "var(--space-4)",
  background: "var(--bg-elevated)",
  border: "1px solid var(--border-default)",
  borderRadius: "var(--radius-md)",
};

const statRowStyle: React.CSSProperties = {
  display: "flex",
  justifyContent: "space-between",
  fontSize: "var(--text-sm)",
  color: "var(--text-secondary)",
  marginTop: "var(--space-1)",
};

const labelStyle: React.CSSProperties = {
  fontSize: "var(--text-xs)",
  textTransform: "uppercase",
  letterSpacing: "0.04em",
  color: "var(--text-tertiary)",
};

const bigStyle: React.CSSProperties = {
  fontSize: "var(--text-3xl)",
  fontWeight: 600,
  color: "var(--text-primary)",
};

function MetricCard({ label, value, sub }: { label: string; value: string; sub?: React.ReactNode }) {
  return (
    <div style={cardStyle}>
      <div style={labelStyle}>{label}</div>
      <div style={bigStyle}>{value}</div>
      {sub && <div style={statRowStyle}>{sub}</div>}
    </div>
  );
}

function GpuMetricCard({ gpus }: { gpus: DashboardStats["gpus"] }) {
  return (
    <div style={cardStyle}>
      <div style={labelStyle}>GPU（三态）</div>
      <div style={bigStyle}>{gpus.total}</div>
      <div style={{ ...statRowStyle, flexDirection: "column", alignItems: "flex-start", gap: "var(--space-1)" }}>
        <div>
          <span style={{ color: "var(--success)" }}>● 空闲 {gpus.free}</span>
          {"  "}
          <span style={{ color: "var(--info)" }}>● DA 占用 {gpus.daUsed}</span>
          {"  "}
          <span style={{ color: "var(--warning)" }}>● 外部占用 {gpus.externalUsed}</span>
        </div>
        <div style={{ fontSize: "var(--text-xs)", color: "var(--text-tertiary)" }}>
          外部占用 = 非 DA 任务，不可分配
        </div>
      </div>
    </div>
  );
}

export function ResourceOverviewPanel() {
  const [stats, setStats] = useState<DashboardStats | null>(null);
  const [loading, setLoading] = useState(true);

  const fetchStats = useCallback(async () => {
    try {
      setLoading(true);
      const s = await api.getDashboardStats();
      setStats(s);
    } catch (err) {
      console.error("[Dashboard] failed to load stats:", err);
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => {
    fetchStats();
  }, [fetchStats]);

  if (loading && !stats) {
    return <div style={{ ...panelStyle, opacity: 0.6 }}>加载资源数据中…</div>;
  }
  if (!stats) {
    return <div style={panelStyle}>资源数据暂不可用</div>;
  }

  return (
    <div style={panelStyle}>
      <Link to="/host-servers" style={{ textDecoration: "none" }}>
        <MetricCard
          label="主机"
          value={String(stats.hosts.total)}
          sub={
            <>
              <span style={{ color: "var(--success)" }}>● 在线 {stats.hosts.active}</span>
              {"  "}
              {stats.hosts.down > 0 && <span style={{ color: "var(--error)" }}>● 离线 {stats.hosts.down}</span>}
            </>
          }
        />
      </Link>

      <GpuMetricCard gpus={stats.gpus} />

      <Link to="/workers" style={{ textDecoration: "none" }}>
        <MetricCard
          label="DA 实例"
          value={String(stats.workers.total)}
          sub={
            <>
              <span style={{ color: "var(--success)" }}>● 在线 {stats.workers.online}</span>
              {"  "}
              {stats.workers.pending > 0 && <span style={{ color: "var(--warning)" }}>● 待审批 {stats.workers.pending}</span>}
            </>
          }
        />
      </Link>

      <MetricCard
        label="用户分配"
        value={`${stats.users.assignedToWorker} / ${stats.users.total}`}
        sub={
          <span>
            已分配 / 总用户数（{stats.users.total > 0
              ? Math.round((stats.users.assignedToWorker / stats.users.total) * 100)
              : 0}%）
          </span>
        }
      />
    </div>
  );
}
