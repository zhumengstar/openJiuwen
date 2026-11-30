// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 编码规范：为单语句分支补充花括号

import { useMarkdown } from "../../hooks/useMarkdown";
import { ToolCallCard } from "./ToolCallCard";
import { PushContentCard } from "./PushContentCard";
import { EventTimeline } from "./EventTimeline";
import { TraceabilityLink } from "./TraceabilityLink";
import { FilePreview } from "../ui/FilePreview";
import { useToast } from "../../hooks/useToast";
import { useUIStore } from "../../store/ui";
import { useEvidencePreviewStore } from "../../store/evidencePreview";
import { Copy, RefreshCw, FileDown, FileText, ExternalLink, Brain, ChevronDown, Loader2, Check, AlertCircle, StopCircle } from "lucide-react";
import { useState, useMemo } from "react";
import type { MessageInfo } from "../../types/index";
import { useChatStore } from "../../store/chat";
import { MediaPreview } from "./MediaPreview.js";
import { api } from "../../api/client";
import DOMPurify from "dompurify";

/** Escape a string for safe embedding in an HTML attribute value. */
export function escapeHtmlAttr(s: string): string {
  return s.replace(/&/g, "&amp;").replace(/"/g, "&quot;").replace(/</g, "&lt;").replace(/>/g, "&gt;");
}

/**
 * Replace [[doc:docId|文档名]] or [[文档名]] patterns in rendered HTML
 * with clickable spans that have data-doc-id attributes.
 */
export function processDocRefs(html: string): string {
  // Match [[doc:xxx|yyy]] — explicit doc reference with ID
  let result = html.replace(
    /\[\[doc:([^\|]+)\|([^\]]+)\]\]/g,
    (_match, docId: string, label: string) =>
      `<span data-doc-id="${escapeHtmlAttr(docId)}" style="color:var(--interactive);cursor:pointer;text-decoration:underline;border-bottom:1px dashed var(--interactive)">${escapeHtmlAttr(label)}</span>`,
  );
  // Match [[文档名]] — simple reference without doc ID
  result = result.replace(
    /\[\[([^\]:\|]+)\]\]/g,
    (_match, label: string) =>
      `<span data-doc-ref="${escapeHtmlAttr(label)}" style="color:var(--interactive);cursor:pointer;border-bottom:1px dashed var(--interactive)">${escapeHtmlAttr(label)}</span>`,
  );
  return result;
}

function runQueueText(runQueue: NonNullable<MessageInfo["runQueue"]>): string {
  const ahead = `前面还有 ${runQueue.ahead} 个`;
  if (runQueue.reason === "global_limit") {
    return `排队中：同时运行的对话已满（上限 ${runQueue.limit} 个），${ahead}`;
  }
  if (runQueue.reason === "session_limit") {
    return `排队中：当前会话运行中的任务已达上限（${runQueue.limit} 个），${ahead}`;
  }
  return `排队中：当前会话有任务正在运行，${ahead}`;
}

/**
 * Replace evidence link patterns with clickable links that have data-evidence-* attributes.
 * Handles three formats:
 * 1. da-evidence:// protocol (skill-specified format)
 * 2. Plain UUID docId links [text](uuid) (model-generated fallback)
 * 3. HTML <a> tags (after marked() conversion)
 */
export function processEvidenceLinks(html: string): string {
  // Pattern 1: Raw markdown [text](da-evidence://kbId/docId?anchor=anchorId)
  let result = html.replace(
    /\[([^\]]+)\]\(da-evidence:\/\/([^/]+)\/([^?)]+)\?anchor=([^)]+)\)/g,
    (_match, text: string, kbId: string, docId: string, anchorId: string) =>
      `<a href="#" class="evidence-link" data-evidence-kb="${escapeHtmlAttr(kbId)}" data-evidence-doc="${escapeHtmlAttr(docId)}" data-evidence-anchor="${escapeHtmlAttr(anchorId)}">${escapeHtmlAttr(text)}</a>`,
  );
  // Pattern 2: HTML <a href="da-evidence://kbId/docId?anchor=anchorId">text</a>
  result = result.replace(
    /<a\s+href="da-evidence:\/\/([^/]+)\/([^?"]+)\?anchor=([^"]+)"[^>]*>([\s\S]*?)<\/a>/g,
    (_match, kbId: string, docId: string, anchorId: string, text: string) =>
      `<a href="#" class="evidence-link" data-evidence-kb="${escapeHtmlAttr(kbId)}" data-evidence-doc="${escapeHtmlAttr(docId)}" data-evidence-anchor="${escapeHtmlAttr(anchorId)}">${text}</a>`,
  );
  // Pattern 3: Raw markdown [text](da-evidence://kbId/docId) without anchor
  result = result.replace(
    /\[([^\]]+)\]\(da-evidence:\/\/([^/]+)\/([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})\)/gi,
    (_match, text: string, kbId: string, docId: string) =>
      `<a href="#" class="evidence-link" data-evidence-kb="${escapeHtmlAttr(kbId)}" data-evidence-doc="${escapeHtmlAttr(docId)}">${escapeHtmlAttr(text)}</a>`,
  );
  // Pattern 4: HTML <a href="da-evidence://kbId/docId">text</a> without anchor
  result = result.replace(
    /<a\s+href="da-evidence:\/\/([^/]+)\/([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})"[^>]*>([\s\S]*?)<\/a>/gi,
    (_match, kbId: string, docId: string, text: string) =>
      `<a href="#" class="evidence-link" data-evidence-kb="${escapeHtmlAttr(kbId)}" data-evidence-doc="${escapeHtmlAttr(docId)}">${text}</a>`,
  );
  // Pattern 5: Raw markdown [text](da-evidence://docId) — single UUID (no kbId prefix)
  result = result.replace(
    /\[([^\]]+)\]\(da-evidence:\/\/([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})\)/gi,
    (_match, text: string, docId: string) =>
      `<a href="#" class="evidence-link" data-evidence-doc="${escapeHtmlAttr(docId)}">${escapeHtmlAttr(text)}</a>`,
  );
  // Pattern 6: HTML <a href="da-evidence://docId">text</a> — single UUID (no kbId prefix)
  result = result.replace(
    /<a\s+href="da-evidence:\/\/([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})"[^>]*>([\s\S]*?)<\/a>/gi,
    (_match, docId: string, text: string) =>
      `<a href="#" class="evidence-link" data-evidence-doc="${escapeHtmlAttr(docId)}">${text}</a>`,
  );
  // Pattern 7: Raw markdown [text](UUID) where UUID is a plain docId
  result = result.replace(
    /\[([^\]]+)\]\(([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})\)/gi,
    (_match, text: string, docId: string) =>
      `<a href="#" class="evidence-link" data-evidence-doc="${escapeHtmlAttr(docId)}">${escapeHtmlAttr(text)}</a>`,
  );
  // Pattern 8: HTML <a href="UUID">text</a> where UUID is a plain docId
  result = result.replace(
    /<a\s+href="([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})"([^>]*)>([\s\S]*?)<\/a>/gi,
    (_match, docId: string, attrs: string, text: string) =>
      `<a href="#" class="evidence-link" data-evidence-doc="${escapeHtmlAttr(docId)}"${attrs}>${text}</a>`,
  );
  // Pattern 9: Bare bracket [da-evidence://kbId/docId] or [da-evidence://kbId/docId?anchor=anchorId]
  // (report generates this format instead of proper markdown [text](url) links)
  result = result.replace(
    /\[da-evidence:\/\/([^/\]]+)\/([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})(?:\?anchor=([^\]]+))?\]/gi,
    (_match, kbId: string, docId: string, anchorId?: string) => {
      const anchorAttr = anchorId ? ` data-evidence-anchor="${escapeHtmlAttr(anchorId)}"` : "";
      return `<sup><a href="#" class="evidence-link" data-evidence-kb="${escapeHtmlAttr(kbId)}" data-evidence-doc="${escapeHtmlAttr(docId)}"${anchorAttr}>📎</a></sup>`;
    },
  );
  // Pattern 9: kb:// protocol [text](kb://docId) — LLM sometimes generates this instead of da-evidence://
  result = result.replace(
    /\[([^\]]+)\]\(kb:\/\/([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})\)/gi,
    (_match, text: string, docId: string) =>
      `<a href="#" class="evidence-link" data-evidence-doc="${escapeHtmlAttr(docId)}">${escapeHtmlAttr(text)}</a>`,
  );
  // Pattern 9b: HTML <a href="kb://docId">text</a>
  result = result.replace(
    /<a\s+href="kb:\/\/([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})"[^>]*>([\s\S]*?)<\/a>/gi,
    (_match, docId: string, text: string) =>
      `<a href="#" class="evidence-link" data-evidence-doc="${escapeHtmlAttr(docId)}">${text}</a>`,
  );
  // Pattern 10: Backtick-wrapped file references [`filename.ext`]
  // These are NOT evidence links (no docId), but styled as inline file tags for readability.
  result = result.replace(
    /\[\x60([^\x60]+)\x60\]/g,
    (_match, filename: string) =>
      `<span class="file-ref">${escapeHtmlAttr(filename)}</span>`,
  );
  // Pattern 11: Catch-all for da-evidence:// links with non-UUID docId (file paths, etc.)
  // 匹配 [text](da-evidence://kbId/任意路径) — 模型经常用文件路径而非 UUID
  result = result.replace(
    /\[([^\]]+)\]\(da-evidence:\/\/([^/]+)\/([^?)]+)\)/gi,
    (_match, text: string, kbId: string, docId: string) => {
      // 跳过已经处理过的 UUID 格式（Pattern 3/5 已处理）
      if (/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(docId)) { return _match; }
      return `<a href="#" class="evidence-link" data-evidence-kb="${escapeHtmlAttr(kbId)}" data-evidence-path="${escapeHtmlAttr(docId)}">${escapeHtmlAttr(text)}</a>`;
    },
  );
  // Pattern 11b: HTML <a href="da-evidence://kbId/path">text</a> — non-UUID docId
  result = result.replace(
    /<a\s+href="da-evidence:\/\/([^/]+)\/([^"]+)"[^>]*>([\s\S]*?)<\/a>/gi,
    (_match, kbId: string, docId: string, text: string) => {
      if (/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(docId)) { return _match; }
      return `<a href="#" class="evidence-link" data-evidence-kb="${escapeHtmlAttr(kbId)}" data-evidence-path="${escapeHtmlAttr(docId)}">${text}</a>`;
    },
  );
  // Pattern 12: Bare-text da-evidence:// URLs — 匹配完整 URL，不再只匹配第一个 UUID
  // 修复：之前只匹配 da-evidence://UUID，后面的 /docId?anchor=... 被遗留成乱码
  result = result.replace(
    /da-evidence:\/\/([^\s<)\]"']+)/gi,
    (_match, urlPath: string) => {
      // 解析 URL：kbId/docId?anchor=anchorId 或 docId 或 path
      const parts = urlPath.split("?");
      const pathPart = parts[0];
      const anchorPart = parts[1]?.replace("anchor=", "");

      // 尝试匹配 kbId/docId 格式
      const uuidMatch = pathPart.match(/^([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})\/([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})$/i);
      if (uuidMatch) {
        const [, kbId, docId] = uuidMatch;
        const anchor = anchorPart || `${docId}:paragraph:0`;
        return `<sup><a href="#" class="evidence-link" data-evidence-kb="${escapeHtmlAttr(kbId)}" data-evidence-doc="${escapeHtmlAttr(docId)}" data-evidence-anchor="${escapeHtmlAttr(anchor)}">📎</a></sup>`;
      }

      // 单个 UUID（无 kbId 前缀）
      const singleUuidMatch = pathPart.match(/^([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})$/i);
      if (singleUuidMatch) {
        const docId = singleUuidMatch[1];
        const anchor = anchorPart || `${docId}:paragraph:0`;
        return `<sup><a href="#" class="evidence-link" data-evidence-doc="${escapeHtmlAttr(docId)}" data-evidence-anchor="${escapeHtmlAttr(anchor)}">📎</a></sup>`;
      }

      // 文件路径格式 kbId/path/to/file.ext
      const slashIdx = pathPart.indexOf("/");
      if (slashIdx > 0) {
        const kbId = pathPart.slice(0, slashIdx);
        const filePath = pathPart.slice(slashIdx + 1);
        return `<sup><a href="#" class="evidence-link" data-evidence-kb="${escapeHtmlAttr(kbId)}" data-evidence-path="${escapeHtmlAttr(filePath)}">📎</a></sup>`;
      }

      // 无法解析——返回原始文本
      return _match;
    },
  );
  return result;
}

interface MessageItemProps {
  message: MessageInfo;
}

export function MessageItem({ message }: MessageItemProps) {
  const isUser = message.role === "user";
  // Use the message's own isStreaming flag — supports multiple concurrent streams
  const isStreamingMsg = message.isStreaming === true;
  const [showThinking, setShowThinking] = useState(false);

  // Thinking panel: collapsed by default, user toggles manually.
  // No auto-expand during streaming — let the user decide.
  const [hoveredRef, setHoveredRef] = useState<{ id: string; name: string; rect: DOMRect } | null>(null);
  const rawHtml = useMarkdown(message.content);
  const htmlContent = useMemo(() => {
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
        "span", "div",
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
      ADD_TAGS: ["code"],
    });
  }, [rawHtml]);
  // Action bar always visible to prevent layout shift on hover
  const showActions = true;
  const { success, error: toastError } = useToast();
  const currentKbId = useUIStore((s) => s.currentKbId);
  const navigateToDoc = useUIStore((s) => s.navigateToDoc);
  const currentSessionId = useChatStore((s) => s.currentSessionId);

  /** Resolve kbId: prefer link's explicit kbId, then currentKbId, then session kbScope. */
  const resolveKbId = (linkKbId: string | undefined): string | undefined => {
    if (linkKbId) { return linkKbId; }
    if (currentKbId) { return currentKbId; }
    const { sessions } = useChatStore.getState();
    if (currentSessionId) {
      const session = sessions.find(s => s.id === currentSessionId);
      if (session?.kbScope) {
        try {
          const scope = typeof session.kbScope === 'string' ? JSON.parse(session.kbScope) : session.kbScope;
          const kbs = scope?.knowledgeBases;
          if (Array.isArray(kbs) && kbs.length > 0) { return kbs[0].kbId; }
        } catch { /* ignore */ }
      }
    }
    return undefined;
  };

  const handleCopy = () => {
    navigator.clipboard.writeText(message.content);
  };

  return (
    <div
      style={{
        display: "flex",
        gap: "var(--space-3)",
        animation: "fadeIn 0.2s ease-out",
        flexDirection: isUser ? "row-reverse" : "row",
        padding: "var(--space-3) var(--space-5)",
      }}
    >
      {/* Avatar */}
      <div
        style={{
          width: 32,
          height: 32,
          borderRadius: "var(--radius-lg)",
          flexShrink: 0,
          display: "flex",
          alignItems: "center",
          justifyContent: "center",
          fontSize: "var(--text-xs)",
          fontWeight: 700,
          background: isUser
            ? "var(--interactive)"
            : "linear-gradient(135deg, #06b6d4, #3b82f6)",
          color: "#fff",
        }}
      >
        {isUser ? "U" : "AI"}
      </div>

      {/* Content */}
      <div
        style={{
          maxWidth: isUser ? "75%" : undefined,
          minWidth: 0,
          flex: isUser ? undefined : "1 1 0%",
          display: "flex",
          flexDirection: "column",
          alignItems: isUser ? "flex-end" : "flex-start",
        }}
      >
        {isUser ? (
          <div
            style={{
              display: "inline-block",
              padding: "10px 16px",
              background: message.queueState === "queued"
                ? "var(--warning)"   /* 队列中：橙色提示用户「未立即发送」*/
                : message.queueState === "accepted"
                  ? "var(--success)"  /* 已采纳：绿色 */
                  : message.queueState === "failed"
                    ? "var(--error)" /* 注入失败：红色 */
                  : "var(--interactive)",
              color: "#fff",
              borderRadius: "18px 4px 18px 18px",
              fontSize: "var(--text-sm)",
              lineHeight: "var(--leading-relaxed)",
              whiteSpace: "pre-wrap",
              wordBreak: "break-word",
              opacity: message.queueState === "queued" ? 0.85 : 1,
            }}
          >
            {/* Extract display text from possible JSON content */}
            {(() => {
              let displayText = message.content;
              if (message.media) {
                try {
                  const parsed = JSON.parse(message.content);
                  if (parsed.text) { displayText = parsed.text; }
                } catch { /* not JSON */ }
              }
              return displayText ? <p>{displayText}</p> : null;
            })()}

            {/* 队列状态徽章 */}
            {message.queueState === "queued" && (
              <div style={{
                display: "inline-flex",
                alignItems: "center",
                gap: 4,
                marginTop: 6,
                padding: "2px 6px",
                background: "rgba(255, 255, 255, 0.2)",
                borderRadius: "var(--radius-sm)",
                fontSize: 10,
                fontWeight: 500,
              }}>
                <Loader2 size={10} style={{ animation: "spin 1s linear infinite" }} />
                队列中 · 等待当前任务到达断点
              </div>
            )}
            {message.queueState === "accepted" && (
              <div style={{
                display: "inline-flex",
                alignItems: "center",
                gap: 4,
                marginTop: 6,
                padding: "2px 6px",
                background: "rgba(255, 255, 255, 0.2)",
                borderRadius: "var(--radius-sm)",
                fontSize: 10,
                fontWeight: 500,
              }}>
                <Check size={10} />
                已采纳 · 即将开始处理
              </div>
            )}
            {message.queueState === "failed" && (
              <div style={{
                display: "inline-flex",
                alignItems: "center",
                gap: 4,
                marginTop: 6,
                padding: "2px 6px",
                background: "rgba(255, 255, 255, 0.2)",
                borderRadius: "var(--radius-sm)",
                fontSize: 10,
                fontWeight: 500,
              }}>
                <AlertCircle size={10} />
                注入失败 · 任务未接收该指令，请重新发送
              </div>
            )}

            {/* Media attachments */}
            {message.media && message.media.length > 0 && currentSessionId && (
              <MediaPreview media={message.media} sessionId={currentSessionId} />
            )}
          </div>
        ) : (
          <div style={{ display: "flex", flexDirection: "column", gap: "var(--space-2)", minWidth: 0, width: "100%" }}>
            {/* v0.9.4+: 时间线渲染（events 非空时优先使用 EventTimeline，
                否则降级到旧的并列块渲染以保持向后兼容） */}
            {message.events && message.events.length > 0 ? (
              <>
                <EventTimeline events={message.events} />
                {/* Streaming placeholder：events 都还没产生时，显示「等待启动」动画 */}
                {message.isStreaming && message.events.every((e) => e.type !== "thinking" && e.type !== "content" && e.type !== "tool_call") && (
                  <div style={{ display: "flex", alignItems: "center", gap: 8, padding: "8px 0", color: "var(--text-tertiary)", fontSize: "var(--text-sm)" }}>
                    <div style={{ display: "flex", gap: 4 }}>
                      {[0, 1, 2].map((i) => (
                        <span key={i} style={{
                          width: 6, height: 6, borderRadius: "50%", background: "var(--text-tertiary)",
                          animation: "typing 1.2s ease-in-out infinite",
                          animationDelay: `${i * 0.2}s`,
                        }} />
                      ))}
                    </div>
                    <span>等待 Agent 启动…</span>
                  </div>
                )}
                {/* Action bar (内联渲染：复制 / 重新生成 / 导出) */}
                {message.content && !message.isStreaming && (
                  <div style={{ display: "flex", gap: "var(--space-1)" }}>
                    <ActionIcon icon={<Copy size={13} />} title="复制" onClick={handleCopy} />
                    <ActionIcon icon={<RefreshCw size={13} />} title="重新生成" onClick={() => useChatStore.getState().regenerateMessage(message.id)} />
                    <ActionIcon icon={<FileDown size={13} />} title="导出报告" onClick={async () => {
                      try {
                        const reportId = message.report?.id;
                        if (reportId) {
                          window.open(api.authedUrl(`/api/reports/reports/${encodeURIComponent(reportId)}/export`), '_blank', 'noopener,noreferrer');
                        } else {
                          const blob = new Blob([message.content], { type: 'text/markdown' });
                          const url = URL.createObjectURL(blob);
                          const a = document.createElement('a');
                          a.href = url;
                          a.download = `report-${Date.now()}.md`;
                          a.click();
                          URL.revokeObjectURL(url);
                        }
                        success("报告已导出");
                      } catch {
                        toastError("导出失败");
                      }
                    }} />
                  </div>
                )}
              </>
            ) : (
              <>
            {message.runQueue && (
              <div style={{
                display: "flex",
                alignItems: "center",
                gap: 8,
                margin: "2px 0",
                padding: "6px 10px",
                border: "1px solid var(--border-primary)",
                borderRadius: "var(--radius-md)",
                background: "var(--surface-primary)",
                color: "var(--text-secondary)",
                fontSize: 12,
              }}>
                <Loader2 size={13} className="animate-spin" />
                <span>{runQueueText(message.runQueue)}</span>
              </div>
            )}
            {/* Thinking process — 和 EventTimeline 的 ThinkingEvent 统一样式 */}
            {message.thinkingContent && (
              <div
                onClick={() => setShowThinking(!showThinking)}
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
                <div style={{
                  position: "absolute", left: 0, top: 0, bottom: 0,
                  width: 3, background: "var(--event-thinking)", borderRadius: "3px 0 0 3px",
                }} />
                <div style={{
                  display: "flex", alignItems: "center", gap: 8,
                  padding: "6px 10px 6px 14px",
                  cursor: "pointer",
                }}>
                  <Brain size={13} strokeWidth={1.75} color="var(--text-secondary)" />
                  <span style={{
                    fontFamily: "var(--font-mono)", fontWeight: 500, fontSize: 12,
                    color: "var(--text-primary)",
                  }}>thinking</span>
                  <span style={{ color: "var(--text-tertiary)", fontSize: 10 }}>
                    {message.thinkingContent.length} 字符
                  </span>
                  <ChevronDown size={11} strokeWidth={2} style={{
                    color: "var(--text-tertiary)",
                    transition: "transform 150ms ease",
                    transform: showThinking ? "rotate(180deg)" : "rotate(0)",
                    marginLeft: "auto",
                  }} />
                </div>
                {showThinking && (
                  <div style={{
                    padding: "0 10px 10px 14px",
                    borderTop: "1px solid var(--border-primary)",
                    fontFamily: "var(--font-mono)",
                    fontSize: 11,
                    color: "var(--text-secondary)",
                  }}>
                    <pre style={{
                      margin: "8px 0 0 0", whiteSpace: "pre-wrap", wordBreak: "break-word",
                      padding: 8, background: "var(--bg-secondary)",
                      borderRadius: "var(--radius-sm)",
                      maxHeight: 400, overflow: "auto",
                    }}>
                      {message.thinkingContent}
                    </pre>
                  </div>
                )}
              </div>
            )}

            {/* Tool calls (top) */}
            {message.toolCalls && message.toolCalls.length > 0 && (
              <div style={{ display: "flex", flexDirection: "column", gap: 6, minWidth: 0 }}>
                {message.toolCalls.map((tc) => (
                  <ToolCallCard key={tc.id} toolCall={tc} />
                ))}
              </div>
            )}

            {/* Pushed content / thinking process (middle) */}
            {/* Always show pushed content cards when available — they provide structured UI (collapse, copy, etc.) */}
            {message.pushedContents && message.pushedContents.length > 0 && (
              <div style={{ display: "flex", flexDirection: "column", gap: 6 }}>
                {message.pushedContents.map((pc, idx) => (
                  <PushContentCard key={idx} item={pc} />
                ))}
              </div>
            )}

            {/* Message content — report or normal markdown (bottom) */}
            {message.report ? (
              <div style={{ display: "flex", flexDirection: "column", gap: "var(--space-2)" }}>
                {/* Report badge */}
                <div style={{
                  display: "inline-flex",
                  alignItems: "center",
                  gap: "var(--space-1)",
                  padding: "2px 8px",
                  background: "linear-gradient(135deg, #3b82f6, #06b6d4)",
                  borderRadius: "var(--radius-md)",
                  fontSize: "var(--text-xs)",
                  color: "#fff",
                  fontWeight: 600,
                  width: "fit-content",
                }}>
                  <FileText size={12} />
                  {message.report.title}
                </div>
                {/* Full report content rendered as markdown */}
                <div
                  style={{
                    background: "var(--surface-primary)",
                    border: "1px solid var(--border-primary)",
                    borderRadius: "4px 18px 18px 18px",
                    padding: "var(--space-3) var(--space-4)",
                  }}
                >
                  <div
                    className="markdown-content"
                    style={{ fontSize: "var(--text-sm)", lineHeight: "var(--leading-relaxed)" }}
                    dangerouslySetInnerHTML={{ __html: htmlContent }}
                    onClick={(e) => {
                      const target = e.target as HTMLElement;
                      // Handle evidence preview links (with anchor)
                      const evidenceEl = target.closest<HTMLElement>('[data-evidence-anchor]');
                      if (evidenceEl) {
                        e.preventDefault();
                        const { evidenceKb, evidenceDoc, evidenceAnchor } = evidenceEl.dataset;
                        useEvidencePreviewStore.getState().openPreview(evidenceAnchor!, evidenceKb!, evidenceDoc!);
                        return;
                      }
                      // Handle docId-only evidence links (no anchor/kbId)
                      const docEl = target.closest<HTMLElement>('[data-evidence-doc]:not([data-evidence-anchor])');
                      if (docEl) {
                        e.preventDefault();
                        const docId = docEl.dataset.evidenceDoc!;
                        const kbId = resolveKbId(docEl.dataset.evidenceKb);
                        if (kbId) {
                          useEvidencePreviewStore.getState().openDocumentPreview(kbId, docId);
                        }
                        return;
                      }
                      const docRef = target.closest<HTMLElement>('[data-doc-id]');
                      if (docRef && currentKbId) {
                        useEvidencePreviewStore.getState().openDocumentPreview(currentKbId, docRef.dataset.docId!);
                        return;
                      }
                      const namedRef = target.closest<HTMLElement>('[data-doc-ref]');
                      if (namedRef && currentKbId) {
                        navigateToDoc(currentKbId, "");
                      }
                    }}
                  />
                </div>
                {/* Report actions: download + view in report page */}
                <div style={{ display: "flex", gap: "var(--space-2)", flexWrap: "wrap" }}>
                  <button
                    onClick={async () => {
                      try {
                        const blob = new Blob([message.content], { type: 'text/markdown' });
                        const url = URL.createObjectURL(blob);
                        const a = document.createElement('a');
                        a.href = url;
                        a.download = `${message.report?.title || 'report'}.md`;
                        a.click();
                        URL.revokeObjectURL(url);
                        success("报告已下载");
                      } catch {
                        toastError("下载失败");
                      }
                    }}
                    style={{
                      display: "flex",
                      alignItems: "center",
                      gap: "var(--space-1)",
                      padding: "4px 12px",
                      background: "var(--bg-hover)",
                      color: "var(--text-secondary)",
                      fontSize: "var(--text-xs)",
                      fontWeight: 500,
                      borderRadius: "var(--radius-md)",
                      border: "1px solid var(--border-primary)",
                      cursor: "pointer",
                      transition: "background var(--transition-fast)",
                    }}
                  >
                    <FileDown size={12} />
                    下载报告
                  </button>
                  {message.report?.id && (
                    <button
                      onClick={() => { window.location.hash = "#/reports"; }}
                      style={{
                        display: "flex",
                        alignItems: "center",
                        gap: "var(--space-1)",
                        padding: "4px 12px",
                        background: "var(--bg-hover)",
                        color: "var(--text-secondary)",
                        fontSize: "var(--text-xs)",
                        fontWeight: 500,
                        borderRadius: "var(--radius-md)",
                        border: "1px solid var(--border-primary)",
                        cursor: "pointer",
                        transition: "background var(--transition-fast)",
                      }}
                    >
                      <ExternalLink size={12} />
                      查看报告页
                    </button>
                  )}
                </div>
              </div>
            ) : message.content ? (
              <div
                style={{
                  background: "var(--surface-primary)",
                  border: "1px solid var(--border-primary)",
                  borderRadius: "4px 18px 18px 18px",
                  padding: "var(--space-3) var(--space-4)",
                }}
              >
                <div
                  className="markdown-content"
                  style={{ fontSize: "var(--text-sm)", lineHeight: "var(--leading-relaxed)", position: "relative" }}
                  dangerouslySetInnerHTML={{ __html: htmlContent }}
                  onClick={(e) => {
                    const target = e.target as HTMLElement;
                    // Handle evidence preview links (with anchor)
                    const evidenceEl = target.closest<HTMLElement>('[data-evidence-anchor]');
                    if (evidenceEl) {
                      e.preventDefault();
                      const { evidenceKb, evidenceDoc, evidenceAnchor } = evidenceEl.dataset;
                      useEvidencePreviewStore.getState().openPreview(evidenceAnchor!, evidenceKb!, evidenceDoc!);
                      return;
                    }
                    // Handle docId-only evidence links (no anchor/kbId)
                    const docEl = target.closest<HTMLElement>('[data-evidence-doc]:not([data-evidence-anchor])');
                    if (docEl) {
                      e.preventDefault();
                      const docId = docEl.dataset.evidenceDoc!;
                      const kbId = resolveKbId(docEl.dataset.evidenceKb);
                      if (kbId) {
                        useEvidencePreviewStore.getState().openDocumentPreview(kbId, docId);
                      }
                      return;
                    }
                    // Handle clicks on document reference links
                    const docRef = target.closest<HTMLElement>('[data-doc-id]');
                    if (docRef && currentKbId) {
                      useEvidencePreviewStore.getState().openDocumentPreview(currentKbId, docRef.dataset.docId!);
                      return;
                    }
                    // Handle simple doc name references (no docId, just navigate to KB)
                    const namedRef = target.closest<HTMLElement>('[data-doc-ref]');
                    if (namedRef && currentKbId) {
                      navigateToDoc(currentKbId, "");
                    }
                  }}
                  onMouseOver={(e) => {
                    const target = e.target as HTMLElement;
                    const docRef = target.closest<HTMLElement>('[data-doc-id]');
                    if (docRef) {
                      const rect = docRef.getBoundingClientRect();
                      setHoveredRef({
                        id: docRef.dataset.docId || "",
                        name: docRef.textContent || "",
                        rect,
                      });
                    } else {
                      const namedRef = target.closest<HTMLElement>('[data-doc-ref]');
                      if (namedRef) {
                        const rect = namedRef.getBoundingClientRect();
                        setHoveredRef({
                          id: "",
                          name: namedRef.textContent || "",
                          rect,
                        });
                      }
                    }
                  }}
                  onMouseOut={(e) => {
                    const target = e.target as HTMLElement;
                    const docRef = target.closest<HTMLElement>('[data-doc-id],[data-doc-ref]');
                    if (!docRef) {
                      setHoveredRef(null);
                    }
                  }}
                />
                {/* Hover preview popover for document references */}
                {hoveredRef && (
                  <div
                    style={{
                      position: "fixed",
                      left: hoveredRef.rect.left,
                      top: hoveredRef.rect.bottom + 4,
                      minWidth: 200,
                      maxWidth: 320,
                      padding: "8px 12px",
                      background: "var(--surface-primary)",
                      border: "1px solid var(--border-primary)",
                      borderRadius: "var(--radius-md)",
                      boxShadow: "var(--shadow-lg)",
                      zIndex: 9999,
                      fontSize: "var(--text-xs)",
                      color: "var(--text-primary)",
                      pointerEvents: "none",
                    }}
                  >
                    <div style={{ fontWeight: 600, marginBottom: 4 }}>
                      {hoveredRef.name || hoveredRef.id}
                    </div>
                    <div style={{ color: "var(--text-tertiary)" }}>
                      {hoveredRef.id ? `文档 ID: ${hoveredRef.id.substring(0, 8)}...` : "文档引用"}
                    </div>
                  </div>
                )}
                {/* Traceability links extracted from content */}
                {message.content && (
                  <TraceabilityExtractor content={message.content} />
                )}
              </div>
            ) : null}

            {/* Streaming placeholder */}
            {!message.content && message.isStreaming && (
              <div
                style={{
                  background: "var(--surface-primary)",
                  border: "1px solid var(--border-primary)",
                  borderRadius: "4px 18px 18px 18px",
                  padding: "var(--space-3) var(--space-4)",
                  display: "flex",
                  alignItems: "center",
                  gap: "var(--space-2)",
                }}
              >
                <div
                  style={{
                    display: "flex",
                    gap: 4,
                    alignItems: "center",
                  }}
                >
                  {[0, 1, 2].map((i) => (
                    <span
                      key={i}
                      style={{
                        width: 6,
                        height: 6,
                        borderRadius: "50%",
                        background: "var(--text-tertiary)",
                        animation: "typing 1.2s ease-in-out infinite",
                        animationDelay: `${i * 0.2}s`,
                      }}
                    />
                  ))}
                </div>
                <span style={{ fontSize: "var(--text-sm)", color: "var(--text-tertiary)" }}>
                  思考中...
                </span>
              </div>
            )}

            {/* AI message action bar */}
            {message.content && !message.isStreaming && (
              <div
                style={{
                  display: "flex",
                  gap: "var(--space-1)",
                }}
              >
                <ActionIcon icon={<Copy size={13} />} title="复制" onClick={handleCopy} />
                <ActionIcon icon={<RefreshCw size={13} />} title="重新生成" onClick={() => useChatStore.getState().regenerateMessage(message.id)} />
                <ActionIcon icon={<FileDown size={13} />} title="导出报告" onClick={async () => {
                  try {
                    const reportId = message.report?.id;
                    if (reportId) {
                      window.open(api.authedUrl(`/api/reports/reports/${encodeURIComponent(reportId)}/export`), '_blank', 'noopener,noreferrer');
                    } else {
                      const blob = new Blob([message.content], { type: 'text/markdown' });
                      const url = URL.createObjectURL(blob);
                      const a = document.createElement('a');
                      a.href = url;
                      a.download = `report-${Date.now()}.md`;
                      a.click();
                      URL.revokeObjectURL(url);
                    }
                    success("报告已导出");
                  } catch {
                    toastError("导出失败");
                  }
                }} />
              </div>
            )}
              </>
            )}
            {message.interruptedByUser && (
              <div
                role="status"
                data-testid="interrupted-notice"
                style={{
                  display: "flex",
                  alignItems: "center",
                  gap: "var(--space-2)",
                  padding: "6px var(--space-3)",
                  marginTop: "var(--space-1)",
                  fontSize: "var(--text-xs)",
                  color: "var(--warning)",
                  background: "var(--warning-light)",
                  border: "1px solid var(--warning)",
                  borderRadius: "var(--radius-lg)",
                  width: "fit-content",
                }}
              >
                <StopCircle size={13} style={{ flexShrink: 0 }} />
                <span>已手动中止任务</span>
              </div>
            )}
          </div>
        )}

        {/* Timestamp */}
        <div
          style={{
            fontSize: 10,
            color: "var(--text-tertiary)",
            marginTop: 4,
          }}
        >
          {new Date(message.createdAt).toLocaleTimeString("zh-CN", {
            hour: "2-digit",
            minute: "2-digit",
          })}
        </div>
      </div>
    </div>
  );
}

function ActionIcon({
  icon,
  title,
  onClick,
}: {
  icon: React.ReactNode;
  title: string;
  onClick: () => void;
}) {
  return (
    <button
      onClick={onClick}
      title={title}
      style={{
        width: 28,
        height: 28,
        display: "flex",
        alignItems: "center",
        justifyContent: "center",
        border: "none",
        borderRadius: "var(--radius-md)",
        background: "transparent",
        color: "var(--text-tertiary)",
        cursor: "pointer",
        transition: "all var(--transition-fast)",
      }}
      onMouseEnter={(e) => {
        e.currentTarget.style.background = "var(--bg-tertiary)";
        e.currentTarget.style.color = "var(--text-secondary)";
      }}
      onMouseLeave={(e) => {
        e.currentTarget.style.background = "transparent";
        e.currentTarget.style.color = "var(--text-tertiary)";
      }}
    >
      {icon}
    </button>
  );
}

function TraceabilityExtractor({ content }: { content: string }) {
  const navigateToDoc = useUIStore((s) => s.navigateToDoc);
  const currentKbId = useUIStore((s) => s.currentKbId);

  // Match patterns like [📄 第3.2条→] or [📄 来源→]
  const pattern = /\[📄\s*(.+?)→\]/g;
  const matches: { full: string; label: string }[] = [];
  let match;
  while ((match = pattern.exec(content)) !== null) {
    matches.push({ full: match[0], label: match[1] });
  }
  if (matches.length === 0) { return null; }
  return (
    <div style={{ display: "flex", flexWrap: "wrap", gap: "var(--space-1)", marginTop: "var(--space-1)" }}>
      {matches.map((m) => (
        <span key={m.label} onClick={() => { if (currentKbId) { navigateToDoc(currentKbId, ""); } }} style={{ cursor: "pointer" }}>
          <TraceabilityLink label={m.label} confidence="confirmed" />
        </span>
      ))}
    </div>
  );
}
