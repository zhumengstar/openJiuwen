// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 编码规范：为单语句分支补充花括号

// =============================================================================
// DeepAnalyze - EventTimeline (交错式推理时间线 v2)
// =============================================================================
// 参考图真实验证后的设计：
//
// 1. 所有事件按 SSE 到达顺序扁平渲染（不分组为"步骤"）
// 2. content 事件（Agent 给用户的可见文字）用正常 markdown 渲染：
//    - 黑色文字（var(--text-primary)）
//    - 正文字号（var(--text-sm) = 13px）
//    - 行高 var(--leading-relaxed) = 1.625
//    - 不区分"中间过程"vs"最终回答"——所有文字一视同仁
// 3. tool_call + tool_result 配对为浅灰小卡片（参考图样式）：
//    - 浅灰背景 var(--bg-secondary)
//    - 4px 圆角（var(--radius-sm)）
//    - 工具名 + 状态徽章（红色失败/绿色完成/橙色运行中）
//    - 默认折叠，点击展开看参数和观察结果
// 4. thinking 事件（模型 reasoning content）默认折叠：
//    - 不是主线叙事，是可选的"内心独白"
//    - 折叠态：🧠 思考了 N 秒
// 5. 多个文字段落和工具调用交替显示，形成"文字-工具-文字-工具"的连续叙事
// =============================================================================

import { memo, useMemo, useState } from "react";
import {
  Brain, ChevronDown, Loader2, Check, AlertCircle, Circle,
  FileText, Code, Table as TableIcon, Image as ImageIcon,
  FileDown, GitBranch, Terminal, Search, BookOpen,
  Gauge,
  type LucideIcon,
} from "lucide-react";
import type {
  ChatTimelineEvent, ChatEventStatus, ChatEventMeta,
  PushedContent,
} from "../../types/index.js";
import { useMarkdown } from "../../hooks/useMarkdown.js";
import { PushContentCard } from "./PushContentCard.js";
import { processEvidenceLinks, processDocRefs } from "./MessageItem.js";
import { useEvidencePreviewStore } from "../../store/evidencePreview.js";
import DOMPurify from "dompurify";

// ============================================================================
// StatusBadge — 矩形状态徽章（4px 圆角，浅底深字 + 图标）
// ============================================================================

interface StatusBadgeProps {
  status: ChatEventStatus;
  durationMs?: number;
  label?: string;
}

function StatusBadge({ status, durationMs, label }: StatusBadgeProps) {
  const config: Record<ChatEventStatus, {
    bg: string; fg: string; defaultLabel: string; icon: LucideIcon; spin?: boolean;
  }> = {
    unavailable: { bg: "rgba(148, 163, 184, 0.12)", fg: "#64748b", defaultLabel: "结果未获取", icon: Circle },
    streaming: {
      bg: "rgba(245, 158, 11, 0.12)",
      fg: "#b45309",
      defaultLabel: "运行中",
      icon: Loader2,
      spin: true,
    },
    complete: {
      bg: "rgba(16, 185, 129, 0.12)",
      fg: "#047857",
      defaultLabel: "完成",
      icon: Check,
    },
    error: {
      bg: "rgba(239, 68, 68, 0.12)",
      fg: "#b91c1c",
      defaultLabel: "失败",
      icon: AlertCircle,
    },
    cancelled: {
      bg: "rgba(148, 163, 184, 0.12)",
      fg: "#64748b",
      defaultLabel: "已取消",
      icon: Circle,
    },
  };
  const cfg = config[status];
  const Icon = cfg.icon;
  const displayLabel = label || cfg.defaultLabel;
  return (
    <span style={{
      display: "inline-flex",
      alignItems: "center",
      gap: 3,
      background: cfg.bg,
      color: cfg.fg,
      padding: "1px 5px",
      borderRadius: "var(--radius-sm)",  // 4px 矩形
      fontSize: 10,
      fontWeight: 500,
      lineHeight: 1.3,
      fontFamily: "var(--font-sans)",
      flexShrink: 0,
    }}>
      <Icon
        size={9}
        strokeWidth={2.5}
        style={cfg.spin ? { animation: "spin 1s linear infinite" } : undefined}
      />
      <span>{displayLabel}</span>
      {durationMs !== undefined && durationMs > 0 && (
        <span style={{ opacity: 0.7 }}>· {formatDuration(durationMs)}</span>
      )}
    </span>
  );
}

function formatDuration(ms: number): string {
  if (ms < 1000) { return `${Math.round(ms)}ms`; }
  if (ms < 60_000) { return `${(ms / 1000).toFixed(1)}s`; }
  const min = Math.floor(ms / 60_000);
  const sec = Math.round((ms % 60_000) / 1000);
  return `${min}m${sec}s`;
}

function formatTokenCount(value: number): string {
  return new Intl.NumberFormat().format(value);
}

// ============================================================================
// 工具色板 + 图标
// ============================================================================

const TOOL_STYLES: Record<string, { color: string; icon: LucideIcon }> = {
  kb_search:       { color: "#3b82f6", icon: Search },
  wiki_browse:     { color: "#8b5cf6", icon: BookOpen },
  read:            { color: "#10b981", icon: FileText },
  read_file:       { color: "#10b981", icon: FileText },
  grep:            { color: "#f59e0b", icon: Search },
  doc_grep:        { color: "#f59e0b", icon: Search },
  bash:            { color: "#ef4444", icon: Terminal },
  run_command:     { color: "#ef4444", icon: Terminal },
  expand:          { color: "#0ea5e9", icon: FileText },
  timeline_build:  { color: "#6366f1", icon: GitBranch },
  graph_build:     { color: "#ec4899", icon: GitBranch },
  write_file:      { color: "#10b981", icon: FileDown },
  web_search:      { color: "#3b82f6", icon: Search },
  baidu_web_search:{ color: "#3b82f6", icon: Search },
  web_fetch:       { color: "#0ea5e9", icon: BookOpen },
  push_content:    { color: "#8b5cf6", icon: FileDown },
};

function getToolStyle(name: string): { color: string; icon: LucideIcon } {
  // v0.9.4+: 统一用灰色，不再五颜六色，避免干扰 push_content 等重要内容
  const entry = TOOL_STYLES[name];
  if (entry) { return { color: "var(--text-tertiary)", icon: entry.icon }; }
  return { color: "var(--text-tertiary)", icon: Terminal };
}

// ============================================================================
// ThinkingEvent — 模型 reasoning content（折叠卡片，类似工具调用）
// ============================================================================

interface ThinkingEventProps {
  event: ChatTimelineEvent;
}

const ThinkingEvent = memo(function ThinkingEvent({ event }: ThinkingEventProps) {
  const [expanded, setExpanded] = useState(false);
  const isStreaming = event.status === "streaming";
  const hasContent = !!(event.text && event.text.length > 0);
  const durationLabel = event.durationMs ? formatDuration(event.durationMs) : null;

  if (!hasContent && !isStreaming) { return null; }

  return (
    <div
      style={{
        position: "relative",
        border: "1px solid var(--border-primary)",
        borderRadius: "var(--radius-lg)",
        background: "var(--surface-primary)",
        boxShadow: "var(--shadow-event)",
        overflow: "visible",
        margin: "2px 0",
        width: "100%",
      }}
    >
      {/* 左侧色条 */}
      <div style={{
        position: "absolute", left: 0, top: 0, bottom: 0,
        width: 3, background: "var(--event-thinking)", borderRadius: "3px 0 0 3px",
      }} />

      {/* 头部行 */}
      <div
        onClick={() => hasContent && setExpanded(!expanded)}
        style={{
          display: "flex",
          alignItems: "center",
          gap: 8,
          padding: "6px 10px 6px 14px",
          cursor: hasContent ? "pointer" : "default",
        }}
      >
        <Brain
          size={13}
          strokeWidth={1.75}
          color="var(--text-secondary)"
          style={isStreaming ? { animation: "spin 1s linear infinite" } : undefined}
        />
        <span style={{
          fontFamily: "var(--font-mono)",
          color: "var(--text-primary)",
          fontWeight: 500,
          fontSize: 12,
        }}>
          thinking
        </span>
        {hasContent && !isStreaming && (
          <span style={{ color: "var(--text-tertiary)", fontSize: 10 }}>
            {event.text.length} 字符
          </span>
        )}
        <StatusBadge status={event.status} durationMs={event.durationMs} />
        {hasContent && (
          <ChevronDown
            size={11}
            strokeWidth={2}
            style={{
              color: "var(--text-tertiary)",
              transition: "transform 150ms ease",
              transform: expanded ? "rotate(180deg)" : "rotate(0)",
              marginLeft: "auto",
              flexShrink: 0,
            }}
          />
        )}
      </div>

      {/* 展开态：内联显示 */}
      {expanded && hasContent && (
        <div
          style={{
            padding: "0 10px 10px 14px",
            borderTop: "1px solid var(--border-primary)",
            fontSize: 12,
            lineHeight: 1.6,
            color: "var(--text-secondary)",
          }}
        >
          <pre style={{
            margin: "8px 0 0 0", whiteSpace: "pre-wrap", wordBreak: "break-word",
            padding: 8, background: "var(--bg-secondary)",
            borderRadius: "var(--radius-sm)",
            maxHeight: 400, overflow: "auto",
            fontFamily: "var(--font-mono)", fontSize: 11,
          }}>
            {event.text}
          </pre>
        </div>
      )}
    </div>
  );
});

// ============================================================================
// ContentEvent — Agent 给用户的可见文字（主线叙事）
// ============================================================================
// 关键设计（参考图验证）：
// - 颜色：var(--text-primary) 正常黑色
// - 字号：var(--text-sm) = 13px 正文字号
// - 不区分"中间过程"vs"最终回答"——都是 Agent 的正常输出
// - 流式中纯文本 + 光标；完成后 markdown 渲染
// ============================================================================

const ContentEvent = memo(function ContentEvent({ event }: { event: ChatTimelineEvent }) {
  const isStreaming = event.status === "streaming";
  const rawHtml = useMarkdown(isStreaming ? "" : event.text);

  // 和 MessageItem 一样处理证据链和文档引用
  const html = useMemo(() => {
    if (isStreaming || !rawHtml) { return rawHtml; }
    const processed = processEvidenceLinks(processDocRefs(rawHtml));
    return DOMPurify.sanitize(processed, {
      ALLOWED_TAGS: [
        "h1", "h2", "h3", "h4", "h5", "h6",
        "p", "br", "hr",
        "ul", "ol", "li",
        "blockquote", "pre", "code",
        "strong", "em", "del", "s",
        "a", "img",
        "table", "thead", "tbody", "tr", "th", "td",
        "span", "div", "sup",
        "input",
      ],
      ALLOWED_ATTR: [
        "href", "target", "rel",
        "class", "id",
        "checked", "disabled", "type",
        "alt", "src", "title",
        "style",
        "data-doc-id", "data-doc-ref", "data-doc-name",
        "data-evidence-kb", "data-evidence-doc", "data-evidence-anchor", "data-evidence-path",
      ],
    });
  }, [rawHtml, isStreaming]);

  const handleClick = (e: React.MouseEvent) => {
    const target = e.target as HTMLElement;
    const link = target.closest(".evidence-link") as HTMLElement;
    if (link) {
      e.preventDefault();
      const kb = link.getAttribute("data-evidence-kb") || undefined;
      const doc = link.getAttribute("data-evidence-doc") || undefined;
      const anchor = link.getAttribute("data-evidence-anchor") || undefined;
      const path = link.getAttribute("data-evidence-path") || undefined;
      if (doc) {
        if (anchor) {
          useEvidencePreviewStore.getState().openPreview(anchor, kb || "", doc);
        } else {
          useEvidencePreviewStore.getState().openDocumentPreview(kb || "", doc);
        }
      } else if (path) {
        // 文件路径格式的证据链——尝试用 path 作为 docId 查找
        useEvidencePreviewStore.getState().openDocumentPreview(kb || "", path);
      }
      return;
    }
    // 文档引用点击
    const docEl = target.closest("[data-doc-id]") as HTMLElement;
    if (docEl) {
      e.preventDefault();
      const docId = docEl.getAttribute("data-doc-id");
      if (docId) {
        useEvidencePreviewStore.getState().openDocumentPreview("", docId);
      }
    }
  };

  if (isStreaming) {
    if (!event.text) { return null; }
    return (
      <div
        className="markdown-content"
        style={{
          color: "var(--text-primary)",
          fontSize: "var(--text-sm)",
          lineHeight: "var(--leading-relaxed)",
          whiteSpace: "pre-wrap",
          wordBreak: "break-word",
        }}
      >
        {event.text}
        <span style={{
          display: "inline-block", width: 2, height: 14,
          background: "var(--interactive)",
          marginLeft: 2, verticalAlign: "text-bottom",
          animation: "cursor-pulse 1s steps(2, start) infinite",
        }} />
      </div>
    );
  }
  if (!event.text) { return null; }
  return (
    <div
      className="markdown-content"
      dangerouslySetInnerHTML={{ __html: html }}
      onClick={handleClick}
    />
  );
});

// ============================================================================
// ToolCallEvent — 工具调用卡片（有框，宽度约页面的 80%）
// ============================================================================
// 恢复 v0.9.3 的有框样式，让工具调用和正文文字清晰区分：
// - 白底卡片 + 左侧色条 + 边框 + 轻阴影
// - 宽度 80%（比正文窄约 20%），自适应
// - 默认折叠，点击内联展开参数和结果（不用浮层）
// ============================================================================

interface ToolCallEventProps {
  callEvent: ChatTimelineEvent;
  resultEvent?: ChatTimelineEvent;
}

/**
 * 委派任务结果的可疑标识：仅读取结构化 quality/quality_hint 字段，不扫描正文内容。
 *
 * @param resultEvent 配对的工具结果事件
 * @returns 可疑时返回提示文本（缺失提示时为空字符串），否则 undefined
 */
function suspectToolHint(resultEvent?: ChatTimelineEvent): string | undefined {
  if (!resultEvent?.text) { return undefined; }
  try {
    const parsed = JSON.parse(resultEvent.text) as Record<string, unknown>;
    if (parsed.quality !== "suspect") { return undefined; }
    return typeof parsed.quality_hint === "string" ? parsed.quality_hint : "";
  } catch {
    return undefined;
  }
}

const ToolCallEvent = memo(function ToolCallEvent({ callEvent, resultEvent }: ToolCallEventProps) {
  const [expanded, setExpanded] = useState(false);
  const toolName = callEvent.meta?.toolName || "(unknown)";
  const args = callEvent.meta?.toolArgs as Record<string, unknown> | undefined;
  const style = getToolStyle(toolName);
  const ToolIcon = style.icon;
  const errorMessage = callEvent.meta?.errorMessage as string | undefined;
  // 委派任务结果带 quality 字段：suspect 表示子 Agent 输出退化（工具标记泄漏、重复等），
  // 只解析结构化字段，不扫描正文内容
  const suspectHint = suspectToolHint(resultEvent);

  let status: ChatEventStatus = callEvent.status === "complete" ? "complete"
    : callEvent.status === "unavailable" ? "unavailable"
    : callEvent.status === "error" ? "error"
    : callEvent.status === "cancelled" ? "cancelled" : "streaming";
  // New timelines carry an explicit status. For old persisted timelines, inspect
  // only structured top-level fields; never scan report content for keywords.
  if (status === "complete" && resultEvent?.text) {
    try {
      const parsed = JSON.parse(resultEvent.text) as Record<string, unknown>;
      if (parsed.pushed === true) {
        status = "complete";
      } else if (parsed.pushed === false || (parsed.error !== undefined && parsed.error !== null && parsed.error !== "")) {
        status = "error";
      }
    } catch {
      const text = resultEvent.text.trim();
      status = /^error(?::|\s|$)/i.test(text) ? "error" : status;
    }
  }

  const argsPreview = useMemo(() => {
    if (!args) { return ""; }
    const entries = Object.entries(args).slice(0, 2);
    return entries.map(([k, v]) => {
      if (typeof v === "string") { return v.length > 50 ? `${v.slice(0, 50)}…` : v; }
      if (v === null || v === undefined) { return ""; }
      const s = typeof v === "object" ? JSON.stringify(v) : String(v);
      return s.length > 50 ? `${s.slice(0, 50)}…` : s;
    }).filter(Boolean).join(" · ");
  }, [args]);

  return (
    <div
      style={{
        position: "relative",
        border: "1px solid var(--border-primary)",
        borderRadius: "var(--radius-lg)",
        background: "var(--surface-primary)",
        boxShadow: "var(--shadow-event)",
        overflow: "visible",
        margin: "2px 0",
        width: "100%",
      }}
    >
      {/* 左侧色条 */}
      <div style={{
        position: "absolute", left: 0, top: 0, bottom: 0,
        width: 3, background: style.color, borderRadius: "3px 0 0 3px",
      }} />

      {/* 头部行 */}
      <div
        onClick={() => (args || resultEvent) && setExpanded(!expanded)}
        style={{
          display: "flex",
          alignItems: "center",
          gap: 8,
          padding: "6px 10px 6px 14px",
          cursor: (args || resultEvent) ? "pointer" : "default",
        }}
      >
        <ToolIcon
          size={13}
          strokeWidth={1.75}
          color="var(--text-secondary)"
        />
        <span style={{
          fontFamily: "var(--font-mono)",
          color: "var(--text-primary)",
          fontWeight: 500,
          fontSize: 12,
        }}>
          {toolName}
        </span>
        {!expanded && argsPreview && (
          <span style={{
            color: "var(--text-tertiary)",
            fontFamily: "var(--font-mono)",
            fontSize: 10,
            overflow: "hidden",
            textOverflow: "ellipsis",
            whiteSpace: "nowrap",
            flex: 1,
            minWidth: 0,
          }}>
            {argsPreview}
          </span>
        )}
        <StatusBadge status={status} durationMs={callEvent.durationMs} />
        {suspectHint !== undefined && (
          <span
            data-testid="tool-output-suspect"
            title="子 Agent 输出疑似退化（重复或工具标记泄漏），请勿直接采信"
            style={{
              fontSize: 9,
              fontWeight: 500,
              color: "var(--warning)",
              background: "var(--warning-light)",
              border: "1px solid rgba(245,158,11,0.35)",
              borderRadius: "var(--radius-sm)",
              padding: "0 5px",
              lineHeight: "16px",
              flexShrink: 0,
            }}
          >
            输出可疑
          </span>
        )}
        {(args || resultEvent) && (
          <ChevronDown
            size={11}
            strokeWidth={2}
            style={{
              color: "var(--text-tertiary)",
              transition: "transform 150ms ease",
              transform: expanded ? "rotate(180deg)" : "rotate(0)",
              flexShrink: 0,
            }}
          />
        )}
      </div>

      {/* 展开态：内联显示 */}
      {expanded && (args || resultEvent) && (
        <div
          style={{
            padding: "0 10px 10px 14px",
            borderTop: "1px solid var(--border-primary)",
            fontFamily: "var(--font-mono)",
            fontSize: 11,
            color: "var(--text-secondary)",
          }}
        >
          {args && (
            <div style={{ marginTop: 8 }}>
              <div style={{ color: "var(--text-tertiary)", fontSize: 10, marginBottom: 4 }}>
                输入参数
              </div>
              <pre style={{
                margin: 0, whiteSpace: "pre-wrap", wordBreak: "break-word",
                padding: 8, background: "var(--bg-secondary)",
                borderRadius: "var(--radius-sm)",
              }}>
                {typeof args === "string" ? args : JSON.stringify(args, null, 2)}
              </pre>
            </div>
          )}
          {suspectHint !== undefined && suspectHint !== "" && (
            <div
              data-testid="tool-output-suspect-hint"
              style={{
                marginTop: 8, padding: 8,
                background: "var(--warning-light)", color: "var(--text-primary)",
                borderLeft: "3px solid var(--warning)",
                borderRadius: "var(--radius-sm)", fontSize: 11,
              }}
            >
              {suspectHint}
            </div>
          )}
          {resultEvent && resultEvent.text && (
            <div style={{ marginTop: 8 }}>
              <div style={{ color: "var(--text-tertiary)", fontSize: 10, marginBottom: 4 }}>
                观察结果 · {resultEvent.text.length} 字符
              </div>
              <pre style={{
                margin: 0, whiteSpace: "pre-wrap", wordBreak: "break-word",
                padding: 8, background: "var(--bg-secondary)",
                borderRadius: "var(--radius-sm)",
                maxHeight: 240, overflow: "auto",
              }}>
                {resultEvent.text}
              </pre>
            </div>
          )}
          {errorMessage && (
            <div style={{
              marginTop: 8, padding: 8,
              background: "var(--error-light)", color: "var(--error-dark)",
              borderRadius: "var(--radius-sm)", fontSize: 11,
            }}>
              {errorMessage}
            </div>
          )}
        </div>
      )}
    </div>
  );
});

// ============================================================================
// PushedEvent — 推送内容（按 pushType 分化）
// ============================================================================

const PushedEvent = memo(function PushedEvent({ event }: { event: ChatTimelineEvent }) {
  const meta = event.meta || {};
  const pushType = meta.pushType || "markdown";
  const title = meta.title || "推送内容";
  const metadata = meta.metadata as Record<string, unknown> | undefined;

  const item: PushedContent = {
    type: pushType,
    title,
    data: event.text || "",
    format: metadata?.format as string | undefined,
    timestamp: metadata?.timestamp as string | undefined,
    fileName: metadata?.fileName as string | undefined,
    fileSize: metadata?.fileSize as number | undefined,
    mimeType: metadata?.mimeType as string | undefined,
    downloadUrl: metadata?.downloadUrl as string | undefined,
  };

  return (
    <div style={{
      marginTop: 8,
      marginBottom: 8,
    }}>
      <PushContentCard item={item} />
    </div>
  );
});

// ============================================================================
// SubagentEvent — 子 Agent 时间线（折叠卡片，可展开查看子时间线）
// ============================================================================

const SubagentEvent = memo(function SubagentEvent({ event }: { event: ChatTimelineEvent }) {
  const [expanded, setExpanded] = useState(false);
  const meta = event.meta || {};
  const subAgentType = meta.subAgentType || "sub-agent";
  const goal = meta.goal as string | undefined;
  const summary = event.text || undefined;
  const isStreaming = event.status === "streaming";

  return (
    <div style={{ margin: "4px 0" }}>
      <button
        onClick={() => setExpanded(!expanded)}
        style={{
          display: "flex",
          alignItems: "center",
          gap: 6,
          width: "100%",
          padding: "4px 10px",
          background: "var(--bg-tertiary)",
          border: "1px solid var(--border-primary)",
          borderRadius: "var(--radius-sm)",
          color: "var(--text-secondary)",
          fontSize: 11,
          cursor: "pointer",
          fontFamily: "var(--font-sans)",
        }}
      >
        <GitBranch size={11} strokeWidth={1.75} />
        <span style={{ fontWeight: 500 }}>
          子 Agent: {subAgentType}
        </span>
        {goal && (
          <span style={{
            color: "var(--text-tertiary)",
            overflow: "hidden", textOverflow: "ellipsis",
            whiteSpace: "nowrap", flex: 1, fontSize: 10,
          }}>
            {goal}
          </span>
        )}
        <StatusBadge status={event.status} durationMs={event.durationMs} />
        <ChevronDown
          size={10}
          strokeWidth={2}
          style={{
            transition: "transform 150ms ease",
            transform: expanded ? "rotate(180deg)" : "rotate(0)",
          }}
        />
      </button>
      {expanded && (
        <div style={{
          marginLeft: 8,
          marginTop: 4,
          paddingLeft: 10,
          borderLeft: "1px dashed var(--border-primary)",
        }}>
          {(event.children && event.children.length > 0) ? (
            <EventTimeline events={event.children} nested />
          ) : (
            <div style={{ color: "var(--text-tertiary)", fontSize: 10, padding: "4px 0" }}>
              {isStreaming ? "子 Agent 运行中…" : (summary || "无详细事件")}
            </div>
          )}
        </div>
      )}
    </div>
  );
});

// ============================================================================
// UsageEvent / UsageSummary — 每轮 token 与成本展示
// ============================================================================

const UsageEvent = memo(function UsageEvent({ event }: { event: ChatTimelineEvent }) {
  const usage = event.meta?.usage;
  if (!usage) { return null; }
  const cacheTokens = usage.cacheReadTokens ?? usage.cachedTokens ?? 0;
  const costLabel = usage.estimatedCostUsd === undefined
    ? "未定价"
    : `$${usage.estimatedCostUsd.toFixed(5)}`;

  return (
    <div
      data-event-type="usage"
      style={{
        display: "flex",
        flexWrap: "wrap",
        alignItems: "center",
        gap: 8,
        padding: "5px 10px",
        border: "1px solid var(--border-primary)",
        borderRadius: "var(--radius-sm)",
        background: "var(--bg-tertiary)",
        color: "var(--text-secondary)",
        fontSize: 10,
        fontFamily: "var(--font-mono)",
      }}
    >
      <span style={{ display: "inline-flex", alignItems: "center", gap: 4, color: "var(--text-primary)" }}>
        <Gauge size={11} strokeWidth={1.75} />
        第 {event.meta?.turn ?? "-"} 轮
      </span>
      <span>输入 {formatTokenCount(usage.inputTokens)}</span>
      <span>输出 {formatTokenCount(usage.outputTokens)}</span>
      <span>缓存 {formatTokenCount(cacheTokens)}</span>
      <span>成本 {costLabel}</span>
    </div>
  );
});

const UsageSummary = memo(function UsageSummary({ events }: { events: ChatTimelineEvent[] }) {
  const usages = events
    .map((event) => event.meta?.usage)
    .filter((usage): usage is NonNullable<typeof usage> => !!usage);
  if (usages.length === 0) { return null; }

  const inputTokens = usages.reduce((sum, usage) => sum + usage.inputTokens, 0);
  const outputTokens = usages.reduce((sum, usage) => sum + usage.outputTokens, 0);
  const cacheTokens = usages.reduce(
    (sum, usage) => sum + (usage.cacheReadTokens ?? usage.cachedTokens ?? 0),
    0,
  );
  const pricedUsages = usages.filter((usage) => usage.estimatedCostUsd !== undefined);
  const totalCost = pricedUsages.reduce((sum, usage) => sum + (usage.estimatedCostUsd ?? 0), 0);
  const costLabel = pricedUsages.length === usages.length
    ? `$${totalCost.toFixed(5)}`
    : "部分未定价";

  return (
    <div
      data-usage-summary
      style={{
        display: "flex",
        flexWrap: "wrap",
        alignItems: "center",
        gap: 8,
        padding: "5px 10px",
        borderRadius: "var(--radius-sm)",
        background: "var(--bg-secondary)",
        color: "var(--text-secondary)",
        fontSize: 10,
        fontFamily: "var(--font-mono)",
      }}
    >
      <span style={{ display: "inline-flex", alignItems: "center", gap: 4, color: "var(--text-primary)" }}>
        <Gauge size={11} strokeWidth={1.75} />
        用量汇总
      </span>
      <span>{usages.length} 轮</span>
      <span>输入 {formatTokenCount(inputTokens)}</span>
      <span>输出 {formatTokenCount(outputTokens)}</span>
      <span>缓存 {formatTokenCount(cacheTokens)}</span>
      <span>成本 {costLabel}</span>
    </div>
  );
});

// ============================================================================
// EventTimeline — 主组件（扁平时间线 v2）
// ============================================================================

interface EventTimelineProps {
  events: ChatTimelineEvent[];
  /** 嵌套场景（子 Agent 时间线） */
  nested?: boolean;
}

export function EventTimeline({ events, nested }: EventTimelineProps) {
  if (events.length === 0) { return null; }

  // v2: 扁平渲染，不做 turn 分组
  // 关键：tool_result 不单独渲染，配对到对应 tool_call 作为展开详情
  const toolResultMap = new Map<string, ChatTimelineEvent>();
  for (const e of events) {
    if (e.type === "tool_result" && e.meta?.toolCallId) {
      toolResultMap.set(e.meta.toolCallId, e);
    }
  }

  return (
    <div
      data-event-timeline
      data-events-count={events.length}
      style={{
        display: "flex",
        flexDirection: "column",
        gap: 8,
        marginTop: 2,
        marginBottom: 6,
      }}
    >
      {!nested && <UsageSummary events={events} />}
      {events.map((event) => {
        // 跳过已配对的 tool_result（在 tool_call 内显示）
        if (event.type === "tool_result") { return null; }

        // tool_call 配对 tool_result
        if (event.type === "tool_call") {
          const callId = event.meta?.toolCallId;
          const result = callId ? toolResultMap.get(callId) : undefined;
          return (
            <div key={event.id} data-event-type="tool_call" style={{ display: "flex" }}>
              <ToolCallEvent callEvent={event} resultEvent={result} />
            </div>
          );
        }

        switch (event.type) {
          case "thinking":
            return <div key={event.id} data-event-type="thinking"><ThinkingEvent event={event} /></div>;
          case "content":
            return <div key={event.id} data-event-type="content"><ContentEvent event={event} /></div>;
          case "pushed":
            return <div key={event.id} data-event-type="pushed"><PushedEvent event={event} /></div>;
          case "subagent":
            return <div key={event.id} data-event-type="subagent"><SubagentEvent event={event} /></div>;
          case "usage":
            return <div key={event.id} data-event-type="usage"><UsageEvent event={event} /></div>;
          default:
            return null;
        }
      })}
    </div>
  );
}

// ============================================================================
// 全局样式：流式光标动画（注入到 head）
// ============================================================================

if (typeof document !== "undefined") {
  const styleId = "da-event-timeline-animations";
  if (!document.getElementById(styleId)) {
    const style = document.createElement("style");
    style.id = styleId;
    style.textContent = `
      @keyframes cursor-pulse {
        0%, 50% { opacity: 1; }
        51%, 100% { opacity: 0; }
      }
    `;
    document.head.appendChild(style);
  }
}
