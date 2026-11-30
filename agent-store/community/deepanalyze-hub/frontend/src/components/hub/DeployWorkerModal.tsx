// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { useState, useEffect, useCallback, type CSSProperties } from "react";
import {
  api,
  type HostServer,
  type PortUsageEntry,
} from "../../api/client.js";
import { Modal } from "../ui/Modal.js";
import { Button } from "../ui/Button.js";
import { Input } from "../ui/Input.js";
import { Select } from "../ui/Select.js";
import { ImageTagSelect } from "./ImageTagSelect.js";
import { UserSearchSelect, type PickedUser } from "./UserSearchSelect.js";
import { useUIStore } from "../../store/ui.js";

/* -------------------------------------------------------------------------- */
/*  Props                                                                     */
/* -------------------------------------------------------------------------- */

export interface DeployWorkerModalProps {
  open: boolean;
  onClose: () => void;
  onDeployed: () => void;
}

/* -------------------------------------------------------------------------- */
/*  Form state shape                                                          */
/* -------------------------------------------------------------------------- */

interface DeployForm {
  user: PickedUser | null;
  host_server_id: string;
  image_tag: string;
  inject_config: boolean;
  config_template_id: string;
  cpu_limit: number;
  mem_limit_mb: number;
  gpu_device: string; // Input gives string; convert at submit
  dry_run: boolean;
}

const defaultForm: DeployForm = {
  user: null,
  host_server_id: "",
  image_tag: "",
  inject_config: true,
  config_template_id: "global",
  cpu_limit: 4,
  mem_limit_mb: 8192,
  gpu_device: "",
  dry_run: false,
};

/* -------------------------------------------------------------------------- */
/*  GPU summary map type                                                      */
/* -------------------------------------------------------------------------- */

interface GpuSummary {
  total: number;
  free: number;
  da_used: number;
  external_used: number;
}

/* -------------------------------------------------------------------------- */
/*  Component                                                                 */
/* -------------------------------------------------------------------------- */

export function DeployWorkerModal({
  open,
  onClose,
  onDeployed,
}: DeployWorkerModalProps) {
  const addToast = useUIStore((s) => s.addToast);

  const [form, setForm] = useState<DeployForm>(defaultForm);
  const [hostServers, setHostServers] = useState<HostServer[]>([]);
  const [portUsage, setPortUsage] = useState<PortUsageEntry[]>([]);
  const [gpuSummaries, setGpuSummaries] = useState<Record<string, GpuSummary>>({});
  const [submitting, setSubmitting] = useState(false);
  const [error, setError] = useState<string | null>(null);

  /* ----- fetch host_servers when modal opens ----- */

  useEffect(() => {
    if (!open) return;
    let cancelled = false;
    (async () => {
      try {
        const hsResp = await api.getHostServers();
        if (!cancelled) {
          setHostServers(hsResp.items);
        }
      } catch {
        // Silently ignore — selects fall back to empty
      }
    })();
    return () => {
      cancelled = true;
    };
  }, [open]);

  /* ----- fetch GPU summaries for all active host servers in parallel ----- */

  useEffect(() => {
    if (!open || hostServers.length === 0) {
      setGpuSummaries({});
      return;
    }
    let cancelled = false;
    const activeHosts = hostServers.filter((h) => h.status === "active");
    (async () => {
      const results = await Promise.allSettled(
        activeHosts.map(async (h) => {
          const summary = await api.getHostServerGpuSummary(h.id);
          return { id: h.id, summary };
        }),
      );
      if (cancelled) return;
      const map: Record<string, GpuSummary> = {};
      for (const r of results) {
        if (r.status === "fulfilled") {
          map[r.value.id] = r.value.summary;
        }
        // Rejected entries are silently skipped — no suffix shown for that host
      }
      setGpuSummaries(map);
    })();
    return () => {
      cancelled = true;
    };
  }, [open, hostServers]);

  /* ----- fetch port usage when host_server changes ----- */

  useEffect(() => {
    if (!open || !form.host_server_id || form.host_server_id === "auto") {
      setPortUsage([]);
      return;
    }
    let cancelled = false;
    (async () => {
      try {
        const resp = await api.getHostServerPortUsage(form.host_server_id);
        if (!cancelled) setPortUsage(resp.allocated);
      } catch {
        if (!cancelled) setPortUsage([]);
      }
    })();
    return () => {
      cancelled = true;
    };
  }, [open, form.host_server_id]);

  /* ----- reset form when modal closes ----- */

  useEffect(() => {
    if (!open) {
      setForm(defaultForm);
      setError(null);
    }
  }, [open]);

  /* ----- field update helper ----- */

  const update = useCallback(
    <K extends keyof DeployForm>(key: K, value: DeployForm[K]) => {
      setForm((prev) => ({ ...prev, [key]: value }));
    },
    [],
  );

  /* ----- preview port: first free block in port usage ----- */

  const previewPort = portUsage.find((u) => !u.worker_id)?.base_port ?? null;
  const selectedHostServer = hostServers.find((h) => h.id === form.host_server_id);

  /* ----- submit ----- */

  const submit = async () => {
    setError(null);

    if (!form.user) {
      setError("请选择部署目标用户");
      return;
    }
    if (!form.host_server_id) {
      setError("请选择目标物理机");
      return;
    }
    if (!form.image_tag) {
      setError("请选择镜像版本");
      return;
    }

    setSubmitting(true);
    try {
      const gpuNum = form.gpu_device.trim()
        ? parseInt(form.gpu_device, 10)
        : undefined;
      const result = await api.deploy.create({
        organization_id: form.user.org_id ?? "",
        host_server_id: form.host_server_id,
        image_tag: form.image_tag,
        assigned_user_id: form.user.id,
        config_template_id: form.inject_config ? form.config_template_id : undefined,
        dry_run: form.dry_run,
        cpu_limit: form.cpu_limit,
        mem_limit_mb: form.mem_limit_mb,
        gpu_device: isNaN(gpuNum as number) ? undefined : gpuNum,
      });

      const portInfo = result.host_port
        ? ` · host_port=${result.host_port}`
        : "";
      const hostInfo =
        form.host_server_id === "auto" && result.host_server_id
          ? ` · host=${result.host_server_id}`
          : "";
      const verb = form.dry_run ? "预检完成" : "部署任务已创建";
      addToast(
        "success",
        `${verb}：job_id=${result.job_id.slice(0, 12)} (status=${result.status}${hostInfo}${portInfo})`,
      );
      onDeployed();
      onClose();
    } catch (err) {
      const msg = err instanceof Error ? err.message : String(err);
      setError(msg);
      addToast("error", msg);
    } finally {
      setSubmitting(false);
    }
  };

  /* ------------------------------------------------------------------ */
  /*  Styles                                                             */
  /* ------------------------------------------------------------------ */

  const formStyle: CSSProperties = {
    display: "flex",
    flexDirection: "column",
    gap: "var(--space-4)",
  };

  const rowStyle: CSSProperties = {
    display: "grid",
    gridTemplateColumns: "1fr 1fr",
    gap: "var(--space-3)",
  };

  const fieldLabelStyle: CSSProperties = {
    fontSize: "var(--text-sm)",
    fontWeight: "var(--font-medium)",
    color: "var(--text-primary)",
    marginBottom: "var(--space-1)",
  };

  const toggleRowStyle: CSSProperties = {
    display: "flex",
    alignItems: "center",
    gap: "var(--space-2)",
  };

  const errorBoxStyle: CSSProperties = {
    padding: "var(--space-3)",
    background: "var(--error-light)",
    border: "1px solid var(--error)",
    borderRadius: "var(--radius-md)",
    color: "var(--error-dark)",
    fontSize: "var(--text-sm)",
  };

  const sectionDividerStyle: CSSProperties = {
    height: 1,
    background: "var(--border-primary)",
    margin: "var(--space-1) 0",
  };

  const sectionTitleStyle: CSSProperties = {
    fontSize: "var(--text-sm)",
    fontWeight: 600,
    color: "var(--text-secondary)",
    textTransform: "uppercase",
    letterSpacing: "0.04em",
    marginBottom: "var(--space-2)",
  };

  /* ------------------------------------------------------------------ */
  /*  Render                                                             */
  /* ------------------------------------------------------------------ */

  const activeHosts = hostServers.filter((h) => h.status === "active");
  const hostServerOptions = [
    // Auto-scheduling sentinel — backend ranks eligible hosts by remaining
    // capacity (free GPUs > free port blocks > memory headroom).
    ...(activeHosts.length > 0
      ? [{ value: "auto", label: "自动调度 — 按剩余容量选择主机" }]
      : []),
    ...activeHosts.map((h) => {
      const gpu = gpuSummaries[h.id];
      const gpuSuffix = gpu ? ` · ${gpu.total} GPU 余 ${gpu.free}` : ` · ${h.gpu_count} GPU`;
      return {
        value: h.id,
        label: `${h.hostname} (${h.ssh_target_host})${gpuSuffix}`,
      };
    }),
  ];

  const configTemplateOptions = [
    { value: "global", label: "Global (全局默认)" },
    { value: "org", label: "Org (组织级覆盖)" },
    { value: "merged", label: "Merged (合并全局+组织)" },
  ];

  return (
    <Modal open={open} onClose={onClose} title="部署新 Worker" size="lg">
      <div style={formStyle}>
        {error && <div style={errorBoxStyle}>{error}</div>}

        {/* ── Section 1: 部署目标（用户搜索） ── */}
        <div>
          <div style={sectionTitleStyle}>部署目标</div>
          <div style={fieldLabelStyle}>目标用户 *</div>
          <UserSearchSelect
            value={form.user}
            onPick={(u) => {
              if (!u.id) {
                update("user", null);
              } else {
                update("user", { id: u.id, display_name: u.display_name, org_id: u.org_id });
              }
            }}
          />
        </div>

        <div style={sectionDividerStyle} />

        {/* ── Section 2: 目标物理机 ── */}
        <div>
          <div style={sectionTitleStyle}>目标机器</div>
          <div style={fieldLabelStyle}>物理机 *</div>
          <Select
            value={form.host_server_id}
            onChange={(v) => update("host_server_id", v)}
            options={hostServerOptions}
            placeholder="选择物理机..."
            searchable
            aria-label="目标物理机"
          />

          {form.host_server_id === "auto" && (
            <div
              style={{
                marginTop: "var(--space-2)",
                fontSize: "var(--text-xs)",
                color: "var(--text-tertiary)",
              }}
            >
              自动调度：Hub 在所有可用物理机中按剩余容量挑选（GPU 余量 → 端口余量 → 内存余量），
              实际分配的主机与端口见部署结果。
            </div>
          )}

          {/* Port preview */}
          {previewPort !== null && selectedHostServer && (
            <div
              style={{
                marginTop: "var(--space-2)",
                padding: "var(--space-3)",
                background: "var(--bg-tertiary)",
                border: "1px solid var(--border-primary)",
                borderRadius: "var(--radius-md)",
                fontSize: "var(--text-sm)",
                color: "var(--text-secondary)",
              }}
            >
              预计分配端口段：<b>{previewPort}-{previewPort + 6}</b>
              （实际端口以部署结果为准；容器内端口固定 21000）
            </div>
          )}
        </div>

        <div style={sectionDividerStyle} />

        {/* ── Section 3: 镜像与资源 ── */}
        <div>
          <div style={sectionTitleStyle}>镜像与资源</div>
          <div style={fieldLabelStyle}>镜像版本 *</div>
          <ImageTagSelect
            value={form.image_tag}
            onChange={(v) => update("image_tag", v)}
          />

          {/* CPU + MEM */}
          <div style={{ ...rowStyle, marginTop: "var(--space-3)" }}>
            <Input
              label="CPU 核数"
              type="number"
              value={String(form.cpu_limit)}
              onChange={(e) => update("cpu_limit", parseInt(e.target.value, 10) || 0)}
            />
            <Input
              label="内存 (MB)"
              type="number"
              value={String(form.mem_limit_mb)}
              onChange={(e) => update("mem_limit_mb", parseInt(e.target.value, 10) || 0)}
            />
          </div>

          {/* GPU device (optional) */}
          <div style={{ marginTop: "var(--space-3)" }}>
            <Input
              label="GPU 设备号（可选）"
              value={form.gpu_device}
              onChange={(e) => update("gpu_device", e.target.value)}
              placeholder="留空则不指定 — DA 内自助选"
            />
          </div>
        </div>

        <div style={sectionDividerStyle} />

        {/* ── Section 4: 配置注入 ── */}
        <div>
          <div style={sectionTitleStyle}>配置注入</div>
          <div style={toggleRowStyle}>
            <input
              id="deploy-inject-config"
              type="checkbox"
              checked={form.inject_config}
              onChange={(e) => update("inject_config", e.target.checked)}
            />
            <label
              htmlFor="deploy-inject-config"
              style={{
                fontSize: "var(--text-sm)",
                color: "var(--text-primary)",
                cursor: "pointer",
              }}
            >
              注入配置模板（首次部署时写入 da-config.yaml）
            </label>
          </div>

          {form.inject_config && (
            <div style={{ marginTop: "var(--space-2)" }}>
              <div style={fieldLabelStyle}>配置模板</div>
              <Select
                value={form.config_template_id}
                onChange={(v) => update("config_template_id", v)}
                options={configTemplateOptions}
                aria-label="配置模板"
              />
            </div>
          )}
        </div>

        {/* dry-run toggle */}
        <div style={toggleRowStyle}>
          <input
            id="deploy-dry-run"
            type="checkbox"
            checked={form.dry_run}
            onChange={(e) => update("dry_run", e.target.checked)}
          />
          <label
            htmlFor="deploy-dry-run"
            style={{
              fontSize: "var(--text-sm)",
              color: "var(--text-primary)",
              cursor: "pointer",
            }}
          >
            预检模式 (dry_run) — 仅验证 SSH/Docker/端口，不实际部署
          </label>
        </div>

        {/* Actions */}
        <div
          style={{
            display: "flex",
            justifyContent: "flex-end",
            gap: "var(--space-2)",
            marginTop: "var(--space-2)",
          }}
        >
          <Button variant="secondary" onClick={onClose} disabled={submitting}>
            取消
          </Button>
          <Button variant="primary" loading={submitting} onClick={submit}>
            {form.dry_run ? "预检" : "部署"}
          </Button>
        </div>
      </div>
    </Modal>
  );
}

export default DeployWorkerModal;
