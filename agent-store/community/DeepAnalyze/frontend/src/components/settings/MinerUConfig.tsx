// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 编码规范：为单语句分支补充花括号

import { useEffect, useState, useCallback } from "react";
import {
  AlertCircle,
  CheckCircle2,
  Loader2,
  XCircle,
  Save,
  RefreshCw,
} from "lucide-react";
import { ModuleCard } from "./ModuleCard";
import { api } from "../../api/client";
import type { MinerUConfig as MinerUConfigShape } from "../../types/index.js";

const DEFAULT_CONFIG: MinerUConfigShape = {
  mode: "disabled",
  apiUrl: "http://mineru:8001",
  defaultBackend: "hybrid-auto-engine",
  defaultLang: "ch",
  formulaEnable: true,
  tableEnable: true,
  imageAnalysis: true,
  timeout: 300,
  enabled: false,
};

const BACKEND_OPTIONS: Array<{
  value: MinerUConfigShape["defaultBackend"];
  label: string;
  hint: string;
}> = [
  {
    value: "hybrid-auto-engine",
    label: "Hybrid (推荐)",
    hint: "VLM 布局 + OCR 文字，兼顾精度和可靠性",
  },
  {
    value: "pipeline",
    label: "Pipeline",
    hint: "纯 OCR 管线，无幻觉，适合印章、轻量场景",
  },
  {
    value: "vlm-auto-engine",
    label: "VLM",
    hint: "纯视觉模型，适合复杂排版，可能有幻觉",
  },
];

const LANG_OPTIONS: Array<{ value: string; label: string }> = [
  { value: "ch", label: "中文" },
  { value: "en", label: "English" },
  { value: "japan", label: "日本語" },
  { value: "korean", label: "한국어" },
];

/**
 * MinerU configuration — ModuleCard (local Docker / remote endpoint) + 解析选项.
 *
 * 双轨制:
 * - 部署生命周期 (install/start/stop/mode) 走 ModuleCard → /api/modules/mineru/*
 * - 功能配置 (backend/lang/formula/...) 走本组件 → /api/settings/mineru-config
 */
export function MinerUConfig() {
  const [moduleConfigVersion, setModuleConfigVersion] = useState(0);
  const [moduleMode, setModuleMode] = useState<'local' | 'remote' | 'disabled' | null>(null);

  return (
    <div className="mineru-config">
      <ModuleCard
        moduleId="mineru"
        onConfigChange={(mode) => {
          setModuleMode(mode);
          setModuleConfigVersion((version) => version + 1);
        }}
      />
      <MinerUAdvancedOptions moduleConfigVersion={moduleConfigVersion} moduleMode={moduleMode} />
    </div>
  );
}

function MinerUAdvancedOptions({ moduleConfigVersion, moduleMode }: {
  moduleConfigVersion: number;
  moduleMode: 'local' | 'remote' | 'disabled' | null;
}) {
  const [config, setConfig] = useState<MinerUConfigShape | null>(null);
  const [status, setStatus] = useState<{
    connected: boolean;
    enabled?: boolean;
    version?: string;
  } | null>(null);
  const [loading, setLoading] = useState(true);
  const [saving, setSaving] = useState(false);
  const [checking, setChecking] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const effectiveMode = moduleMode ?? config?.mode;

  const loadConfig = useCallback(async (showLoading = false) => {
    if (showLoading) {
      setLoading(true);
    }
    setError(null);
    try {
      const cfg = await api.getMinerUConfig();
      setConfig({ ...DEFAULT_CONFIG, ...(cfg as Partial<MinerUConfigShape>) });
    } catch (err: unknown) {
      setError(err instanceof Error ? err.message : String(err));
    } finally {
      setLoading(false);
    }
  }, []);

  const checkStatus = useCallback(async () => {
    setChecking(true);
    try {
      const r = await api.checkMinerUStatus();
      setStatus({ connected: r.connected, enabled: r.enabled, version: r.version });
    } catch {
      setStatus({ connected: false });
    } finally {
      setChecking(false);
    }
  }, [config?.enabled]);

  useEffect(() => {
    void loadConfig(true);
  }, [loadConfig, moduleConfigVersion]);

  useEffect(() => {
    if (!config) { return; }
    if (effectiveMode === "disabled") {
      setStatus({ connected: false, enabled: false });
      return;
    }
    void checkStatus();
  }, [config?.apiUrl, effectiveMode, checkStatus]);

  const updateField = async <K extends keyof MinerUConfigShape>(
    field: K,
    value: MinerUConfigShape[K],
  ) => {
    if (!config) { return; }
    const updated = { ...config, [field]: value };
    setConfig(updated);
  };

  const save = async () => {
    if (!config) { return; }
    setSaving(true);
    setError(null);
    try {
      const response = await api.saveMinerUConfig({
        defaultBackend: config.defaultBackend,
        defaultLang: config.defaultLang,
        formulaEnable: config.formulaEnable,
        tableEnable: config.tableEnable,
        imageAnalysis: config.imageAnalysis,
        timeout: config.timeout,
      });
      setConfig({ ...DEFAULT_CONFIG, ...response.config });
      await checkStatus();
    } catch (err: unknown) {
      setError(err instanceof Error ? err.message : String(err));
    } finally {
      setSaving(false);
    }
  };

  if (loading) {
    return (
      <div className="mineru-advanced" style={{ marginTop: 12 }}>
        <div className="module-card__progress">
          <Loader2 size={14} className="spin" /> 加载 MinerU 配置…
        </div>
      </div>
    );
  }

  if (!config) {
    return (
      <div className="mineru-advanced" style={{ marginTop: 12 }}>
        <div className="module-card__error-row">
          <AlertCircle size={14} /> 无法加载配置: {error}
        </div>
      </div>
    );
  }

  return (
    <div
      className="mineru-advanced module-card"
      style={{ marginTop: 12 }}
    >
      <div className="module-card__header">
        <h3 className="module-card__title">MinerU 解析选项</h3>
        <span
          className={`module-card__badge module-card__badge--${
            effectiveMode === "disabled" ? "gray" : checking ? "yellow" : status?.connected ? "green" : "red"
          }`}
        >
          {effectiveMode === "disabled" ? (
            <>
              <XCircle size={12} /> 已禁用
            </>
          ) : checking ? (
            <>
              <Loader2 size={12} className="spin" /> 检测中
            </>
          ) : status?.connected ? (
            <>
              <CheckCircle2 size={12} /> 已连接
              {!config.enabled && "（未启用）"}
              {status.version && ` (v${status.version})`}
            </>
          ) : (
            <>
              <XCircle size={12} /> 未连接
            </>
          )}
        </span>
      </div>

      {error && (
        <div className="module-card__error">
          <AlertCircle size={14} /> {error}
        </div>
      )}

      <div className="module-card__field">
        <span>默认后端</span>
        <div className="mineru-backend-group">
          {BACKEND_OPTIONS.map((opt) => (
            <button
              key={opt.value}
              type="button"
              className={`mineru-backend-btn ${
                config.defaultBackend === opt.value ? "active" : ""
              }`}
              onClick={() => updateField("defaultBackend", opt.value)}
            >
              <strong>{opt.label}</strong>
              <small>{opt.hint}</small>
            </button>
          ))}
        </div>
      </div>

      <label className="module-card__field">
        <span>语言</span>
        <select
          value={config.defaultLang}
          onChange={(e) => updateField("defaultLang", e.target.value)}
        >
          {LANG_OPTIONS.map((o) => (
            <option key={o.value} value={o.value}>
              {o.label}
            </option>
          ))}
        </select>
      </label>

      <div className="module-card__field mineru-toggles">
        <label>
          <input
            type="checkbox"
            checked={config.formulaEnable}
            onChange={(e) => updateField("formulaEnable", e.target.checked)}
          />
          公式识别
        </label>
        <label>
          <input
            type="checkbox"
            checked={config.tableEnable}
            onChange={(e) => updateField("tableEnable", e.target.checked)}
          />
          表格识别
        </label>
        <label>
          <input
            type="checkbox"
            checked={config.imageAnalysis}
            onChange={(e) => updateField("imageAnalysis", e.target.checked)}
          />
          图片分析
        </label>
      </div>

      <label className="module-card__field">
        <span>请求超时（秒）</span>
        <input
          type="number"
          min={30}
          max={1800}
          value={config.timeout}
          onChange={(e) =>
            updateField("timeout", Math.max(30, Math.min(1800, Number(e.target.value) || 300)))
          }
        />
      </label>

      <div className="module-card__actions">
        <button
          type="button"
          className="btn btn-primary"
          onClick={save}
          disabled={saving}
        >
          <Save size={14} /> {saving ? "保存中…" : "保存配置"}
        </button>
        <button
          type="button"
          className="btn btn-secondary"
          onClick={() => {
            void checkStatus();
          }}
          disabled={checking}
        >
          <RefreshCw size={14} /> 重新检测
        </button>
      </div>
    </div>
  );
}
