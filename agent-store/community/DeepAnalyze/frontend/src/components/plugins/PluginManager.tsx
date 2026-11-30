// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 编码规范：为单语句分支补充花括号

// =============================================================================
// DeepAnalyze - PluginManager Component
// Plugin management panel showing installed plugins
// =============================================================================

import { useState, useEffect, useCallback, useRef } from "react";
import { api } from "../../api/client";
import { useToast } from "../../hooks/useToast";
import { useConfirm } from "../../hooks/useConfirm";
import { Spinner } from "../ui/Spinner";
import { Button } from "../ui/Button";
import { Badge } from "../ui/Badge";
import { EmptyState } from "../ui/EmptyState";
import { ToggleSwitch } from "../ui/ToggleSwitch";
import type {
  PluginActivationStatus,
  PluginInfo,
  PluginOperationResult,
  PluginRuntimeState,
} from "../../types/index";
import {
  Puzzle,
  Trash2,
  RefreshCw,
  Package,
  AlertCircle,
  Wrench,
  Bot,
  Search,
  Settings2,
  Upload,
} from "lucide-react";

const runtimeStatusView = {
  active: { label: "已激活", variant: "success" },
  inactive: { label: "未激活", variant: "default" },
  pending: { label: "待确认", variant: "warning" },
  pending_reload: { label: "待确认", variant: "warning" },
  failed: { label: "操作失败", variant: "error" },
  mismatch: { label: "状态不一致", variant: "warning" },
  degraded: { label: "部分激活", variant: "warning" },
  unknown: { label: "无法确认", variant: "default" },
  not_installed: { label: "未安装", variant: "error" },
} as const;

function desiredEnabled(plugin: PluginInfo): boolean {
  return plugin.desiredEnabled ?? plugin.enabled;
}

function javaActive(state: PluginRuntimeState): boolean | undefined {
  if (typeof state.active === "boolean") { return state.active; }
  if (state.activationStatus === "active") { return true; }
  if (state.activationStatus === "inactive" || state.activationStatus === "not_installed") {
    return false;
  }
  return undefined;
}

function hasDirectJavaState(plugin: PluginInfo): boolean {
  if (plugin.active !== undefined) { return true; }
  if (plugin.runtimeStatus !== undefined) { return false; }
  return plugin.generation !== undefined
    || (plugin.activationStatus !== undefined
      && !["pending", "pending_reload", "unknown"].includes(plugin.activationStatus));
}

function reportedRuntimeStatus(plugin: PluginInfo): PluginActivationStatus {
  const reported = plugin.activationStatus;
  if (reported && reported in runtimeStatusView) { return reported; }
  const active = javaActive(plugin);
  return active === undefined ? "unknown" : active ? "active" : "inactive";
}

function runtimeStatus(plugin: PluginInfo): PluginActivationStatus {
  const reported = reportedRuntimeStatus(plugin);
  const active = javaActive(plugin);
  if ((reported === "active" || reported === "inactive")
    && active !== undefined && active !== desiredEnabled(plugin)) {
    return "mismatch";
  }
  return reported;
}

function runtimeDetail(plugin: PluginInfo, status: PluginActivationStatus): string {
  const active = javaActive(plugin);
  switch (status) {
    case "active":
      return "Java 已激活该插件，实际状态与配置期望一致。";
    case "inactive":
      return "Java 未激活该插件，实际状态与禁用配置一致。";
    case "pending":
    case "pending_reload":
      return "Java 尚未确认最终运行状态，请稍后刷新；配置保存不代表已激活。";
    case "failed":
      return "Java 插件操作或激活失败，请根据错误信息检查执行引擎。";
    case "mismatch":
      return active === true
        ? "Java 实际已激活，但配置期望为禁用；请刷新并检查执行引擎状态。"
        : active === false
          ? "Java 实际未激活，但配置期望为启用；请检查插件包和执行引擎日志。"
          : "配置期望与 Java 返回的激活状态不一致，请检查执行引擎。";
    case "degraded":
      return "Java 仅返回部分插件能力可用，请检查插件与执行引擎状态。";
    case "not_installed":
      return "Java 未安装该插件，或插件已经删除。";
    default:
      return plugin.runtimeError
        ? "Java 插件状态读取失败，无法确认实际运行情况。"
        : "未获取 Java 插件运行状态，不能根据配置、上传或对账结果推断已激活。";
  }
}

function javaToolNames(plugin: PluginInfo): string[] | undefined {
  if (!hasDirectJavaState(plugin)) { return undefined; }
  return plugin.runtimeToolNames ?? plugin.toolNames;
}

function mergeRuntimeResult(plugin: PluginInfo, result: PluginOperationResult): PluginInfo {
  const desired = result.desiredEnabled ?? result.enabled;
  const hasRuntimeResult = result.active !== undefined
    || result.loaded !== undefined
    || result.activationStatus !== undefined
    || result.generation !== undefined
    || result.updatedAt !== undefined
    || result.toolNames !== undefined
    || result.runtimeToolNames !== undefined
    || result.runtimeError !== undefined;
  return {
    ...plugin,
    enabled: desired ?? plugin.enabled,
    desiredEnabled: desired ?? plugin.desiredEnabled,
    active: hasRuntimeResult ? result.active : undefined,
    loaded: hasRuntimeResult ? result.loaded : undefined,
    activationStatus: result.activationStatus ?? (hasRuntimeResult ? "unknown" : "pending_reload"),
    generation: hasRuntimeResult ? result.generation : undefined,
    updatedAt: hasRuntimeResult ? result.updatedAt : undefined,
    runtimeStatus: undefined,
    runtimeToolNames: hasRuntimeResult
      ? result.runtimeToolNames ?? result.toolNames
      : undefined,
    runtimeObservedAt: hasRuntimeResult ? result.updatedAt : undefined,
    runtimeError: hasRuntimeResult ? result.runtimeError : undefined,
  };
}

function toggleFeedback(
  name: string,
  desired: boolean,
  result: PluginOperationResult,
): { message: string; failed: boolean } {
  const active = javaActive(result);
  if (result.activationStatus === "failed") {
    return { message: `${name} Java 运行状态更新失败`, failed: true };
  }
  if (result.activationStatus === "mismatch") {
    return { message: `${name} 配置已保存，但 Java 实际状态与配置期望不一致`, failed: true };
  }
  if (result.activationStatus === "degraded") {
    return { message: `${name} 配置已保存，但 Java 仅部分插件能力可用`, failed: true };
  }
  if (result.activationStatus === "pending" || result.activationStatus === "pending_reload") {
    return { message: `${name} 设置已保存，Java 运行状态请刷新确认`, failed: false };
  }
  if (active === desired) {
    return { message: `${name} 已在 Java 执行引擎中${desired ? "启用" : "禁用"}`, failed: false };
  }
  if (active !== undefined) {
    return {
      message: `${name} 配置已保存，但 Java ${active ? "仍处于激活状态" : "尚未激活"}`,
      failed: true,
    };
  }
  return { message: `${name} 设置已保存，Java 运行状态请刷新确认`, failed: false };
}

function formatObservedAt(value: string): string {
  const date = new Date(value);
  return Number.isNaN(date.getTime())
    ? value
    : date.toLocaleString("zh-CN", { hour12: false });
}

export function PluginManager() {
  const { success, error: toastError } = useToast();
  const confirm = useConfirm();
  const [plugins, setPlugins] = useState<PluginInfo[]>([]);
  const [loading, setLoading] = useState(true);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [discovering, setDiscovering] = useState(false);
  const [togglingId, setTogglingId] = useState<string | null>(null);
  const [deletingId, setDeletingId] = useState<string | null>(null);
  const [configuringId, setConfiguringId] = useState<string | null>(null);
  const [configDraft, setConfigDraft] = useState("");
  const [savingConfig, setSavingConfig] = useState(false);
  const [uploading, setUploading] = useState(false);
  const [dragging, setDragging] = useState(false);
  const [selectedFile, setSelectedFile] = useState<File | null>(null);
  const fileInputRef = useRef<HTMLInputElement>(null);

  const loadPlugins = useCallback(async () => {
    setLoading(true);
    setLoadError(null);
    try {
      const data = await api.listPlugins();
      setPlugins(data);
    } catch (err) {
      setLoadError(
        err instanceof Error ? err.message : "Failed to load plugins"
      );
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => {
    loadPlugins();
  }, [loadPlugins]);

  const handleToggle = async (plugin: PluginInfo) => {
    setTogglingId(plugin.id);
    const desired = !desiredEnabled(plugin);
    try {
      const result = desiredEnabled(plugin)
        ? await api.disablePlugin(plugin.id)
        : await api.enablePlugin(plugin.id);
      setPlugins((current) => current.map((item) => item.id === plugin.id
        ? mergeRuntimeResult(item, result)
        : item));
      const feedback = toggleFeedback(plugin.name, desired, result);
      if (feedback.failed) {
        toastError(feedback.message);
      } else {
        success(feedback.message);
      }
      await loadPlugins();
    } catch (err) {
      toastError(err instanceof Error ? err.message : "操作失败");
      await loadPlugins();
    } finally {
      setTogglingId(null);
    }
  };

  const handleUpload = async () => {
    if (!selectedFile || uploading) { return; }
    if (!selectedFile.name.toLowerCase().endsWith('.zip')) {
      toastError('请选择 ZIP 格式的插件包');
      return;
    }
    setUploading(true);
    try {
      const result = await api.uploadPlugin(selectedFile);
      const active = javaActive(result);
      if (result.activationStatus === "failed") {
        toastError(`插件 ${result.pluginId} Java 安装或激活失败`);
      } else if (active === true) {
        success(`插件 ${result.pluginId} 已在 Java 执行引擎中安装并激活`);
      } else if (active === false) {
        toastError(`插件 ${result.pluginId} 安装包已保存，但 Java 尚未激活`);
      } else {
        success(`插件 ${result.pluginId} 安装包已保存，Java 激活状态请刷新确认`);
      }
      setSelectedFile(null);
      if (fileInputRef.current) { fileInputRef.current.value = ''; }
      await loadPlugins();
    } catch (err) {
      toastError(err instanceof Error ? err.message : '上传插件失败');
    } finally {
      setUploading(false);
    }
  };

  const handleDrop = (event: React.DragEvent<HTMLDivElement>) => {
    event.preventDefault();
    setDragging(false);
    if (uploading) { return; }
    const file = event.dataTransfer.files[0];
    if (!file) { return; }
    if (!file.name.toLowerCase().endsWith('.zip')) {
      toastError('只支持 ZIP 格式的插件包');
      return;
    }
    setSelectedFile(file);
  };

  const handleDiscover = async () => {
    setDiscovering(true);
    try {
      const discovered = await api.discoverPlugins();
      await loadPlugins();
      success(discovered.length > 0
        ? `扫描完成，发现 ${discovered.length} 个插件`
        : "未发现插件，请确认插件已放入共享插件目录");
    } catch (err) {
      toastError(err instanceof Error ? err.message : "扫描插件目录失败");
    } finally {
      setDiscovering(false);
    }
  };

  const handleConfigure = (plugin: PluginInfo) => {
    setConfiguringId(plugin.id);
    setConfigDraft(JSON.stringify(plugin.config ?? {}, null, 2));
  };

  const handleSaveConfig = async (plugin: PluginInfo) => {
    let parsed: unknown;
    try {
      parsed = JSON.parse(configDraft);
    } catch {
      toastError("配置必须是合法 JSON");
      return;
    }
    if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
      toastError("配置必须是 JSON 对象");
      return;
    }
    setSavingConfig(true);
    try {
      await api.updatePluginConfig(plugin.id, parsed as Record<string, unknown>);
      success(`${plugin.name} 配置已保存，Java 运行状态以刷新结果为准`);
      setConfiguringId(null);
      await loadPlugins();
    } catch (err) {
      toastError(err instanceof Error ? err.message : "保存配置失败");
    } finally {
      setSavingConfig(false);
    }
  };

  const handleDelete = async (id: string) => {
    const ok = await confirm({
      title: "删除插件",
      message: "确定要删除此插件吗？此操作不可撤销。",
      variant: "danger",
    });
    if (!ok) { return; }
    setDeletingId(id);
    try {
      const result = await api.deletePlugin(id);
      if (result.activationStatus === "failed") {
        toastError("Java 插件删除失败");
      } else if (result.activationStatus === "not_installed" || result.active === false) {
        success("插件已从 Java 执行引擎删除");
      } else {
        success("TS 侧插件已移除，Java 运行状态请刷新确认");
      }
      await loadPlugins();
    } catch (err) {
      toastError(err instanceof Error ? err.message : "删除失败");
      await loadPlugins();
    } finally {
      setDeletingId(null);
    }
  };

  // ===========================================================================
  // Loading state
  // ===========================================================================
  if (loading) {
    return (
      <div style={styles.page}>
        <div style={styles.centerContainer}>
          <Spinner size="lg" />
        </div>
      </div>
    );
  }

  // ===========================================================================
  // Main render
  // ===========================================================================
  return (
    <div style={styles.page}>
      <div style={styles.content}>
        {/* Header */}
        <div style={styles.header}>
          <div>
            <h2 style={styles.title}>
              <Puzzle size={20} />
              {"插件管理"}
            </h2>
            <p style={styles.subtitle}>
              {"管理已安装的场景插件和工具扩展"}
            </p>
          </div>
          <div style={styles.headerActions}>
            <Button
              variant="secondary"
              size="sm"
              icon={discovering ? <Spinner size="sm" color="currentColor" /> : <Search size={14} />}
              onClick={handleDiscover}
              disabled={discovering}
            >
              {"扫描插件"}
            </Button>
            <Button
              variant="secondary"
              size="sm"
              icon={<RefreshCw size={14} />}
              onClick={loadPlugins}
            >
              {"刷新"}
            </Button>
          </div>
        </div>

        {/* Error display */}
        {loadError && (
          <div style={styles.errorBanner}>
            <AlertCircle size={18} style={{ flexShrink: 0 }} />
            <div style={styles.errorText}>
              <strong>{"加载失败"}</strong>
              <p style={styles.errorMessage}>{loadError}</p>
            </div>
            <Button
              variant="secondary"
              size="sm"
              onClick={loadPlugins}
              style={{ marginLeft: "auto", flexShrink: 0 }}
            >
              {"重试"}
            </Button>
          </div>
        )}

        <div
          style={{ ...styles.uploadZone, ...(dragging ? styles.uploadZoneDragging : {}) }}
          onDragOver={(event) => { event.preventDefault(); setDragging(true); }}
          onDragLeave={(event) => {
            if (!event.currentTarget.contains(event.relatedTarget as Node)) { setDragging(false); }
          }}
          onDrop={handleDrop}
          onClick={() => { if (!uploading) { fileInputRef.current?.click(); } }}
          onKeyDown={(event) => {
            if (event.key === 'Enter' || event.key === ' ') {
              event.preventDefault();
              fileInputRef.current?.click();
            }
          }}
          role="button"
          tabIndex={0}
          aria-label="拖拽插件 ZIP 到这里，或点击选择文件"
        >
          <input
            ref={fileInputRef}
            type="file"
            accept=".zip,application/zip"
            aria-label="选择插件 ZIP"
            style={styles.fileInput}
            onChange={(event) => setSelectedFile(event.target.files?.[0] ?? null)}
          />
          <Upload size={24} />
          <strong>{selectedFile ? selectedFile.name : '拖拽插件 ZIP 到这里，或点击选择文件'}</strong>
          <span style={styles.uploadHint}>
            支持插件包根目录或唯一顶层目录含 plugin.json，ZIP 不超过 32MB；仅安装来自可信来源的插件
          </span>
          <Button
            size="sm"
            icon={uploading ? <Spinner size="sm" color="currentColor" /> : <Upload size={14} />}
            disabled={!selectedFile || uploading}
            onClick={(event) => { event.stopPropagation(); void handleUpload(); }}
          >
            {uploading ? '上传安装中…' : '上传并安装'}
          </Button>
        </div>

        {/* Empty state */}
        {!loadError && plugins.length === 0 ? (
          <EmptyState
            icon={<Package size={24} />}
            title={"暂无已安装的插件"}
            description={
              "拖拽 ZIP 上传插件，或将插件放入共享插件目录后扫描"
            }
            actionLabel={discovering ? "扫描中…" : "扫描插件目录"}
            onAction={handleDiscover}
          />
        ) : (
          <div style={styles.pluginList}>
            {plugins.map((plugin) => (
              <PluginCard
                key={plugin.id}
                plugin={plugin}
                toggling={togglingId === plugin.id}
                deleting={deletingId === plugin.id}
                onToggle={() => handleToggle(plugin)}
                onDelete={() => handleDelete(plugin.id)}
                onConfigure={() => handleConfigure(plugin)}
                configOpen={configuringId === plugin.id}
                configDraft={configDraft}
                onConfigChange={setConfigDraft}
                onSaveConfig={() => handleSaveConfig(plugin)}
                onCancelConfig={() => setConfiguringId(null)}
                savingConfig={savingConfig}
              />
            ))}
          </div>
        )}
      </div>
    </div>
  );
}

// =============================================================================
// PluginCard - individual plugin row
// =============================================================================

function PluginCard({
  plugin,
  toggling,
  deleting,
  onToggle,
  onDelete,
  onConfigure,
  configOpen,
  configDraft,
  onConfigChange,
  onSaveConfig,
  onCancelConfig,
  savingConfig,
}: {
  plugin: PluginInfo;
  toggling: boolean;
  deleting: boolean;
  onToggle: () => void;
  onDelete: () => void;
  onConfigure: () => void;
  configOpen: boolean;
  configDraft: string;
  onConfigChange: (value: string) => void;
  onSaveConfig: () => void;
  onCancelConfig: () => void;
  savingConfig: boolean;
}) {
  const desired = desiredEnabled(plugin);
  const status = runtimeStatus(plugin);
  const runtimeView = runtimeStatusView[status];
  const actualToolNames = javaToolNames(plugin);
  const observedAt = plugin.updatedAt ?? plugin.runtimeObservedAt;
  return (
    <div style={styles.card}>
      <div style={styles.cardBody}>
        {/* Left side: plugin info */}
        <div style={styles.cardInfo}>
          {/* Name + badges row */}
          <div style={styles.cardTitleRow}>
            <span style={styles.cardName}>{plugin.name}</span>
            <Badge variant="default" size="sm">
              {"v" + plugin.version}
            </Badge>
            {desired ? (
              <Badge variant="success" size="sm">
                {"配置期望：启用"}
              </Badge>
            ) : (
              <Badge variant="default" size="sm">
                {"配置期望：禁用"}
              </Badge>
            )}
            <Badge variant={runtimeView.variant} size="sm">
              {`Java 运行：${runtimeView.label}`}
            </Badge>
            {plugin.error && (
              <Badge variant="error" size="sm">
                {"配置错误"}
              </Badge>
            )}
          </div>

          {/* Description */}
          <p style={styles.cardDescription}>{plugin.description}</p>

          {/* Meta row */}
          <div style={styles.cardMeta}>
            {plugin.author && (
              <span style={styles.metaItem}>
                {"作者: " + plugin.author}
              </span>
            )}
            {(plugin.toolNames?.length ?? 0) > 0 && (
              <span style={styles.metaItem}>
                <Wrench size={10} style={{ marginRight: 4 }} />
                {actualToolNames ? `Java 工具 ${actualToolNames.length} 个` : `声明工具 ${plugin.toolNames.length} 个`}
              </span>
            )}
            {(plugin.agentTypes?.length ?? 0) > 0 && (
              <span style={styles.metaItem}>
                <Bot size={10} style={{ marginRight: 4 }} />
                {plugin.agentTypes.length + " Agent"}
              </span>
            )}
          </div>

          <div style={styles.runtimeDetails}>
            <span>
              {actualToolNames
                ? `Java 实际工具：${actualToolNames.length > 0 ? actualToolNames.join("、") : "无"}`
                : "Java 实际工具：不可确认"}
            </span>
            <span>{runtimeDetail(plugin, status)}</span>
            {hasDirectJavaState(plugin) && plugin.loaded !== undefined && (
              <span>{`Java 插件包：${plugin.loaded ? "已加载" : "未加载"}`}</span>
            )}
            {plugin.generation !== undefined && (
              <span>{`Java 运行代次：${plugin.generation}`}</span>
            )}
            {observedAt && (
              <span>{`状态更新时间：${formatObservedAt(observedAt)}`}</span>
            )}
          </div>
        </div>

        {/* Right side: actions */}
        <div style={styles.cardActions}>
          {toggling ? (
            <Spinner size="sm" />
          ) : (
            <ToggleSwitch
              checked={desired}
              onChange={onToggle}
              size="sm"
              aria-label={
                desired
                  ? "禁用 " + plugin.name
                  : "启用 " + plugin.name
              }
            />
          )}
          <Button
            variant="ghost"
            size="sm"
            icon={<Settings2 size={14} />}
            onClick={onConfigure}
          >
            {"配置"}
          </Button>
          <Button
            variant="ghost"
            size="sm"
            icon={
              deleting ? <Spinner size="sm" color="currentColor" /> : <Trash2 size={14} />
            }
            onClick={onDelete}
            disabled={deleting}
            style={
              deleting
                ? undefined
                : {
                    color: "var(--text-tertiary)",
                  }
            }
          >
            {"删除"}
          </Button>
        </div>
      </div>

      {/* Error detail */}
      {plugin.error && (
        <div style={styles.cardError}>
          <AlertCircle size={12} />
          <span>{plugin.error}</span>
        </div>
      )}

      {plugin.runtimeError && (
        <div style={styles.cardError}>
          <AlertCircle size={12} />
          <span>{plugin.runtimeError}</span>
        </div>
      )}

      {configOpen && (
        <div style={styles.configEditor}>
          <label style={styles.configLabel} htmlFor={`plugin-config-${plugin.id}`}>
            {"插件配置（JSON 对象）"}
          </label>
          <textarea
            id={`plugin-config-${plugin.id}`}
            aria-label={`配置 ${plugin.name}`}
            value={configDraft}
            onChange={(event) => onConfigChange(event.target.value)}
            rows={8}
            spellCheck={false}
            style={styles.configTextarea}
          />
          <div style={styles.configActions}>
            <Button
              size="sm"
              icon={savingConfig ? <Spinner size="sm" color="currentColor" /> : undefined}
              onClick={onSaveConfig}
              disabled={savingConfig}
            >
              {"保存配置"}
            </Button>
            <Button variant="secondary" size="sm" onClick={onCancelConfig} disabled={savingConfig}>
              {"取消"}
            </Button>
          </div>
        </div>
      )}
    </div>
  );
}

// =============================================================================
// Styles
// =============================================================================

const styles: Record<string, React.CSSProperties> = {
  page: {
    height: "100%",
    overflowY: "auto",
    padding: "var(--space-6)",
  },
  content: {
    maxWidth: "48rem",
    margin: "0 auto",
    display: "flex",
    flexDirection: "column",
    gap: "var(--space-6)",
  },
  centerContainer: {
    height: "100%",
    display: "flex",
    alignItems: "center",
    justifyContent: "center",
  },
  header: {
    display: "flex",
    alignItems: "flex-start",
    justifyContent: "space-between",
  },
  headerActions: {
    display: "flex",
    alignItems: "center",
    gap: "var(--space-2)",
  },
  title: {
    fontSize: "var(--text-base)",
    fontWeight: "var(--font-semibold)" as unknown as number,
    color: "var(--text-primary)",
    display: "flex",
    alignItems: "center",
    gap: "var(--space-2)",
    margin: 0,
  },
  subtitle: {
    fontSize: "var(--text-sm)",
    color: "var(--text-secondary)",
    marginTop: "var(--space-1)",
    margin: 0,
    paddingTop: "var(--space-1)",
  },
  errorBanner: {
    display: "flex",
    alignItems: "center",
    gap: "var(--space-3)",
    padding: "var(--space-3) var(--space-4)",
    background: "var(--error-light)",
    border: "1px solid var(--error)",
    borderRadius: "var(--radius-lg)",
    color: "var(--error-dark)",
    marginBottom: "var(--space-4)",
  },
  errorText: {
    display: "flex",
    flexDirection: "column",
    gap: "2px",
    minWidth: 0,
  },
  errorMessage: {
    fontSize: "var(--text-xs)",
    margin: 0,
    opacity: 0.85,
    wordBreak: "break-word" as const,
  },
  uploadZone: {
    display: 'flex',
    flexDirection: 'column',
    alignItems: 'center',
    gap: 'var(--space-2)',
    padding: 'var(--space-5)',
    border: '1px dashed var(--border-primary)',
    borderRadius: 'var(--radius-lg)',
    background: 'var(--bg-secondary)',
    color: 'var(--text-secondary)',
    cursor: 'pointer',
  },
  uploadZoneDragging: {
    borderColor: 'var(--interactive)',
    background: 'var(--interactive-light)',
  },
  uploadHint: {
    fontSize: 'var(--text-xs)',
    color: 'var(--text-tertiary)',
    textAlign: 'center',
  },
  fileInput: {
    display: 'none',
  },
  pluginList: {
    display: "flex",
    flexDirection: "column",
    gap: "var(--space-3)",
  },
  card: {
    padding: "var(--space-4) var(--space-5)",
    background: "var(--bg-secondary)",
    border: "1px solid var(--border-primary)",
    borderRadius: "var(--radius-lg)",
    boxShadow: "var(--shadow-sm)",
  },
  cardBody: {
    display: "flex",
    alignItems: "flex-start",
    justifyContent: "space-between",
  },
  cardInfo: {
    flex: 1,
    minWidth: 0,
  },
  cardTitleRow: {
    display: "flex",
    alignItems: "center",
    gap: "var(--space-2)",
    flexWrap: "wrap" as const,
  },
  cardName: {
    fontSize: "var(--text-sm)",
    fontWeight: "var(--font-medium)" as unknown as number,
    color: "var(--text-primary)",
  },
  cardDescription: {
    fontSize: "var(--text-xs)",
    color: "var(--text-secondary)",
    marginTop: "var(--space-1)",
    marginBottom: 0,
    lineHeight: "var(--leading-relaxed)" as unknown as number,
  },
  cardMeta: {
    display: "flex",
    alignItems: "center",
    gap: "var(--space-3)",
    marginTop: "var(--space-2)",
    fontSize: "var(--text-xs)",
    color: "var(--text-tertiary)",
  },
  metaItem: {
    display: "inline-flex",
    alignItems: "center",
  },
  runtimeDetails: {
    display: "flex",
    flexDirection: "column",
    gap: "2px",
    marginTop: "var(--space-1)",
    fontSize: "var(--text-xs)",
    lineHeight: "var(--leading-relaxed)" as unknown as number,
    color: "var(--text-secondary)",
    overflowWrap: "anywhere",
  },
  cardActions: {
    display: "flex",
    alignItems: "center",
    gap: "var(--space-3)",
    flexShrink: 0,
    marginLeft: "var(--space-4)",
  },
  cardError: {
    display: "flex",
    alignItems: "center",
    gap: "var(--space-1)",
    marginTop: "var(--space-2)",
    padding: "var(--space-2) var(--space-3)",
    fontSize: "var(--text-xs)",
    color: "var(--error)",
    background: "var(--error-light)",
    borderRadius: "var(--radius-sm)",
  },
  configEditor: {
    marginTop: "var(--space-3)",
    paddingTop: "var(--space-3)",
    borderTop: "1px solid var(--border-primary)",
    display: "flex",
    flexDirection: "column",
    gap: "var(--space-2)",
  },
  configLabel: {
    fontSize: "var(--text-xs)",
    fontWeight: "var(--font-medium)" as unknown as number,
    color: "var(--text-secondary)",
  },
  configTextarea: {
    width: "100%",
    minHeight: "8rem",
    padding: "var(--space-2) var(--space-3)",
    fontFamily: "var(--font-mono)",
    fontSize: "var(--text-xs)",
    lineHeight: 1.5,
    color: "var(--text-primary)",
    background: "var(--surface-primary)",
    border: "1px solid var(--border-primary)",
    borderRadius: "var(--radius-sm)",
    resize: "vertical" as const,
  },
  configActions: {
    display: "flex",
    gap: "var(--space-2)",
  },
};
