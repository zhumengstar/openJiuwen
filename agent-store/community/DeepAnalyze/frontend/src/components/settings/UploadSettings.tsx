// Copyright 2025-2026 钟河东 <zhonghedong@qq.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { useState } from "react";
import { AlertTriangle, FileUp, RotateCcw, Save } from "lucide-react";
import { useToast } from "../../hooks/useToast";
import {
  DEFAULT_UPLOAD_LIMIT_MB,
  MAX_UPLOAD_LIMIT_MB,
  MIN_UPLOAD_LIMIT_MB,
  getUploadLimitMB,
  isValidUploadLimitMB,
  setUploadLimitMB,
} from "../../utils/upload-limit";

export function UploadSettings() {
  const { success } = useToast();
  const [draft, setDraft] = useState(() => String(getUploadLimitMB()));
  const [error, setError] = useState<string | null>(null);

  const handleSave = () => {
    const value = Number(draft);
    if (!draft.trim() || !isValidUploadLimitMB(value)) {
      setError(`请输入 ${MIN_UPLOAD_LIMIT_MB}–${MAX_UPLOAD_LIMIT_MB}MB 之间的整数`);
      return;
    }
    setUploadLimitMB(value);
    setDraft(String(value));
    setError(null);
    success(`当前浏览器的单文件上传上限已设置为 ${value}MB`);
  };

  const handleReset = () => {
    setUploadLimitMB(DEFAULT_UPLOAD_LIMIT_MB);
    setDraft(String(DEFAULT_UPLOAD_LIMIT_MB));
    setError(null);
    success(`已恢复默认上传上限 ${DEFAULT_UPLOAD_LIMIT_MB}MB`);
  };

  return (
    <section
      aria-labelledby="upload-settings-title"
      style={{
        padding: "var(--space-4)",
        background: "var(--bg-secondary)",
        border: "1px solid var(--border-primary)",
        borderRadius: "var(--radius-xl)",
      }}
    >
      <div style={{ display: "flex", alignItems: "center", gap: "var(--space-2)", marginBottom: "var(--space-2)" }}>
        <FileUp size={16} style={{ color: "var(--interactive)" }} />
        <h3 id="upload-settings-title" style={{ fontSize: "var(--text-sm)", fontWeight: "var(--font-semibold)", color: "var(--text-primary)", margin: 0 }}>
          文档上传限制
        </h3>
      </div>
      <p style={{ fontSize: "var(--text-xs)", color: "var(--text-secondary)", marginTop: 0, marginBottom: "var(--space-3)", lineHeight: 1.6 }}>
        当前浏览器的知识库单文件上传上限，保存后立即生效，不影响会话附件和语音转写。
      </p>

      <div style={{ display: "flex", alignItems: "flex-start", gap: "var(--space-2)", flexWrap: "wrap" }}>
        <div style={{ minWidth: 180, flex: 1 }}>
          <label htmlFor="upload-limit-mb" style={{ display: "block", fontSize: "var(--text-sm)", fontWeight: "var(--font-medium)", color: "var(--text-secondary)", marginBottom: "var(--space-1)" }}>
            单文件上传上限（MB）
          </label>
          <input
            id="upload-limit-mb"
            type="number"
            min={MIN_UPLOAD_LIMIT_MB}
            max={MAX_UPLOAD_LIMIT_MB}
            step={1}
            value={draft}
            onChange={(event) => {
              setDraft(event.target.value);
              setError(null);
            }}
            aria-describedby="upload-limit-help upload-limit-warning"
            aria-invalid={error !== null}
            style={{
              width: "100%",
              padding: "var(--space-2) var(--space-3)",
              border: `1px solid ${error ? "var(--error)" : "var(--border-primary)"}`,
              borderRadius: "var(--radius-lg)",
              fontSize: "var(--text-sm)",
              background: "var(--bg-primary)",
              color: "var(--text-primary)",
              boxSizing: "border-box",
            }}
          />
        </div>
        <button
          type="button"
          onClick={handleSave}
          style={{
            display: "inline-flex", alignItems: "center", gap: "var(--space-1)",
            marginTop: 24, padding: "var(--space-2) var(--space-4)",
            background: "var(--interactive)", color: "#fff", border: "none",
            borderRadius: "var(--radius-lg)", cursor: "pointer", fontSize: "var(--text-sm)",
          }}
        >
          <Save size={14} /> 保存上传限制
        </button>
        <button
          type="button"
          onClick={handleReset}
          style={{
            display: "inline-flex", alignItems: "center", gap: "var(--space-1)",
            marginTop: 24, padding: "var(--space-2) var(--space-3)",
            background: "var(--bg-primary)", color: "var(--text-secondary)",
            border: "1px solid var(--border-primary)", borderRadius: "var(--radius-lg)",
            cursor: "pointer", fontSize: "var(--text-sm)",
          }}
        >
          <RotateCcw size={14} /> 恢复默认 {DEFAULT_UPLOAD_LIMIT_MB}MB
        </button>
      </div>

      <p id="upload-limit-help" style={{ fontSize: "var(--text-xs)", color: "var(--text-tertiary)", marginBottom: 0 }}>
        可设置 {MIN_UPLOAD_LIMIT_MB}–{MAX_UPLOAD_LIMIT_MB}MB 的整数。此配置仅控制页面校验，不会放开服务端硬限制。
      </p>
      {error && <p role="alert" style={{ fontSize: "var(--text-xs)", color: "var(--error)", marginBottom: 0 }}>{error}</p>}

      <div
        id="upload-limit-warning"
        role="note"
        style={{
          display: "flex", alignItems: "flex-start", gap: "var(--space-2)",
          marginTop: "var(--space-3)", padding: "var(--space-3)",
          background: "var(--warning-light)", color: "var(--warning)",
          border: "1px solid var(--warning)", borderRadius: "var(--radius-lg)",
          fontSize: "var(--text-xs)", lineHeight: 1.6,
        }}
      >
        <AlertTriangle size={15} style={{ flexShrink: 0, marginTop: 2 }} />
        <span>
          超过默认 {DEFAULT_UPLOAD_LIMIT_MB}MB 后，上传耗时、失败重试和浏览器/服务端内存占用会上升，大文件解析也更容易超时。超过约 500MB 时还需同步检查 Nginx；实际上限以页面、网关、服务端及配额中的最小值为准。
        </span>
      </div>
    </section>
  );
}
