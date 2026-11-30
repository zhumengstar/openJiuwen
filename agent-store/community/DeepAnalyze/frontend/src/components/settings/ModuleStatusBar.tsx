// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 编码规范：为单语句分支补充花括号；编码规范：为单语句循环补充大括号；下架 Docling 状态入口

// =============================================================================
// DeepAnalyze - ModuleStatusBar
// 3-pill status bar showing real-time health of embedding/ASR/MinerU
// Auto-refreshes every 5s. Clicking a pill navigates to the corresponding
// sub-tab in ModelsPanel via a CustomEvent (decoupling — no prop drilling).
// =============================================================================

import { useEffect, useState } from "react";
import { api, type ModuleState } from "../../api/client";
import "./ModuleStatusBar.css";

const MODULE_TO_TAB: Record<string, string> = {
  embedding: "embedding",
  asr: "audio_transcribe",
  mineru: "mineru",
};

const MODULE_LABELS: Record<string, string> = {
  embedding: "嵌入",
  asr: "ASR",
  mineru: "MinerU",
};

const ORDER = ["embedding", "asr", "mineru"] as const;

const STATUS_LABELS: Record<ModuleState["status"], string> = {
  not_installed: "未安装",
  installing: "安装中",
  installed: "已就绪",
  running: "运行中",
  error: "错误",
  disabled: "已禁用",
};

export function ModuleStatusBar() {
  const [states, setStates] = useState<Record<string, ModuleState>>({});

  const refresh = async () => {
    try {
      const { modules } = await api.listModules();
      const map: Record<string, ModuleState> = {};
      for (const m of modules) {
map[m.moduleId] = m;
      }
      setStates(map);
    } catch {
      // Silently fail — status bar is informational only
    }
  };

  useEffect(() => {
    refresh();
    const id = window.setInterval(refresh, 5000); // refresh every 5s
    return () => window.clearInterval(id);
  }, []);

  const handleClick = (moduleId: string) => {
    const tabId = MODULE_TO_TAB[moduleId];
    if (!tabId) { return; }
    // Decoupled navigation: ModelsPanel listens and switches its own tab state
    window.dispatchEvent(new CustomEvent("models-tab-navigate", { detail: tabId }));
  };

  return (
    <div className="module-status-bar">
      {ORDER.map((id) => {
        const state = states[id];
        const status: string = state?.mode === "disabled"
          ? "disabled"
          : state?.status ?? "not_installed";
        const statusLabel = STATUS_LABELS[status as ModuleState["status"]] ?? status;
        return (
          <button
            key={id}
            className={`module-pill module-pill--${status}`}
            onClick={() => handleClick(id)}
            title={state?.lastError ?? `${MODULE_LABELS[id]}: ${status}`}
          >
            <span className={`module-pill__dot module-pill__dot--${status}`} />
            <span className="module-pill__label">{MODULE_LABELS[id]}</span>
            <span className="module-pill__status">{statusLabel}</span>
          </button>
        );
      })}
    </div>
  );
}
