// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { useState, useEffect } from "react";
import { Button } from "./ui/Button.js";
import { api } from "../api/client.js";
import { useUIStore } from "../store/ui.js";
import type {
  ConfigTemplate,
  ConfigTemplateHistoryEntry,
} from "../api/client.js";

/* -------------------------------------------------------------------------- */
/*  Config Template Wizard — 分类模板引导                                       */
/* -------------------------------------------------------------------------- */

interface CategoryGuide {
  key: string;
  label: string;
  description: string;
  /** JSON snippet to merge into template (top-level key) */
  snippet: Record<string, unknown>;
  /** Documentation for each field */
  fields: Array<{ name: string; type: string; required: boolean; desc: string }>;
}

const CATEGORY_GUIDES: CategoryGuide[] = [
  {
    key: "providers",
    label: "Providers / 默认模型",
    description:
      "推送给 Worker 的模型提供商列表和默认模型角色映射（main/summarizer/embedding 等）",
    snippet: {
      providers: {
        providers: [
          {
            id: "zhipu-glm",
            name: "智谱 GLM",
            type: "openai-compatible",
            endpoint: "https://open.bigmodel.cn/api/paas/v4",
            apiKey: "<worker-side-placeholder>",
            model: "glm-4.6",
            enabled: true,
            supportsToolUse: true,
          },
        ],
        defaults: {
          main: "zhipu-glm",
          summarizer: "zhipu-glm",
          embedding: "__custom_embedding__",
        },
      },
    },
    fields: [
      {
        name: "providers",
        type: "ProviderConfig[]",
        required: true,
        desc: "可用 Provider 列表，每个含 id/endpoint/apiKey/model/enabled",
      },
      {
        name: "defaults.main",
        type: "string",
        required: true,
        desc: "默认主模型 Provider id",
      },
      {
        name: "defaults.embedding",
        type: "string",
        required: false,
        desc: "默认嵌入模型 Provider id（如 __custom_embedding__ 或某个 provider id）",
      },
    ],
  },
  {
    key: "mineruConfig",
    label: "MinerU 解析配置",
    description:
      "推送给 Worker 的 MinerU 文档解析参数（后端选择、语言、公式/表格/图片识别开关）",
    snippet: {
      mineruConfig: {
        apiUrl: "http://127.0.0.1:8001",
        defaultBackend: "hybrid-auto-engine",
        defaultLang: "ch",
        formulaEnable: true,
        tableEnable: true,
        imageAnalysis: true,
        timeout: 300,
        enabled: true,
      },
    },
    fields: [
      {
        name: "defaultBackend",
        type: '"hybrid-auto-engine" | "pipeline" | "vlm-auto-engine"',
        required: true,
        desc: "解析后端：Hybrid(VLM+OCR) / Pipeline(纯OCR) / VLM(纯视觉)",
      },
      {
        name: "defaultLang",
        type: '"ch" | "en" | "japan" | "korean"',
        required: false,
        desc: "文档语言",
      },
      {
        name: "formulaEnable/tableEnable/imageAnalysis",
        type: "boolean",
        required: false,
        desc: "公式/表格/图片识别开关",
      },
      {
        name: "timeout",
        type: "number (30-1800)",
        required: false,
        desc: "请求超时秒数",
      },
    ],
  },
  {
    key: "doclingConfig",
    label: "Docling 解析配置",
    description:
      "推送给 Worker 的 Docling 解析参数（布局模型、OCR 引擎、表格模式、VLM）",
    snippet: {
      doclingConfig: {
        layout_model: "docling-project/docling-layout-egret-xlarge",
        ocr_engine: "rapidocr",
        ocr_backend: "torch",
        table_mode: "accurate",
        use_vlm: false,
        vlm_model: "",
        vlm_mode: "inline",
        parallelism: 5,
      },
    },
    fields: [
      {
        name: "layout_model",
        type: "string",
        required: true,
        desc: "布局检测模型 id",
      },
      {
        name: "ocr_engine",
        type: '"rapidocr" | "easyocr" | "tesseract"',
        required: false,
        desc: "OCR 引擎",
      },
      {
        name: "ocr_backend",
        type: '"torch" | "onnxruntime"',
        required: false,
        desc: "OCR 推理后端（仅 rapidocr）",
      },
      {
        name: "table_mode",
        type: '"accurate" | "fast"',
        required: false,
        desc: "表格识别精度模式",
      },
      {
        name: "vlm_mode",
        type: '"inline" | "api"',
        required: false,
        desc: "VLM 运行模式：inline 直接加载 / api 通过容器服务调用",
      },
    ],
  },
  {
    key: "moduleStates",
    label: "模块部署状态",
    description:
      "推送给 Worker 的模块部署状态（embedding/asr/docling/mineru 的 local/remote/disabled 模式）",
    snippet: {
      moduleStates: {
        embedding: { status: "installed", mode: "local" },
        asr: { status: "not_installed", mode: "disabled" },
        docling: {
          status: "installed",
          mode: "remote",
          endpoint: "http://127.0.0.1:8700",
        },
        mineru: {
          status: "installed",
          mode: "remote",
          endpoint: "http://127.0.0.1:8001",
        },
      },
    },
    fields: [
      {
        name: "<moduleId>.status",
        type: '"not_installed" | "installed" | "running"',
        required: true,
        desc: "模块安装/运行状态",
      },
      {
        name: "<moduleId>.mode",
        type: '"local" | "remote" | "disabled"',
        required: true,
        desc: "部署模式：本地部署 / 远端 API / 禁用",
      },
      {
        name: "<moduleId>.endpoint",
        type: "string",
        required: false,
        desc: "远端 API URL（仅 mode=remote 时）",
      },
    ],
  },
  {
    key: "fieldLocks",
    label: "字段锁（强制覆盖）",
    description:
      "锁定路径列表：锁定的字段会强制覆盖 Worker 本地值（未锁定的只在本地为空时填充）",
    snippet: {
      fieldLocks: {
        lockedPaths: ["providers.defaults.main", "mineruConfig.defaultBackend"],
      },
    },
    fields: [
      {
        name: "lockedPaths",
        type: "string[]",
        required: true,
        desc: '锁定字段路径列表，例如 "providers.defaults.main" 或 "moduleStates.embedding"',
      },
    ],
  },
];

/* -------------------------------------------------------------------------- */
/*  Quick-start Preset Templates                                               */
/* -------------------------------------------------------------------------- */

interface PresetTemplate {
  label: string;
  description: string;
  config: Record<string, unknown>;
}

const PRESET_TEMPLATES: PresetTemplate[] = [
  {
    label: "GLM 标准配置",
    description: "智谱 GLM-4.6 主模型 + 本地嵌入 + Docling 解析",
    config: {
      providers: {
        providers: [
          {
            id: "zhipu-glm",
            name: "智谱 GLM",
            type: "openai-compatible",
            endpoint: "https://open.bigmodel.cn/api/paas/v4",
            apiKey: "<在此填入 API Key>",
            model: "glm-4.6",
            enabled: true,
            supportsToolUse: true,
          },
        ],
        defaults: {
          main: "zhipu-glm",
          summarizer: "zhipu-glm",
        },
      },
      moduleStates: {
        embedding: { status: "installed", mode: "local" },
        docling: { status: "installed", mode: "local" },
      },
    },
  },
  {
    label: "GLM + 远端 API 模式",
    description: "全部使用远端 API，无需本地部署模型",
    config: {
      providers: {
        providers: [
          {
            id: "zhipu-glm",
            name: "智谱 GLM",
            type: "openai-compatible",
            endpoint: "https://open.bigmodel.cn/api/paas/v4",
            apiKey: "<在此填入 API Key>",
            model: "glm-4.6",
            enabled: true,
            supportsToolUse: true,
          },
        ],
        defaults: {
          main: "zhipu-glm",
          summarizer: "zhipu-glm",
        },
      },
      moduleStates: {
        embedding: { status: "installed", mode: "remote", remoteEndpoint: "https://open.bigmodel.cn/api/paas/v4" },
        docling: { status: "installed", mode: "remote" },
      },
    },
  },
  {
    label: "强制锁定模型配置",
    description: "GLM 标准配置 + 字段锁定（Worker 不可覆盖）",
    config: {
      providers: {
        providers: [
          {
            id: "zhipu-glm",
            name: "智谱 GLM",
            type: "openai-compatible",
            endpoint: "https://open.bigmodel.cn/api/paas/v4",
            apiKey: "<在此填入 API Key>",
            model: "glm-4.6",
            enabled: true,
            supportsToolUse: true,
          },
        ],
        defaults: {
          main: "zhipu-glm",
          summarizer: "zhipu-glm",
        },
      },
      fieldLocks: {
        lockedPaths: [
          "providers.defaults.main",
          "providers.defaults.summarizer",
        ],
      },
    },
  },
];

/* -------------------------------------------------------------------------- */
/*  ConfigTemplateEditor                                                       */
/* -------------------------------------------------------------------------- */
interface ConfigTemplateEditorProps {
  scope: "global" | "org";
  orgId?: string;
}

export function ConfigTemplateEditor({ scope, orgId }: ConfigTemplateEditorProps) {
  const [template, setTemplate] = useState<ConfigTemplate | null>(null);
  const [jsonText, setJsonText] = useState("");
  const [originalText, setOriginalText] = useState(""); // for dirty check
  const [saving, setSaving] = useState(false);
  const [loading, setLoading] = useState(true);
  const [history, setHistory] = useState<ConfigTemplateHistoryEntry[]>([]);
  const [showWizard, setShowWizard] = useState(false);
  const [activeCategory, setActiveCategory] = useState<string>(
    CATEGORY_GUIDES[0].key,
  );
  /** "form" = structured inputs; "json" = raw JSON textarea. Defaults to form. */
  const [editorMode, setEditorMode] = useState<"form" | "json">("form");
  const addToast = useUIStore((s) => s.addToast);

  const load = async () => {
    setLoading(true);
    try {
      const tpl =
        scope === "global"
          ? await api.configTemplates.getGlobal()
          : await api.configTemplates.getOrg(orgId!);
      setTemplate(tpl);
      const text = JSON.stringify(tpl.content ?? {}, null, 2);
      setJsonText(text);
      setOriginalText(text);

      try {
        const hist = await api.configTemplates.getHistory(
          scope === "global"
            ? { scope: "global" }
            : { scope: "org", orgId },
        );
        setHistory(hist.items);
      } catch {
        setHistory([]);
      }
    } catch (e) {
      const msg = e instanceof Error ? e.message : "加载失败";
      addToast("error", `加载模板失败: ${msg}`);
    } finally {
      setLoading(false);
    }
  };

  useEffect(() => {
    void load();
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [scope, orgId]);

  /** Insert a category snippet into the current JSON (deep-merge). */
  const insertSnippet = (guide: CategoryGuide) => {
    let current: Record<string, unknown> = {};
    try {
      current = JSON.parse(jsonText) as Record<string, unknown>;
    } catch {
      addToast("error", "当前 JSON 格式错误，无法插入");
      return;
    }
    // Deep merge: snippet overrides current at top-level keys
    const merged = { ...current, ...guide.snippet };
    const newText = JSON.stringify(merged, null, 2);
    setJsonText(newText);
    addToast("success", `已插入 ${guide.label} 模板`);
  };

  const handleSave = async () => {
    let parsed: unknown;
    try {
      parsed = JSON.parse(jsonText);
    } catch (e) {
      addToast(
        "error",
        `JSON 格式错误: ${e instanceof Error ? e.message : ""}`,
      );
      return;
    }
    setSaving(true);
    try {
      if (scope === "global") {
        await api.configTemplates.putGlobal(parsed);
      } else {
        await api.configTemplates.putOrg(orgId!, parsed);
      }
      addToast("success", "已保存为新版本");
      await load();
    } catch (e) {
      const msg = e instanceof Error ? e.message : "保存失败";
      addToast("error", msg);
    } finally {
      setSaving(false);
    }
  };

  if (loading) {
    return <div style={{ color: "var(--text-secondary)" }}>加载中...</div>;
  }

  let lockedPaths: string[] = [];
  try {
    const parsed = JSON.parse(jsonText);
    if (
      parsed?.fieldLocks?.lockedPaths &&
      Array.isArray(parsed.fieldLocks.lockedPaths)
    ) {
      lockedPaths = parsed.fieldLocks.lockedPaths;
    }
  } catch {
    /* ignore */
  }

  const isDirty = jsonText !== originalText;
  const versionLabel = template?.version ? `v${template.version}` : "未创建";
  const updatedLabel = template?.updated_at
    ? new Date(template.updated_at).toLocaleString("zh-CN")
    : "";

  const activeGuide =
    CATEGORY_GUIDES.find((g) => g.key === activeCategory) ?? CATEGORY_GUIDES[0];

  return (
    <div
      style={{
        display: "flex",
        flexDirection: "column",
        gap: "var(--space-3)",
      }}
    >
      {/* Metadata row */}
      <div
        style={{
          display: "flex",
          gap: "var(--space-4)",
          fontSize: 13,
          color: "var(--text-secondary)",
        }}
      >
        <span>
          版本: <b style={{ color: "var(--text-primary)" }}>{versionLabel}</b>
        </span>
        {updatedLabel && <span>更新于: {updatedLabel}</span>}
      </div>

      {/* Quick-start preset templates */}
      <div
        style={{
          display: "flex",
          gap: "var(--space-2)",
          flexWrap: "wrap",
          alignItems: "center",
        }}
      >
        <span style={{ fontSize: 13, color: "var(--text-tertiary)", flexShrink: 0 }}>
          快速模板:
        </span>
        {PRESET_TEMPLATES.map((preset) => (
          <button
            key={preset.label}
            type="button"
            title={preset.description}
            onClick={() => {
              const text = JSON.stringify(preset.config, null, 2);
              setJsonText(text);
            }}
            style={{
              padding: "4px 10px",
              fontSize: 12,
              border: "1px solid var(--border-primary)",
              borderRadius: "var(--radius-sm)",
              background: "var(--bg-secondary)",
              color: "var(--text-secondary)",
              cursor: "pointer",
              transition: "all 0.15s",
            }}
            onMouseEnter={(e) => {
              e.currentTarget.style.borderColor = "var(--interactive)";
              e.currentTarget.style.color = "var(--interactive)";
            }}
            onMouseLeave={(e) => {
              e.currentTarget.style.borderColor = "var(--border-primary)";
              e.currentTarget.style.color = "var(--text-secondary)";
            }}
          >
            {preset.label}
          </button>
        ))}
      </div>

      {/* Configuration Wizard (collapsible) */}
      <div
        style={{
          border: "1px solid var(--border-primary)",
          borderRadius: "var(--radius-md)",
          background: "var(--bg-secondary)",
        }}
      >
        <button
          type="button"
          onClick={() => setShowWizard(!showWizard)}
          style={{
            width: "100%",
            padding: "var(--space-2) var(--space-3)",
            background: "transparent",
            border: "none",
            color: "var(--text-primary)",
            fontSize: 13,
            fontWeight: 600,
            cursor: "pointer",
            textAlign: "left",
            display: "flex",
            alignItems: "center",
            justifyContent: "space-between",
          }}
        >
          <span>
            {showWizard ? "▼" : "▶"} 配置向导（点击展开分类模板引导）
          </span>
          <span style={{ color: "var(--text-tertiary)", fontWeight: 400 }}>
            {CATEGORY_GUIDES.length} 个分类
          </span>
        </button>

        {showWizard && (
          <div
            style={{
              padding: "var(--space-3)",
              borderTop: "1px solid var(--border-primary)",
            }}
          >
            {/* Category tabs */}
            <div
              style={{
                display: "flex",
                flexWrap: "wrap",
                gap: "var(--space-1)",
                marginBottom: "var(--space-3)",
              }}
            >
              {CATEGORY_GUIDES.map((g) => (
                <button
                  key={g.key}
                  type="button"
                  onClick={() => setActiveCategory(g.key)}
                  style={{
                    padding: "4px 10px",
                    background:
                      activeCategory === g.key
                        ? "var(--interactive)"
                        : "var(--bg-tertiary)",
                    color:
                      activeCategory === g.key
                        ? "white"
                        : "var(--text-secondary)",
                    border: "none",
                    borderRadius: "var(--radius-sm)",
                    fontSize: 12,
                    cursor: "pointer",
                  }}
                >
                  {g.label}
                </button>
              ))}
            </div>

            {/* Active category detail */}
            <div
              style={{
                padding: "var(--space-3)",
                background: "var(--bg-primary)",
                borderRadius: "var(--radius-sm)",
                border: "1px solid var(--border-secondary)",
              }}
            >
              <div style={{ marginBottom: "var(--space-2)" }}>
                <b style={{ fontSize: 13 }}>{activeGuide.label}</b>
                <p
                  style={{
                    margin: "4px 0 0 0",
                    fontSize: 12,
                    color: "var(--text-secondary)",
                  }}
                >
                  {activeGuide.description}
                </p>
              </div>

              {/* Field table */}
              <table
                style={{
                  width: "100%",
                  borderCollapse: "collapse",
                  fontSize: 12,
                  marginBottom: "var(--space-2)",
                }}
              >
                <thead>
                  <tr
                    style={{
                      borderBottom: "1px solid var(--border-secondary)",
                      textAlign: "left",
                    }}
                  >
                    <th style={{ padding: "4px 8px" }}>字段</th>
                    <th style={{ padding: "4px 8px" }}>类型</th>
                    <th style={{ padding: "4px 8px" }}>必填</th>
                    <th style={{ padding: "4px 8px" }}>说明</th>
                  </tr>
                </thead>
                <tbody>
                  {activeGuide.fields.map((f) => (
                    <tr
                      key={f.name}
                      style={{
                        borderBottom: "1px solid var(--border-tertiary)",
                      }}
                    >
                      <td
                        style={{
                          padding: "4px 8px",
                          fontFamily: "var(--font-mono)",
                        }}
                      >
                        {f.name}
                      </td>
                      <td
                        style={{
                          padding: "4px 8px",
                          fontFamily: "var(--font-mono)",
                          color: "var(--text-tertiary)",
                        }}
                      >
                        {f.type}
                      </td>
                      <td style={{ padding: "4px 8px" }}>
                        {f.required ? (
                          <span style={{ color: "var(--error)" }}>是</span>
                        ) : (
                          <span style={{ color: "var(--text-tertiary)" }}>
                            否
                          </span>
                        )}
                      </td>
                      <td
                        style={{
                          padding: "4px 8px",
                          color: "var(--text-secondary)",
                        }}
                      >
                        {f.desc}
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>

              {/* Snippet preview */}
              <details style={{ marginBottom: "var(--space-2)" }}>
                <summary
                  style={{
                    cursor: "pointer",
                    fontSize: 12,
                    color: "var(--text-secondary)",
                  }}
                >
                  JSON 模板示例
                </summary>
                <pre
                  style={{
                    background: "var(--bg-tertiary)",
                    color: "var(--text-primary)",
                    padding: "var(--space-2)",
                    borderRadius: "var(--radius-sm)",
                    fontSize: 11,
                    fontFamily: "var(--font-mono)",
                    overflowX: "auto",
                    margin: 0,
                  }}
                >
                  {JSON.stringify(activeGuide.snippet, null, 2)}
                </pre>
              </details>

              <Button
                variant="secondary"
                size="sm"
                onClick={() => insertSnippet(activeGuide)}
              >
                插入此模板到编辑器
              </Button>
            </div>
          </div>
        )}
      </div>

      {/* Editor mode tabs: 可视化表单 / JSON */}
      <div style={{ display: "flex", gap: "var(--space-1)", borderBottom: "1px solid var(--border-primary)" }}>
        {(["form", "json"] as const).map((mode) => (
          <button
            key={mode}
            type="button"
            onClick={() => setEditorMode(mode)}
            style={{
              padding: "var(--space-2) var(--space-4)",
              fontSize: 13,
              fontWeight: editorMode === mode ? 600 : 400,
              color: editorMode === mode ? "var(--text-primary)" : "var(--text-secondary)",
              background: editorMode === mode ? "var(--bg-secondary)" : "transparent",
              border: "none",
              borderBottom: editorMode === mode ? "2px solid var(--interactive)" : "2px solid transparent",
              cursor: "pointer",
              marginBottom: "-1px",
            }}
          >
            {mode === "form" ? "可视化表单" : "JSON"}
          </button>
        ))}
      </div>

      {/* Form view (default for new users) */}
      {editorMode === "form" && (
        <FormConfigEditor
          jsonText={jsonText}
          onChange={setJsonText}
          onError={(msg) => addToast("error", msg)}
        />
      )}

      {/* JSON editor */}
      {editorMode === "json" && (
        <textarea
          value={jsonText}
          onChange={(e) => setJsonText(e.target.value)}
          style={{
            width: "100%",
            minHeight: 400,
            padding: "var(--space-3)",
            background: "var(--bg-secondary)",
            color: "var(--text-primary)",
            border: "1px solid var(--border-primary)",
            borderRadius: "var(--radius-md)",
            fontFamily: "var(--font-mono)",
            fontSize: 13,
            lineHeight: 1.5,
            resize: "vertical",
            outline: "none",
          }}
          spellCheck={false}
        />
      )}

      {/* Locked paths visualization */}
      {lockedPaths.length > 0 && (
        <div
          style={{
            padding: "var(--space-2) var(--space-3)",
            background: "var(--warning-light)",
            borderLeft: "3px solid var(--warning)",
            borderRadius: "var(--radius-sm)",
            fontSize: 13,
          }}
        >
          <b>锁定字段（强制覆盖 DA 本地值）：</b>
          <div
            style={{
              display: "flex",
              flexWrap: "wrap",
              gap: "var(--space-1)",
              marginTop: "var(--space-1)",
            }}
          >
            {lockedPaths.map((p) => (
              <code
                key={p}
                style={{
                  padding: "2px 6px",
                  background: "var(--error-light)",
                  color: "var(--error-dark, var(--error))",
                  borderRadius: "var(--radius-sm)",
                  fontFamily: "var(--font-mono)",
                  fontSize: 12,
                }}
              >
                {p}
              </code>
            ))}
          </div>
        </div>
      )}

      {/* Action row */}
      <div
        style={{
          display: "flex",
          justifyContent: "flex-end",
          gap: "var(--space-2)",
        }}
      >
        <Button
          variant="primary"
          size="md"
          onClick={handleSave}
          loading={saving}
          disabled={!isDirty || saving}
        >
          {saving ? "保存中..." : "保存为新版本"}
        </Button>
      </div>

      {/* History panel */}
      {history.length > 0 && (
        <details style={{ marginTop: "var(--space-3)" }}>
          <summary
            style={{
              cursor: "pointer",
              color: "var(--text-secondary)",
              fontSize: 13,
            }}
          >
            历史版本 ({history.length})
          </summary>
          <div
            style={{
              marginTop: "var(--space-2)",
              padding: "var(--space-3)",
              background: "var(--bg-secondary)",
              borderRadius: "var(--radius-md)",
              maxHeight: 240,
              overflowY: "auto",
            }}
          >
            {history.map((h) => (
              <div
                key={h.version}
                style={{
                  display: "flex",
                  gap: "var(--space-3)",
                  padding: "var(--space-1) 0",
                  borderBottom: "1px solid var(--border-secondary)",
                  fontSize: 12,
                }}
              >
                <span
                  style={{
                    fontFamily: "var(--font-mono)",
                    color: "var(--text-secondary)",
                  }}
                >
                  v{h.version}
                </span>
                <span>{new Date(h.updated_at).toLocaleString("zh-CN")}</span>
                <span style={{ color: "var(--text-tertiary)" }}>
                  by {h.updated_by}
                </span>
              </div>
            ))}
          </div>
        </details>
      )}
    </div>
  );
}

/* -------------------------------------------------------------------------- */
/*  FormConfigEditor — structured form view for the main config sections       */
/* -------------------------------------------------------------------------- */

interface FormConfigEditorProps {
  jsonText: string;
  onChange: (text: string) => void;
  onError: (msg: string) => void;
}

/**
 * Structured form editor for config template. Parses jsonText into an object,
 * provides inputs for the main sections (providers, moduleStates, mineruConfig),
 * and writes changes back to the parent jsonText on every edit.
 */
function FormConfigEditor({ jsonText, onChange, onError }: FormConfigEditorProps) {
  const inputStyle: React.CSSProperties = {
    width: "100%",
    padding: "6px 10px",
    background: "var(--bg-primary)",
    color: "var(--text-primary)",
    border: "1px solid var(--border-primary)",
    borderRadius: "var(--radius-sm)",
    fontSize: 13,
    outline: "none",
  };
  const labelStyle: React.CSSProperties = {
    fontSize: 12,
    fontWeight: 500,
    color: "var(--text-secondary)",
    marginBottom: "var(--space-1)",
  };
  const sectionStyle: React.CSSProperties = {
    padding: "var(--space-3)",
    background: "var(--bg-secondary)",
    border: "1px solid var(--border-primary)",
    borderRadius: "var(--radius-md)",
  };
  const sectionTitleStyle: React.CSSProperties = {
    fontSize: 13,
    fontWeight: 600,
    color: "var(--text-primary)",
    marginBottom: "var(--space-3)",
    paddingBottom: "var(--space-2)",
    borderBottom: "1px solid var(--border-secondary)",
  };

  let config: Record<string, unknown> = {};
  try {
    config = JSON.parse(jsonText) as Record<string, unknown>;
  } catch {
    // Can't parse — show raw JSON
    return (
      <div style={{ ...sectionStyle, color: "var(--error)" }}>
        JSON 格式错误，无法在表单视图中编辑。请切换到 JSON 视图修复语法。
      </div>
    );
  }

  /** Helper: update a top-level key in config and emit new JSON. */
  const update = (key: string, value: unknown) => {
    try {
      const next = { ...config, [key]: value };
      onChange(JSON.stringify(next, null, 2));
    } catch (e) {
      onError(e instanceof Error ? e.message : "更新失败");
    }
  };

  // ─── providers section ───
  const providers = (config.providers as {
    defaults?: Record<string, string>;
    providers?: Array<Record<string, unknown>>;
  } | undefined) ?? undefined;

  return (
    <div style={{ display: "flex", flexDirection: "column", gap: "var(--space-3)" }}>
      {/* Providers / defaults */}
      <div style={sectionStyle}>
        <div style={sectionTitleStyle}>模型 Provider 默认角色</div>
        <div style={{ display: "grid", gridTemplateColumns: "1fr 1fr", gap: "var(--space-3)" }}>
          {(["main", "summarizer", "embedding", "vlm"] as const).map((role) => (
            <div key={role}>
              <div style={labelStyle}>{role}</div>
              <input
                style={inputStyle}
                value={(providers?.defaults?.[role] as string) ?? ""}
                onChange={(e) => {
                  const nextDefaults = { ...(providers?.defaults ?? {}), [role]: e.target.value };
                  update("providers", { ...(providers ?? {}), defaults: nextDefaults });
                }}
                placeholder={`provider id for ${role}`}
              />
            </div>
          ))}
        </div>
      </div>

      {/* MinerU config */}
      <div style={sectionStyle}>
        <div style={sectionTitleStyle}>MinerU 解析配置</div>
        <div style={{ display: "grid", gridTemplateColumns: "1fr 1fr", gap: "var(--space-3)" }}>
          {([
            ["defaultBackend", "解析后端"],
            ["defaultLang", "语言 (ch/en)"],
            ["apiUrl", "API URL"],
            ["timeout", "超时(秒)"],
          ] as const).map(([key, label]) => (
            <div key={key}>
              <div style={labelStyle}>{label}</div>
              <input
                style={inputStyle}
                value={String((config.mineruConfig as Record<string, unknown> | undefined)?.[key] ?? "")}
                onChange={(e) => {
                  const mc = (config.mineruConfig as Record<string, unknown> | undefined) ?? {};
                  update("mineruConfig", { ...mc, [key]: e.target.value });
                }}
              />
            </div>
          ))}
          {([
            ["formulaEnable", "公式识别"],
            ["tableEnable", "表格识别"],
            ["imageAnalysis", "图片分析"],
            ["enabled", "启用"],
          ] as const).map(([key, label]) => (
            <div key={key} style={{ display: "flex", alignItems: "center", gap: "var(--space-2)" }}>
              <input
                type="checkbox"
                checked={Boolean((config.mineruConfig as Record<string, unknown> | undefined)?.[key])}
                onChange={(e) => {
                  const mc = (config.mineruConfig as Record<string, unknown> | undefined) ?? {};
                  update("mineruConfig", { ...mc, [key]: e.target.checked });
                }}
              />
              <label style={{ fontSize: 13, color: "var(--text-primary)" }}>{label}</label>
            </div>
          ))}
        </div>
      </div>

      {/* Module states */}
      <div style={sectionStyle}>
        <div style={sectionTitleStyle}>模块部署状态</div>
        {(() => {
          const ms = (config.moduleStates as Record<string, { status?: string; mode?: string; endpoint?: string }> | undefined) ?? {};
          const moduleIds = Object.keys(ms);
          if (moduleIds.length === 0) {
            return (
              <div style={{ fontSize: 12, color: "var(--text-tertiary)" }}>
                暂无模块配置。可使用上方"配置向导"插入模板。
              </div>
            );
          }
          return (
            <div style={{ display: "flex", flexDirection: "column", gap: "var(--space-2)" }}>
              {moduleIds.map((moduleId) => (
                <div key={moduleId} style={{ display: "grid", gridTemplateColumns: "120px 1fr 1fr 1fr", gap: "var(--space-2)", alignItems: "end" }}>
                  <div style={{ fontSize: 12, fontWeight: 500, color: "var(--text-primary)", fontFamily: "var(--font-mono)" }}>{moduleId}</div>
                  <div>
                    <div style={labelStyle}>status</div>
                    <select
                      style={inputStyle}
                      value={ms[moduleId]?.status ?? ""}
                      onChange={(e) => {
                        const next = { ...ms, [moduleId]: { ...ms[moduleId], status: e.target.value } };
                        update("moduleStates", next);
                      }}
                    >
                      <option value="not_installed">not_installed</option>
                      <option value="installed">installed</option>
                      <option value="running">running</option>
                    </select>
                  </div>
                  <div>
                    <div style={labelStyle}>mode</div>
                    <select
                      style={inputStyle}
                      value={ms[moduleId]?.mode ?? ""}
                      onChange={(e) => {
                        const next = { ...ms, [moduleId]: { ...ms[moduleId], mode: e.target.value } };
                        update("moduleStates", next);
                      }}
                    >
                      <option value="local">local</option>
                      <option value="remote">remote</option>
                      <option value="disabled">disabled</option>
                    </select>
                  </div>
                  <div>
                    <div style={labelStyle}>endpoint</div>
                    <input
                      style={inputStyle}
                      value={ms[moduleId]?.endpoint ?? ""}
                      onChange={(e) => {
                        const next = { ...ms, [moduleId]: { ...ms[moduleId], endpoint: e.target.value } };
                        update("moduleStates", next);
                      }}
                      placeholder="仅 remote 模式需要"
                    />
                  </div>
                </div>
              ))}
            </div>
          );
        })()}
      </div>

      {/* API key (top-level) */}
      <div style={sectionStyle}>
        <div style={sectionTitleStyle}>全局 API Key</div>
        <input
          style={inputStyle}
          type="password"
          value={String(config.apiKey ?? "")}
          onChange={(e) => update("apiKey", e.target.value)}
          placeholder="推送给 Worker 的全局 API Key"
        />
      </div>
    </div>
  );
}
