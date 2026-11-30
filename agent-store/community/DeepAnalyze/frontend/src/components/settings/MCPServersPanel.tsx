// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 编码规范：为单语句分支补充花括号；日志输出统一收口到 logger

// =============================================================================
// DeepAnalyze - MCP Servers Panel
// Management UI for MCP (Model Context Protocol) server connections
// =============================================================================

import { useState, useEffect, useCallback } from "react";
import { api } from "../../api/client";
import type { MCPServerConfig, MCPServerStatus } from "../../types/index";
import { useToast } from "../../hooks/useToast";
import {
  Plus,
  Trash2,
  RefreshCw,
  Plug,
  PlugZap,
  AlertCircle,
  CheckCircle2,
  XCircle,
  Wrench,
  Server,
  Pencil,
  Power,
} from "lucide-react";
import { logErrorOutput } from '../../../../src/utils/logger.js';


// ---------------------------------------------------------------------------
// Shared styles
// ---------------------------------------------------------------------------

const inputStyle: React.CSSProperties = {
  width: "100%",
  padding: "var(--space-2) var(--space-3)",
  border: "1px solid var(--border-primary)",
  borderRadius: "var(--radius-lg)",
  fontSize: "var(--text-sm)",
  background: "var(--bg-primary)",
  color: "var(--text-primary)",
  outline: "none",
  boxSizing: "border-box",
  transition: "border-color var(--transition-fast)",
};

const labelStyle: React.CSSProperties = {
  display: "block",
  fontSize: "var(--text-sm)",
  fontWeight: "var(--font-medium)",
  color: "var(--text-secondary)",
  marginBottom: "var(--space-1)",
};

function secretMapToText(value: Record<string, string> | undefined): string {
  return Object.entries(value ?? {}).map(([key, secret]) => `${key}=${secret}`).join("\n");
}

function parseSecretText(value: string): Record<string, string> | undefined {
  if (!value.trim()) {
    return undefined;
  }
  const result: Record<string, string> = {};
  for (const line of value.split("\n")) {
    if (!line.trim()) {
      continue;
    }
    const separator = line.indexOf("=");
    if (separator <= 0) {
      throw new Error("每行必须使用 KEY=VALUE 格式");
    }
    const key = line.slice(0, separator).trim();
    if (!key) {
      throw new Error("配置键不能为空");
    }
    result[key] = line.slice(separator + 1).trim();
  }
  return Object.keys(result).length > 0 ? result : undefined;
}

function parseParams(value: string): Record<string, unknown> | undefined {
  if (!value.trim()) {
    return undefined;
  }
  const parsed: unknown = JSON.parse(value);
  if (typeof parsed !== "object" || parsed === null || Array.isArray(parsed)) {
    throw new Error("扩展参数必须是 JSON 对象");
  }
  return parsed as Record<string, unknown>;
}

// ---------------------------------------------------------------------------
// ServerEditor — add/edit form
// ---------------------------------------------------------------------------

function ServerEditor({
  onSave,
  onCancel,
  initial,
}: {
  onSave: (server: MCPServerConfig) => Promise<void>;
  onCancel: () => void;
  initial?: MCPServerConfig;
}) {
  const [id, setId] = useState(initial?.id ?? "");
  const [name, setName] = useState(initial?.name ?? "");
  const [type, setType] = useState<MCPServerConfig["type"]>(initial?.type ?? "stdio");
  const [command, setCommand] = useState(initial?.command ?? "");
  const [args, setArgs] = useState(initial?.args?.join(" ") ?? "");
  const [url, setUrl] = useState(initial?.url ?? "");
  const [envText, setEnvText] = useState(secretMapToText(initial?.env));
  const [authHeadersText, setAuthHeadersText] = useState(secretMapToText(initial?.authHeaders));
  const [clearEnv, setClearEnv] = useState(false);
  const [clearAuthHeaders, setClearAuthHeaders] = useState(false);
  const [callTimeoutSeconds, setCallTimeoutSeconds] = useState(initial?.callTimeoutSeconds?.toString() ?? "");
  const [paramsText, setParamsText] = useState(initial?.params ? JSON.stringify(initial.params, null, 2) : "");
  const [enabled, setEnabled] = useState(initial?.enabled !== false);
  const [formError, setFormError] = useState("");
  const [saving, setSaving] = useState(false);

  const isValid = Boolean(id.trim() && name.trim()
    && (type === "stdio" ? command.trim() : url.trim()));

  const handleSave = async () => {
    if (!isValid || saving) { return; }
    setFormError("");
    try {
      const timeout = callTimeoutSeconds.trim() ? Number(callTimeoutSeconds) : undefined;
      if (timeout !== undefined && (!Number.isFinite(timeout) || timeout <= 0 || timeout > 3600)) {
        throw new Error("调用超时必须大于 0 且不超过 3600 秒");
      }
      setSaving(true);
      await onSave({
        id: id.trim(),
        name: name.trim(),
        type,
        command: type === "stdio" ? command.trim() : undefined,
        args: type === "stdio" && args.trim() ? args.trim().split(/\s+/) : undefined,
        env: clearEnv ? {} : parseSecretText(envText),
        url: type !== "stdio" ? url.trim() : undefined,
        enabled,
        authHeaders: clearAuthHeaders ? {} : parseSecretText(authHeadersText),
        callTimeoutSeconds: timeout,
        params: parseParams(paramsText),
      });
    } catch (err) {
      setFormError(err instanceof Error ? err.message : "配置格式不正确");
    } finally {
      setSaving(false);
    }
  };

  const needsCommand = type === "stdio";
  const needsUrl = type !== "stdio";

  return (
    <div style={{
      display: "flex", flexDirection: "column", gap: "var(--space-3)",
      background: "var(--bg-secondary)", border: "1px solid var(--border-primary)",
      borderRadius: "var(--radius-xl)", padding: "var(--space-4)",
    }}>
      <h3 style={{ margin: 0, fontSize: "var(--text-base)", fontWeight: "var(--font-semibold)", color: "var(--text-primary)" }}>
        {initial ? "编辑 MCP 服务器" : "添加 MCP 服务器"}
      </h3>

      <div style={{ display: "flex", gap: "var(--space-3)" }}>
        <div style={{ flex: 1 }}>
          <label style={labelStyle}>ID *</label>
          <input type="text" value={id} readOnly={Boolean(initial)} onChange={(e) => setId(e.target.value)}
            placeholder="unique-server-id" style={inputStyle} />
        </div>
        <div style={{ flex: 1 }}>
          <label style={labelStyle}>名称 *</label>
          <input type="text" value={name} onChange={(e) => setName(e.target.value)}
            placeholder="My MCP Server" style={inputStyle} />
        </div>
      </div>

      <div>
        <label style={labelStyle}>连接类型</label>
        <div style={{ display: "flex", gap: 2, background: "var(--bg-primary)", borderRadius: "var(--radius-lg)", padding: 2 }}>
          {(["stdio", "sse", "streamable-http", "websocket"] as const).map((t) => (
            <button key={t} onClick={() => setType(t)} style={{
              flex: 1, padding: "var(--space-1) var(--space-2)",
              border: "none", borderRadius: "var(--radius-md)",
              background: type === t ? "var(--interactive-light)" : "transparent",
              color: type === t ? "var(--interactive)" : "var(--text-secondary)",
              fontSize: "var(--text-xs)", fontWeight: type === t ? 500 : 400,
              cursor: "pointer", transition: "all var(--transition-fast)",
            }}>
              {t}
            </button>
          ))}
        </div>
      </div>

      {needsCommand && (
        <>
          <div>
            <label style={labelStyle}>命令 *</label>
            <input type="text" value={command} onChange={(e) => setCommand(e.target.value)}
              placeholder="npx" style={inputStyle} />
          </div>
          <div>
            <label style={labelStyle}>参数</label>
            <input type="text" value={args} onChange={(e) => setArgs(e.target.value)}
              placeholder="-y @modelcontextprotocol/server-github" style={inputStyle} />
          </div>
        </>
      )}

      {needsUrl && (
        <div>
          <label style={labelStyle}>URL *</label>
          <input type="text" value={url} onChange={(e) => setUrl(e.target.value)}
            placeholder="http://localhost:3001/sse" style={inputStyle} />
        </div>
      )}

      <div style={{ display: "flex", gap: "var(--space-3)", alignItems: "flex-end" }}>
        <div style={{ flex: 1 }}>
          <label style={labelStyle}>调用超时（秒）</label>
          <input type="number" min="0.1" max="3600" step="0.1" value={callTimeoutSeconds}
            onChange={(e) => setCallTimeoutSeconds(e.target.value)} placeholder="默认"
            style={inputStyle} />
        </div>
        <label style={{ ...labelStyle, display: "flex", alignItems: "center", gap: "var(--space-2)", marginBottom: 10 }}>
          <input type="checkbox" checked={enabled} onChange={(e) => setEnabled(e.target.checked)} />
          启用
        </label>
      </div>

      <div>
        <label style={labelStyle}>环境变量 (KEY=VALUE, 每行一个)</label>
        <textarea value={envText} disabled={clearEnv} onChange={(e) => setEnvText(e.target.value)}
          placeholder={"GITHUB_TOKEN=ghp_..."}
          rows={3} style={{ ...inputStyle, resize: "vertical", minHeight: 60, fontFamily: "monospace" }} />
        {initial?.env && Object.keys(initial.env).length > 0 && (
          <label style={{ ...labelStyle, display: "flex", alignItems: "center", gap: "var(--space-2)", marginTop: "var(--space-1)" }}>
            <input type="checkbox" checked={clearEnv} onChange={(e) => setClearEnv(e.target.checked)} />
            清除已保存的环境变量
          </label>
        )}
      </div>

      <div>
        <label style={labelStyle}>认证请求头（空值保留原密钥）</label>
        <textarea value={authHeadersText} disabled={clearAuthHeaders}
          onChange={(e) => setAuthHeadersText(e.target.value)}
          placeholder={"Authorization=Bearer ..."}
          rows={3} style={{ ...inputStyle, resize: "vertical", minHeight: 60, fontFamily: "monospace" }} />
        {initial?.authHeaders && Object.keys(initial.authHeaders).length > 0 && (
          <label style={{ ...labelStyle, display: "flex", alignItems: "center", gap: "var(--space-2)", marginTop: "var(--space-1)" }}>
            <input type="checkbox" checked={clearAuthHeaders} onChange={(e) => setClearAuthHeaders(e.target.checked)} />
            清除已保存的认证请求头
          </label>
        )}
      </div>

      <div>
        <label style={labelStyle}>扩展参数 (JSON)</label>
        <textarea value={paramsText} onChange={(e) => setParamsText(e.target.value)}
          placeholder={'{"key":"value"}'}
          rows={4} style={{ ...inputStyle, resize: "vertical", minHeight: 80, fontFamily: "monospace" }} />
      </div>

      {formError && (
        <div role="alert" style={{ color: "var(--error)", fontSize: "var(--text-xs)" }}>{formError}</div>
      )}

      <div style={{ display: "flex", gap: "var(--space-2)", justifyContent: "flex-end" }}>
        <button onClick={onCancel} style={{
          padding: "var(--space-2) var(--space-4)", border: "1px solid var(--border-primary)",
          borderRadius: "var(--radius-lg)", background: "var(--bg-primary)", color: "var(--text-secondary)",
          fontSize: "var(--text-sm)", cursor: "pointer",
        }}>
          取消
        </button>
        <button onClick={handleSave} disabled={!isValid || saving} style={{
          padding: "var(--space-2) var(--space-4)", border: "none",
          borderRadius: "var(--radius-lg)", fontSize: "var(--text-sm)", fontWeight: 500,
          background: isValid && !saving ? "var(--interactive)" : "var(--bg-hover)",
          color: isValid && !saving ? "#fff" : "var(--text-tertiary)",
          cursor: isValid && !saving ? "pointer" : "not-allowed",
        }}>
          {saving ? "保存中..." : initial ? "保存" : "添加"}
        </button>
      </div>
    </div>
  );
}

// ---------------------------------------------------------------------------
// ServerCard — displays a single server with actions
// ---------------------------------------------------------------------------

function ServerCard({
  config,
  status,
  statusQueryError,
  onConnect,
  onEdit,
  onToggle,
  onDelete,
}: {
  config: MCPServerConfig;
  status: MCPServerStatus | undefined;
  statusQueryError: string;
  onConnect: (id: string) => void;
  onEdit: (config: MCPServerConfig) => void;
  onToggle: (config: MCPServerConfig) => void;
  onDelete: (id: string) => void;
}) {
  const statusIcon = status?.status === "connected"
    ? <CheckCircle2 size={12} style={{ color: "var(--success)" }} />
    : status?.status === "configured"
      ? <AlertCircle size={12} style={{ color: "var(--warning)" }} />
    : status?.status === "failed"
      ? <XCircle size={12} style={{ color: "var(--error)" }} />
      : <RefreshCw size={12} style={{ color: "var(--text-tertiary)" }} />;

  const statusLabel = status?.status === "connected"
    ? `已连接 (${status.toolCount} 工具)`
    : status?.status === "configured"
      ? "已保存（未验证连接，下次任务生效）"
    : status?.status === "disabled"
      ? "已禁用"
    : status?.status === "not_found"
      ? "配置未找到"
    : status?.status === "failed"
      ? "连接失败"
      : statusQueryError
        ? "状态未知（查询失败）"
        : "未连接";

  return (
    <div style={{
      border: "1px solid var(--border-primary)",
      borderRadius: "var(--radius-xl)",
      background: "var(--bg-primary)",
      padding: "var(--space-3)",
      display: "flex", flexDirection: "column", gap: "var(--space-2)",
    }}>
      {/* Header */}
      <div style={{ display: "flex", alignItems: "center", gap: "var(--space-2)" }}>
        <Server size={14} style={{ color: "var(--text-tertiary)", flexShrink: 0 }} />
        <div style={{ flex: 1, minWidth: 0 }}>
          <div style={{
            fontSize: "var(--text-sm)", fontWeight: 500, color: "var(--text-primary)",
            overflow: "hidden", textOverflow: "ellipsis", whiteSpace: "nowrap",
          }}>
            {config.name}
          </div>
          <div style={{
            fontSize: "var(--text-xs)", color: "var(--text-tertiary)",
            display: "flex", alignItems: "center", gap: "var(--space-1)", marginTop: 2,
          }}>
            <code style={{ background: "var(--bg-secondary)", padding: "0 var(--space-1)", borderRadius: "var(--radius-sm)" }}>
              {config.type}
            </code>
            {statusIcon}
            <span>{statusLabel}</span>
          </div>
        </div>
        <div style={{ display: "flex", gap: 2 }}>
          <button onClick={() => onToggle(config)} title={config.enabled ? "禁用" : "启用"} style={actionBtnStyle}
            onMouseEnter={(e) => { e.currentTarget.style.color = "var(--interactive)"; }}
            onMouseLeave={(e) => { e.currentTarget.style.color = "var(--text-tertiary)"; }}>
            <Power size={14} />
          </button>
          <button onClick={() => onConnect(config.id)} title="确认配置（下次任务生效）" style={actionBtnStyle}
            onMouseEnter={(e) => { e.currentTarget.style.color = "var(--interactive)"; }}
            onMouseLeave={(e) => { e.currentTarget.style.color = "var(--text-tertiary)"; }}>
            <Plug size={14} />
          </button>
          <button onClick={() => onEdit(config)} title="编辑" style={actionBtnStyle}
            onMouseEnter={(e) => { e.currentTarget.style.color = "var(--interactive)"; }}
            onMouseLeave={(e) => { e.currentTarget.style.color = "var(--text-tertiary)"; }}>
            <Pencil size={14} />
          </button>
          <button onClick={() => onDelete(config.id)} title="删除" style={actionBtnStyle}
            onMouseEnter={(e) => { e.currentTarget.style.color = "var(--error)"; }}
            onMouseLeave={(e) => { e.currentTarget.style.color = "var(--text-tertiary)"; }}>
            <Trash2 size={14} />
          </button>
        </div>
      </div>

      {/* Details */}
      {config.type === "stdio" && config.command && (
        <div style={{ fontSize: "var(--text-xs)", color: "var(--text-tertiary)", background: "var(--bg-secondary)", padding: "var(--space-1) var(--space-2)", borderRadius: "var(--radius-md)" }}>
          {config.command} {config.args?.join(" ") ?? ""}
        </div>
      )}
      {config.type !== "stdio" && config.url && (
        <div style={{ fontSize: "var(--text-xs)", color: "var(--text-tertiary)", background: "var(--bg-secondary)", padding: "var(--space-1) var(--space-2)", borderRadius: "var(--radius-md)" }}>
          {config.url}
        </div>
      )}
      {status?.error && (
        <div style={{ fontSize: "var(--text-xs)", color: "var(--error)", display: "flex", alignItems: "flex-start", gap: "var(--space-1)" }}>
          <AlertCircle size={12} style={{ flexShrink: 0, marginTop: 2 }} />
          <span style={{ wordBreak: "break-word" }}>{status.error}</span>
        </div>
      )}
      {statusQueryError && !status && (
        <div style={{ fontSize: "var(--text-xs)", color: "var(--error)", display: "flex", alignItems: "flex-start", gap: "var(--space-1)" }}>
          <AlertCircle size={12} style={{ flexShrink: 0, marginTop: 2 }} />
          <span style={{ wordBreak: "break-word" }}>状态查询失败：{statusQueryError}</span>
        </div>
      )}
    </div>
  );
}

const actionBtnStyle: React.CSSProperties = {
  display: "flex", alignItems: "center", justifyContent: "center",
  width: 28, height: 28, borderRadius: "var(--radius-md)",
  border: "none", background: "transparent",
  color: "var(--text-tertiary)", cursor: "pointer",
  transition: "color var(--transition-fast)",
};

// ---------------------------------------------------------------------------
// MCPServersPanel — main component
// ---------------------------------------------------------------------------

export function MCPServersPanel() {
  const { success, error: showError } = useToast();
  const [servers, setServers] = useState<MCPServerConfig[]>([]);
  const [statuses, setStatuses] = useState<MCPServerStatus[]>([]);
  const [statusQueryError, setStatusQueryError] = useState("");
  const [loading, setLoading] = useState(true);
  const [showAdd, setShowAdd] = useState(false);
  const [editingServer, setEditingServer] = useState<MCPServerConfig | undefined>();
  const [connecting, setConnecting] = useState<string | null>(null);

  const loadData = useCallback(async () => {
    try {
      const [serverResult, statusResult] = await Promise.allSettled([
        api.listMCPServers(),
        api.getMCPStatus(),
      ]);
      if (serverResult.status === "rejected") {
        throw serverResult.reason;
      }
      const serverList = serverResult.value;
      setServers(Array.isArray(serverList) ? serverList : []);
      if (statusResult.status === "fulfilled") {
        const statusList = statusResult.value;
        setStatuses(Array.isArray(statusList) ? statusList : []);
        setStatusQueryError("");
      } else {
        setStatuses([]);
        setStatusQueryError(statusResult.reason instanceof Error
          ? statusResult.reason.message
          : String(statusResult.reason));
      }
    } catch (err) {
      logErrorOutput("Failed to load MCP servers:", err);
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => { loadData(); }, [loadData]);

  const handleSave = async (server: MCPServerConfig) => {
    const updating = servers.some((item) => item.id === server.id);
    try {
      await api.addMCPServer(server);
      success(`MCP 服务器 "${server.name}" ${updating ? "已更新，下次任务生效" : "已添加"}`);
      setShowAdd(false);
      setEditingServer(undefined);
      await loadData();
    } catch (err) {
      showError(err instanceof Error ? err.message : "保存失败");
    }
  };

  const handleToggle = async (server: MCPServerConfig) => {
    if (connecting) { return; }
    setConnecting(server.id);
    try {
      await api.addMCPServer({ ...server, enabled: !server.enabled });
      success(`${server.enabled ? "已禁用" : "已启用"}，下次任务生效`);
      await loadData();
    } catch (err) {
      showError(err instanceof Error ? err.message : "状态更新失败");
    } finally {
      setConnecting(null);
    }
  };

  const handleConnect = async (id: string) => {
    if (connecting) { return; }
    setConnecting(id);
    try {
      const result = await api.connectMCPServer(id);
      if (result.status?.status === "configured") {
        success("配置已保存，下次任务生效；连接未验证");
      } else if (result.status?.status === "disabled") {
        success("配置已保存，服务器保持禁用");
      } else {
        showError(result.status?.error || "MCP 配置未找到");
      }
      await loadData();
    } catch (err) {
      showError(err instanceof Error ? err.message : "连接失败");
    } finally {
      setConnecting(null);
    }
  };

  const handleDelete = async (id: string) => {
    try {
      await api.deleteMCPServer(id);
      success("已删除");
      await loadData();
    } catch (err) {
      showError("删除失败");
    }
  };

  const getStatus = (id: string) => statuses.find(s => s.id === id);

  return (
    <div style={{ display: "flex", flexDirection: "column", gap: "var(--space-4)", padding: "var(--space-4)" }}>
      {/* Header */}
      <div style={{ display: "flex", alignItems: "center", justifyContent: "space-between" }}>
        <h3 style={{ margin: 0, fontSize: "var(--text-base)", fontWeight: "var(--font-semibold)", color: "var(--text-primary)", display: "flex", alignItems: "center", gap: "var(--space-2)" }}>
          <Wrench size={16} />
          MCP 服务
        </h3>
        <div style={{ display: "flex", gap: "var(--space-2)" }}>
          <button onClick={loadData} title="刷新" style={{
            ...actionBtnStyle, width: 32, height: 32,
            border: "1px solid var(--border-primary)",
          }} onMouseEnter={(e) => { e.currentTarget.style.background = "var(--bg-hover)"; }}
             onMouseLeave={(e) => { e.currentTarget.style.background = "transparent"; }}>
            <RefreshCw size={14} />
          </button>
          <button onClick={() => { setEditingServer(undefined); setShowAdd(true); }} style={{
            display: "flex", alignItems: "center", gap: "var(--space-1)",
            padding: "var(--space-1) var(--space-3)",
            background: "var(--interactive)", color: "#fff",
            fontSize: "var(--text-sm)", fontWeight: 500,
            borderRadius: "var(--radius-lg)", border: "none", cursor: "pointer",
          }}>
            <Plus size={14} /> 添加
          </button>
        </div>
      </div>

      {/* Info text */}
      <div style={{
        fontSize: "var(--text-xs)", color: "var(--text-tertiary)",
        background: "var(--bg-secondary)", padding: "var(--space-2) var(--space-3)",
        borderRadius: "var(--radius-md)", lineHeight: 1.5,
      }}>
        MCP (Model Context Protocol) 允许连接外部工具服务器（如 GitHub、Slack、数据库等），
        让 Agent 可以调用这些工具。配置会在下次任务随运行快照传给远端引擎；连接和工具发现不在保存时验证。
      </div>

      {/* Add/edit form */}
      {(showAdd || editingServer) && (
        <ServerEditor
          key={editingServer?.id ?? "new"}
          initial={editingServer}
          onSave={handleSave}
          onCancel={() => { setShowAdd(false); setEditingServer(undefined); }}
        />
      )}

      {/* Server list */}
      {loading ? (
        <div style={{ textAlign: "center", padding: "var(--space-8)", color: "var(--text-tertiary)", fontSize: "var(--text-sm)" }}>
          加载中...
        </div>
      ) : servers.length === 0 ? (
        <div style={{ textAlign: "center", padding: "var(--space-8)", color: "var(--text-tertiary)" }}>
          <Server size={32} style={{ marginBottom: "var(--space-3)", opacity: 0.4 }} />
          <p style={{ fontSize: "var(--text-sm)", margin: 0 }}>暂无 MCP 服务器</p>
          <p style={{ fontSize: "var(--text-xs)", margin: 0, marginTop: "var(--space-1)" }}>
            点击「添加」配置第一个 MCP 服务器
          </p>
        </div>
      ) : (
        <div style={{ display: "flex", flexDirection: "column", gap: "var(--space-2)" }}>
          <div style={{
            display: "flex", gap: "var(--space-4)", padding: "var(--space-2) var(--space-3)",
            background: "var(--bg-secondary)", borderRadius: "var(--radius-lg)",
            fontSize: "var(--text-xs)", color: "var(--text-tertiary)",
          }}>
            <span>共 {servers.length} 个服务器</span>
            <span style={{ color: "var(--text-secondary)" }}>{statuses.filter(s => s.status === "configured").length} 已配置</span>
          </div>
          {servers.map((server) => (
            <ServerCard
              key={server.id}
              config={server}
              status={getStatus(server.id)}
              statusQueryError={statusQueryError}
              onConnect={handleConnect}
              onEdit={(config) => { setShowAdd(false); setEditingServer(config); }}
              onToggle={handleToggle}
              onDelete={handleDelete}
            />
          ))}
        </div>
      )}
    </div>
  );
}
