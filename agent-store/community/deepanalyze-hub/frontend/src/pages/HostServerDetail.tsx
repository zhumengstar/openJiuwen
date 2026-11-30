// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { useEffect, useState, useCallback, type CSSProperties } from "react";
import { useParams, Link } from "react-router-dom";
import { ArrowLeft } from "lucide-react";
import {
  api,
  type HostServer,
  type PortUsageEntry,
  type HostWorkerView,
  type HostEndpointView,
} from "../api/client.js";
import { GpuCardGrid } from "../components/hub/GpuCardGrid.js";
import { StatusBadge } from "../components/hub/StatusBadge.js";

/* -------------------------------------------------------------------------- */
/*  Component                                                                 */
/* -------------------------------------------------------------------------- */

/* -- Phase 4 Task 6: 已部署 DA 列表 + 本机端点 -- */

function HostWorkersSection({ hostId }: { hostId: string }) {
  const [workers, setWorkers] = useState<HostWorkerView[]>([]);
  const [loading, setLoading] = useState(true);

  const fetch = useCallback(async () => {
    try {
      setWorkers(await api.getHostWorkers(hostId));
    } catch (err) {
      console.error("[HostWorkers] failed:", err);
    } finally {
      setLoading(false);
    }
  }, [hostId]);

  useEffect(() => {
    fetch();
  }, [fetch]);

  if (loading) return <div>加载 DA 列表…</div>;
  if (workers.length === 0) {
    return <div style={{ color: "var(--text-tertiary)" }}>该主机尚未部署 DA</div>;
  }

  const tableStyle: CSSProperties = {
    width: "100%",
    borderCollapse: "collapse",
  };
  const thStyle: CSSProperties = {
    textAlign: "left",
    padding: "var(--space-2)",
    borderBottom: "1px solid var(--border-default)",
    fontSize: "var(--text-sm)",
  };
  const tdStyle: CSSProperties = {
    padding: "var(--space-2)",
    borderBottom: "1px solid var(--border-subtle)",
  };

  return (
    <table style={tableStyle}>
      <thead>
        <tr>
          <th style={thStyle}>Hostname</th>
          <th style={thStyle}>状态</th>
          <th style={thStyle}>用户</th>
          <th style={thStyle}>镜像</th>
          <th style={thStyle}>GPU</th>
          <th style={thStyle}>最近心跳</th>
        </tr>
      </thead>
      <tbody>
        {workers.map((w) => (
          <tr key={w.id}>
            <td style={tdStyle}>
              <Link to={`/workers/${w.id}`}>{w.hostname}</Link>
            </td>
            <td style={tdStyle}>
              <StatusBadge status={w.status} />
            </td>
            <td style={tdStyle}>{w.assignedUserName ?? "—"}</td>
            <td style={tdStyle}>{w.imageTag ?? "—"}</td>
            <td style={tdStyle}>
              {w.gpuDevice !== null ? `#${w.gpuDevice}` : "—"}
            </td>
            <td style={tdStyle}>
              {w.lastHeartbeatAt
                ? new Date(w.lastHeartbeatAt).toLocaleString()
                : "—"}
            </td>
          </tr>
        ))}
      </tbody>
    </table>
  );
}

function HostEndpointsSection({ hostId }: { hostId: string }) {
  const [endpoints, setEndpoints] = useState<HostEndpointView[]>([]);
  const [loading, setLoading] = useState(true);

  const fetch = useCallback(async () => {
    try {
      setEndpoints(await api.getHostEndpoints(hostId));
    } catch (err) {
      console.error("[HostEndpoints] failed:", err);
    } finally {
      setLoading(false);
    }
  }, [hostId]);

  useEffect(() => {
    fetch();
  }, [fetch]);

  if (loading) return <div>加载端点列表…</div>;
  if (endpoints.length === 0) {
    return (
      <div style={{ color: "var(--text-tertiary)" }}>该主机尚未暴露端点</div>
    );
  }

  const tableStyle: CSSProperties = {
    width: "100%",
    borderCollapse: "collapse",
  };
  const thStyle: CSSProperties = {
    textAlign: "left",
    padding: "var(--space-2)",
    borderBottom: "1px solid var(--border-default)",
    fontSize: "var(--text-sm)",
  };
  const tdStyle: CSSProperties = {
    padding: "var(--space-2)",
    borderBottom: "1px solid var(--border-subtle)",
  };

  const healthColor: Record<HostEndpointView["healthStatus"], string> = {
    healthy: "var(--success)",
    unhealthy: "var(--error)",
    unknown: "var(--text-tertiary)",
  };

  return (
    <table style={tableStyle}>
      <thead>
        <tr>
          <th style={thStyle}>模块</th>
          <th style={thStyle}>端点 URL</th>
          <th style={thStyle}>健康</th>
          <th style={thStyle}>GPU</th>
          <th style={thStyle}>显存</th>
          <th style={thStyle}>最近心跳</th>
        </tr>
      </thead>
      <tbody>
        {endpoints.map((e) => (
          <tr key={e.id}>
            <td style={tdStyle}>{e.module}</td>
            <td style={tdStyle}>
              <a href={e.endpointUrl} target="_blank" rel="noreferrer">
                {e.endpointUrl}
              </a>
            </td>
            <td style={{ ...tdStyle, color: healthColor[e.healthStatus] }}>
              ● {e.healthStatus}
            </td>
            <td style={tdStyle}>
              {e.isLocalGpu ? `#${e.deviceId ?? "?"}` : "API"}
            </td>
            <td style={tdStyle}>
              {e.memoryUsedMb ? `${e.memoryUsedMb} MB` : "—"}
            </td>
            <td style={tdStyle}>
              {new Date(e.lastHeartbeat).toLocaleString()}
            </td>
          </tr>
        ))}
      </tbody>
    </table>
  );
}

export function HostServerDetail() {
  const { id } = useParams<{ id: string }>();
  const [host, setHost] = useState<HostServer | null>(null);
  const [usage, setUsage] = useState<PortUsageEntry[]>([]);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);

  const load = useCallback(async () => {
    if (!id) return;
    setLoading(true);
    setError(null);
    try {
      const [hs, u] = await Promise.all([
        api.getHostServer(id),
        api.getHostServerPortUsage(id),
      ]);
      setHost(hs);
      setUsage(u.allocated);
    } catch (err) {
      setError(err instanceof Error ? err.message : "加载物理机详情失败");
    } finally {
      setLoading(false);
    }
  }, [id]);

  useEffect(() => {
    load();
  }, [load]);

  /* -- styles -- */

  const pageStyle: CSSProperties = {
    display: "flex",
    flexDirection: "column",
    gap: "var(--space-5)",
  };

  const backLinkStyle: CSSProperties = {
    display: "inline-flex",
    alignItems: "center",
    gap: "var(--space-1)",
    color: "var(--text-secondary)",
    textDecoration: "none",
    fontSize: "var(--text-sm)",
  };

  const titleStyle: CSSProperties = {
    fontSize: "var(--text-xl)",
    fontWeight: "var(--font-semibold)",
    color: "var(--text-primary)",
    margin: 0,
  };

  const loadingStyle: CSSProperties = {
    padding: "var(--space-10)",
    textAlign: "center",
    color: "var(--text-tertiary)",
    fontSize: "var(--text-sm)",
  };

  const errorStyle: CSSProperties = {
    padding: "var(--space-4) var(--space-5)",
    background: "var(--error-light)",
    border: "1px solid var(--error)",
    borderRadius: "var(--radius-lg)",
    color: "var(--error-dark)",
    fontSize: "var(--text-sm)",
  };

  const infoCardStyle: CSSProperties = {
    background: "var(--bg-card)",
    border: "1px solid var(--border-primary)",
    borderRadius: "var(--radius-xl)",
    padding: "var(--space-4) var(--space-5)",
    display: "grid",
    gridTemplateColumns: "repeat(auto-fill, minmax(280px, 1fr))",
    gap: "var(--space-3)",
    fontSize: "var(--text-sm)",
    color: "var(--text-primary)",
  };

  const labelStyle: CSSProperties = {
    color: "var(--text-tertiary)",
    marginRight: "var(--space-2)",
  };

  const sectionTitleStyle: CSSProperties = {
    fontSize: "var(--text-base)",
    fontWeight: "var(--font-semibold)",
    color: "var(--text-primary)",
    margin: 0,
  };

  const gridStyle: CSSProperties = {
    display: "grid",
    gridTemplateColumns: "repeat(auto-fill, minmax(120px, 1fr))",
    gap: "var(--space-2)",
  };

  const slotFreeStyle: CSSProperties = {
    padding: "var(--space-2)",
    borderRadius: "var(--radius-md)",
    fontSize: "var(--text-xs)",
    textAlign: "center",
    background: "var(--success-light)",
    border: "1px solid var(--success)",
    color: "var(--success-dark)",
  };

  const slotUsedStyle: CSSProperties = {
    padding: "var(--space-2)",
    borderRadius: "var(--radius-md)",
    fontSize: "var(--text-xs)",
    textAlign: "center",
    background: "var(--error-light)",
    border: "1px solid var(--error)",
    color: "var(--error-dark)",
  };

  const portMonoStyle: CSSProperties = {
    fontFamily: "var(--font-mono)",
    fontWeight: 600,
  };

  /* -- derived summary -- */

  const totalSlots = usage.length;
  const usedSlots = usage.filter((u) => u.worker_id).length;
  const freeSlots = totalSlots - usedSlots;

  if (loading) return <div style={loadingStyle}>加载中...</div>;
  if (error) return <div style={errorStyle}>{error}</div>;
  if (!host) return <div style={loadingStyle}>未找到该物理机</div>;

  return (
    <div style={pageStyle}>
      <Link to="/host-servers" style={backLinkStyle}>
        <ArrowLeft size={14} />
        返回列表
      </Link>

      <h2 style={titleStyle}>{host.hostname}</h2>

      <div style={infoCardStyle}>
        <div>
          <span style={labelStyle}>SSH:</span>
          <code style={portMonoStyle}>
            {host.ssh_user}@{host.ssh_target_host}:{host.ssh_target_port}
          </code>
        </div>
        <div>
          <span style={labelStyle}>状态:</span>
          {host.status}
        </div>
        <div>
          <span style={labelStyle}>资源:</span>
          {host.cpu_cores ?? "-"}c / {host.memory_gb ?? "-"}GB / GPU×
          {host.gpu_count}
          {host.gpu_model ? ` (${host.gpu_model})` : ""}
        </div>
        <div>
          <span style={labelStyle}>端口段:</span>
          <code style={portMonoStyle}>
            {host.port_range_start}-{host.port_range_end}
          </code>{" "}
          (block={host.port_block_size})
        </div>
        {host.notes && (
          <div style={{ gridColumn: "1 / -1" }}>
            <span style={labelStyle}>备注:</span>
            {host.notes}
          </div>
        )}
      </div>

      <div
        style={{
          display: "flex",
          alignItems: "center",
          gap: "var(--space-3)",
        }}
      >
        <h3 style={sectionTitleStyle}>端口段使用情况</h3>
        <span style={{ fontSize: "var(--text-xs)", color: "var(--text-tertiary)" }}>
          总 {totalSlots} · 已用 {usedSlots} · 空闲 {freeSlots}
        </span>
      </div>

      {usage.length === 0 ? (
        <div style={loadingStyle}>端口范围内无可用段</div>
      ) : (
        <div style={gridStyle}>
          {usage.map((u) => {
            const isFree = !u.worker_id;
            return (
              <div
                key={u.base_port}
                style={isFree ? slotFreeStyle : slotUsedStyle}
                title={
                  isFree
                    ? "空闲"
                    : `worker=${u.worker_id}${u.status ? ` status=${u.status}` : ""}`
                }
              >
                <div style={portMonoStyle}>{u.base_port}</div>
                <div style={{ marginTop: "var(--space-1)" }}>
                  {isFree ? (
                    <span>空闲</span>
                  ) : (
                    <div>
                      <div style={portMonoStyle}>
                        {(u.worker_id ?? "").slice(0, 8)}
                      </div>
                      {u.status && (
                        <div style={{ fontSize: 10, opacity: 0.8 }}>
                          {u.status}
                        </div>
                      )}
                    </div>
                  )}
                </div>
              </div>
            );
          })}
        </div>
      )}

      <div style={{ marginTop: "var(--space-6)" }}>
        <h3 style={{ fontSize: "var(--text-lg)", marginBottom: "var(--space-3)" }}>
          GPU 卡级占用
        </h3>
        <GpuCardGrid hostId={host.id} />
      </div>

      <div style={{ marginTop: "var(--space-6)" }}>
        <h3 style={{ fontSize: "var(--text-lg)", marginBottom: "var(--space-3)" }}>
          已部署 DA
        </h3>
        <HostWorkersSection hostId={host.id} />
      </div>

      <div style={{ marginTop: "var(--space-6)" }}>
        <h3 style={{ fontSize: "var(--text-lg)", marginBottom: "var(--space-3)" }}>
          本机暴露的端点
        </h3>
        <HostEndpointsSection hostId={host.id} />
      </div>
    </div>
  );
}
