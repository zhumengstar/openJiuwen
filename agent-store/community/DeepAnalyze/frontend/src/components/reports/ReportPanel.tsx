// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 编码规范：空值判断统一使用严格等值；为单语句分支补充花括号

// =============================================================================
// DeepAnalyze - ReportPanel Component
// Reports (pushed content grouped by KB), Timeline, and Knowledge Graph
// =============================================================================

import { useState, useEffect, useMemo } from "react";
import { api } from "../../api/client";
import { useMarkdown } from "../../hooks/useMarkdown";
import { useUIStore } from "../../store/ui";
import { useEvidencePreviewStore } from "../../store/evidencePreview";
import { useChatStore } from "../../store/chat";
import type { ReportDetail, TimelineEvent, GraphNode, GraphEdge, PushedContentGroup } from "../../types/index";
import { ReportExport } from "./ReportExport";
import { ReportGraph } from "./ReportGraph";
import {
  Loader2,
  ChevronLeft,
  ChevronDown,
  ChevronRight,
  FileText,
  Clock,
  Network,
  FileDown,
  ExternalLink,
} from "lucide-react";

type SubTab = "reports" | "timeline" | "graph";

export function ReportPanel() {
  // Get kbId from Zustand store (set when user selects a knowledge base)
  const kbId = useUIStore((s) => s.currentKbId) ?? "";
  const resolvedTheme = useUIStore((s) => s.resolvedTheme);
  const [activeSubTab, setActiveSubTab] = useState<SubTab>("reports");

  // Pushed content grouped by KB
  const [pushedGroups, setPushedGroups] = useState<PushedContentGroup[]>([]);
  const [expandedGroups, setExpandedGroups] = useState<Set<string>>(new Set());

  // Timeline & Graph
  const [selectedReport, setSelectedReport] = useState<ReportDetail | null>(null);
  const [timeline, setTimeline] = useState<TimelineEvent[]>([]);
  const [graphNodes, setGraphNodes] = useState<GraphNode[]>([]);
  const [graphEdges, setGraphEdges] = useState<GraphEdge[]>([]);
  const [loading, setLoading] = useState(false);
  const [exportingReportId, setExportingReportId] = useState<string | null>(null);
  const [exportingReportTitle, setExportingReportTitle] = useState("");

  // 页面按当前知识库过滤，名称用于告诉用户看的是哪个库
  const [kbName, setKbName] = useState("");
  useEffect(() => {
    setKbName("");
    if (!kbId) { return; }
    let cancelled = false;
    api.listKnowledgeBases()
      .then((kbs) => {
        if (!cancelled) { setKbName(kbs.find((kb) => kb.id === kbId)?.name ?? ""); }
      })
      .catch(() => {});
    return () => { cancelled = true; };
  }, [kbId]);

  // Load data when kb changes
  useEffect(() => {
    // 启动时当前库会被 App 纠正一次，先发的请求可能后返回，过期结果不能覆盖当前库的数据
    let cancelled = false;
    setLoading(true);
    if (kbId) {
      // KB selected: load KB-specific data
      Promise.all([
        api.getPushedByKb(kbId).catch(() => ({ groups: [] })),
        api.getTimeline(kbId).catch(() => ({ events: [] })),
        api.getGraph(kbId).catch(() => ({ nodes: [], edges: [], stats: { nodeCount: 0, edgeCount: 0 } })),
      ]).then(([pushedData, timelineData, graphData]) => {
        if (cancelled) { return; }
        setPushedGroups(pushedData.groups ?? []);
        // Auto-expand the selected KB's group
        if (kbId) {
          setExpandedGroups(new Set([kbId, "__none__"]));
        }
        setTimeline(timelineData.events ?? []);
        setGraphNodes(graphData.nodes ?? []);
        setGraphEdges(graphData.edges ?? []);
        setLoading(false);
      });
    } else {
      // No KB selected: load all pushed content
      api.getPushedByKb().then((pushedData) => {
        if (cancelled) { return; }
        setPushedGroups(pushedData.groups ?? []);
        // Auto-expand all groups when no KB is selected
        const allGroupIds = (pushedData.groups ?? []).map((g: PushedContentGroup) => g.kbId);
        setExpandedGroups(new Set(allGroupIds));
        setTimeline([]);
        setGraphNodes([]);
        setGraphEdges([]);
        setLoading(false);
      }).catch(() => {
        if (cancelled) { return; }
        setPushedGroups([]);
        setTimeline([]);
        setGraphNodes([]);
        setGraphEdges([]);
        setLoading(false);
      });
    }
    return () => { cancelled = true; };
  }, [kbId]);

  // Toggle group expand/collapse
  const toggleGroup = (groupId: string) => {
    setExpandedGroups((prev) => {
      const next = new Set(prev);
      if (next.has(groupId)) {
        next.delete(groupId);
      } else {
        next.add(groupId);
      }
      return next;
    });
  };

  // Navigate to session
  const navigateToSession = (sessionId: string) => {
    useChatStore.getState().selectSession(sessionId);
    window.location.hash = "#/sessions/" + sessionId;
  };

  // When no KB is selected and user is on timeline or graph tab, show a prompt
  const showKbPrompt = !kbId && (activeSubTab === "timeline" || activeSubTab === "graph");

  return (
    <div style={{
      height: "100%",
      display: "flex",
      flexDirection: "column",
      background: "var(--bg-primary)",
    }}>
      {/* Sub-tab navigation */}
      <div style={{
        flexShrink: 0,
        borderBottom: "1px solid var(--border-primary)",
        padding: "var(--space-2) var(--space-4)",
        background: "var(--bg-secondary)",
        display: "flex",
        alignItems: "center",
        justifyContent: "space-between",
      }}>
        <div style={{ display: "flex", alignItems: "center", gap: "var(--space-1)", flexShrink: 0 }}>
          {[
            { id: "reports" as const, label: "推送内容", Icon: FileText },
            { id: "timeline" as const, label: "时间线", Icon: Clock },
            { id: "graph" as const, label: "关系图", Icon: Network },
          ].map((tab) => (
            <button
              key={tab.id}
              onClick={() => setActiveSubTab(tab.id)}
              style={{
                display: "flex",
                alignItems: "center",
                gap: "var(--space-1)",
                padding: "6px 12px",
                fontSize: "var(--text-xs)",
                fontWeight: "var(--font-medium)",
                borderRadius: "var(--radius-md)",
                cursor: "pointer",
                transition: "all var(--transition-fast)",
                border: "none",
                background: activeSubTab === tab.id ? "var(--interactive)" : "transparent",
                color: activeSubTab === tab.id ? "#fff" : "var(--text-tertiary)",
              }}
              onMouseEnter={(e) => {
                if (activeSubTab !== tab.id) { e.currentTarget.style.color = "var(--text-secondary)"; }
              }}
              onMouseLeave={(e) => {
                if (activeSubTab !== tab.id) { e.currentTarget.style.color = "var(--text-tertiary)"; }
              }}
            >
              <tab.Icon size={14} />
              {tab.label}
            </button>
          ))}
        </div>
        {kbName && (
          <span
            data-testid="report-current-kb"
            title={kbName}
            style={{
              minWidth: 0,
              marginLeft: "var(--space-3)",
              overflow: "hidden",
              textOverflow: "ellipsis",
              whiteSpace: "nowrap",
              fontSize: "var(--text-xs)",
              color: "var(--text-tertiary)",
            }}
          >
            当前知识库：{kbName}
          </span>
        )}
      </div>

      {/* Content */}
      <div style={{ flex: 1, overflow: "hidden" }}>
        {loading ? (
          <div style={{
            height: "100%",
            display: "flex",
            alignItems: "center",
            justifyContent: "center",
            color: "var(--text-tertiary)",
            gap: "var(--space-2)",
          }}>
            <Loader2 size={20} style={{ animation: "spin 1s linear infinite" }} />
            加载中...
          </div>
        ) : selectedReport ? (
          <ReportDetailPanel report={selectedReport} kbId={kbId} onBack={() => setSelectedReport(null)} onExport={(id, title) => { setExportingReportId(id); setExportingReportTitle(title); }} />
        ) : activeSubTab === "reports" ? (
          /* Pushed content grouped by KB */
          <div style={{
            height: "100%",
            overflowY: "auto",
            padding: "var(--space-4)",
            display: "flex",
            flexDirection: "column",
            gap: "var(--space-2)",
          }}>
            {pushedGroups.length === 0 ? (
              <div style={{
                textAlign: "center",
                padding: "48px 0",
                color: "var(--text-tertiary)",
              }}>
                <p>{kbName ? `知识库「${kbName}」下暂无推送内容` : "暂无推送内容"}</p>
                <p style={{ fontSize: "var(--text-xs)", marginTop: "var(--space-1)" }}>
                  在对话中 Agent 推送的内容将按知识库分组显示在这里
                </p>
              </div>
            ) : (
              pushedGroups.map((group) => {
                const isExpanded = expandedGroups.has(group.kbId);
                const isCurrentKb = group.kbId === kbId;
                return (
                  <div key={group.kbId} style={{
                    border: "1px solid var(--border-primary)",
                    borderRadius: "var(--radius-lg)",
                    overflow: "hidden",
                    borderColor: isCurrentKb ? "var(--interactive-light)" : "var(--border-primary)",
                  }}>
                    {/* Group header */}
                    <div
                      onClick={() => toggleGroup(group.kbId)}
                      style={{
                        display: "flex",
                        alignItems: "center",
                        gap: "var(--space-2)",
                        padding: "var(--space-3) var(--space-4)",
                        background: "var(--bg-secondary)",
                        cursor: "pointer",
                        userSelect: "none",
                        transition: "background var(--transition-fast)",
                      }}
                      onMouseEnter={(e) => { e.currentTarget.style.background = "var(--bg-hover)"; }}
                      onMouseLeave={(e) => { e.currentTarget.style.background = "var(--bg-secondary)"; }}
                    >
                      {isExpanded ? (
                        <ChevronDown size={16} style={{ color: "var(--text-tertiary)", flexShrink: 0 }} />
                      ) : (
                        <ChevronRight size={16} style={{ color: "var(--text-tertiary)", flexShrink: 0 }} />
                      )}
                      <span style={{
                        fontSize: "var(--text-sm)",
                        fontWeight: "var(--font-semibold)",
                        color: "var(--text-primary)",
                        flex: 1,
                      }}>
                        {group.kbName}
                      </span>
                      <span style={{
                        fontSize: "var(--text-xs)",
                        color: "var(--text-tertiary)",
                        background: "var(--bg-primary)",
                        padding: "2px 8px",
                        borderRadius: "var(--radius-full)",
                      }}>
                        {group.items?.length ?? 0}
                      </span>
                    </div>

                    {/* Group items */}
                    {isExpanded && (
                      <div style={{
                        display: "flex",
                        flexDirection: "column",
                        borderTop: "1px solid var(--border-primary)",
                      }}>
                        {group.items.map((item, idx) => (
                          <div
                            key={`${item.messageId}-${idx}`}
                            onClick={() => navigateToSession(item.sessionId)}
                            style={{
                              display: "flex",
                              alignItems: "flex-start",
                              gap: "var(--space-3)",
                              padding: "var(--space-3) var(--space-4)",
                              cursor: "pointer",
                              borderBottom: idx < (group.items?.length ?? 0) - 1 ? "1px solid var(--border-primary)" : "none",
                              transition: "background var(--transition-fast)",
                            }}
                            onMouseEnter={(e) => { e.currentTarget.style.background = "var(--bg-hover)"; }}
                            onMouseLeave={(e) => { e.currentTarget.style.background = "transparent"; }}
                          >
                            <div style={{ flex: 1, minWidth: 0 }}>
                              <p style={{
                                fontSize: "var(--text-sm)",
                                color: "var(--text-primary)",
                                fontWeight: "var(--font-medium)",
                                margin: 0,
                                overflow: "hidden",
                                textOverflow: "ellipsis",
                                whiteSpace: "nowrap",
                              }}>
                                {item.pushedContent.title}
                              </p>
                              <div style={{
                                display: "flex",
                                alignItems: "center",
                                gap: "var(--space-2)",
                                marginTop: "var(--space-1)",
                                fontSize: "var(--text-xs)",
                                color: "var(--text-tertiary)",
                                flexWrap: "wrap",
                              }}>
                                <span>{new Date(item.createdAt).toLocaleDateString("zh-CN")}</span>
                                <span style={{ color: "var(--text-quaternary)" }}>|</span>
                                <span style={{ overflow: "hidden", textOverflow: "ellipsis", whiteSpace: "nowrap", maxWidth: 200 }}>
                                  {item.sessionTitle}
                                </span>
                                {item.pushedContent.dataLength !== null && item.pushedContent.dataLength !== undefined && (
                                  <>
                                    <span style={{ color: "var(--text-quaternary)" }}>|</span>
                                    <span>{item.pushedContent.dataLength.toLocaleString()} chars</span>
                                  </>
                                )}
                                {item.pushedContent.format && (
                                  <>
                                    <span style={{ color: "var(--text-quaternary)" }}>|</span>
                                    <span>{item.pushedContent.format}</span>
                                  </>
                                )}
                              </div>
                            </div>
                            <ExternalLink size={14} style={{ color: "var(--text-quaternary)", flexShrink: 0, marginTop: 2 }} />
                          </div>
                        ))}
                      </div>
                    )}
                  </div>
                );
              })
            )}
          </div>
        ) : activeSubTab === "timeline" ? (
          <div style={{ height: "100%", overflowY: "auto", padding: "var(--space-4)" }}>
            {showKbPrompt ? (
              <div style={{
                height: "100%",
                display: "flex",
                alignItems: "center",
                justifyContent: "center",
                color: "var(--text-tertiary)",
              }}>
                <p>请先在知识库标签页中选择一个知识库以查看时间线</p>
              </div>
            ) : timeline.length === 0 ? (
              <div style={{
                textAlign: "center",
                padding: "48px 0",
                color: "var(--text-tertiary)",
              }}>
                暂无时间线数据
              </div>
            ) : (
              <div style={{ position: "relative", paddingLeft: "var(--space-6)" }}>
                <div style={{
                  position: "absolute",
                  left: 8,
                  top: 0,
                  bottom: 0,
                  width: 1,
                  background: "var(--border-primary)",
                }} />
                {timeline.map((event) => (
                  <div key={event.date} style={{ position: "relative", paddingBottom: "var(--space-6)" }}>
                    <div style={{
                      position: "absolute",
                      left: -18,
                      width: 12,
                      height: 12,
                      borderRadius: "var(--radius-full)",
                      background: "var(--interactive)",
                      border: "2px solid var(--bg-primary)",
                    }} />
                    <div style={{
                      padding: "var(--space-3) var(--space-4)",
                      background: "var(--bg-secondary)",
                      border: "1px solid var(--border-primary)",
                      borderRadius: "var(--radius-lg)",
                    }}>
                      <div style={{
                        fontSize: "var(--text-xs)",
                        color: "var(--interactive)",
                        fontWeight: "var(--font-medium)",
                        marginBottom: "var(--space-1)",
                      }}>
                        {event.date}
                      </div>
                      <p style={{
                        fontSize: "var(--text-sm)",
                        color: "var(--text-primary)",
                        fontWeight: "var(--font-medium)",
                        margin: 0,
                      }}>
                        {event.title}
                      </p>
                      <p style={{
                        fontSize: "var(--text-sm)",
                        color: "var(--text-secondary)",
                        marginTop: "var(--space-1)",
                        margin: 0,
                      }}>
                        {event.description}
                      </p>
                      <p style={{
                        fontSize: "var(--text-xs)",
                        color: "var(--text-tertiary)",
                        marginTop: "var(--space-2)",
                        margin: 0,
                      }}>
                        来源: {event.sourceTitle}
                      </p>
                    </div>
                  </div>
                ))}
              </div>
            )}
          </div>
        ) : showKbPrompt ? (
          <div style={{
            height: "100%",
            display: "flex",
            alignItems: "center",
            justifyContent: "center",
            color: "var(--text-tertiary)",
          }}>
            <p>请先在知识库标签页中选择一个知识库以查看关系图</p>
          </div>
        ) : (
          /* Graph */
          <ReportGraph nodes={graphNodes} edges={graphEdges} isDark={resolvedTheme === "dark"} />
        )}
      </div>

      {exportingReportId && (
        <ReportExport
          reportId={exportingReportId}
          reportTitle={exportingReportTitle}
          onClose={() => setExportingReportId(null)}
        />
      )}
    </div>
  );
}

// Report Detail View (kept for evidence link rendering used elsewhere)
function escapeHtmlAttr(s: string): string {
  return s.replace(/&/g, "&amp;").replace(/"/g, "&quot;").replace(/</g, "&lt;").replace(/>/g, "&gt;");
}

function processReportEvidenceLinks(html: string): string {
  // Pattern 1: da-evidence:// protocol (raw markdown)
  let result = html.replace(
    /\[([^\]]+)\]\(da-evidence:\/\/([^/]+)\/([^?)]+)\?anchor=([^)]+)\)/g,
    (_match, text: string, kbId: string, docId: string, anchorId: string) =>
      `<a href="#" class="evidence-link" data-evidence-kb="${escapeHtmlAttr(kbId)}" data-evidence-doc="${escapeHtmlAttr(docId)}" data-evidence-anchor="${escapeHtmlAttr(anchorId)}">${escapeHtmlAttr(text)}</a>`,
  );
  // Pattern 2: da-evidence:// protocol (HTML <a> tag)
  result = result.replace(
    /<a\s+href="da-evidence:\/\/([^/]+)\/([^?"]+)\?anchor=([^"]+)"[^>]*>([\s\S]*?)<\/a>/g,
    (_match, kbId: string, docId: string, anchorId: string, text: string) =>
      `<a href="#" class="evidence-link" data-evidence-kb="${escapeHtmlAttr(kbId)}" data-evidence-doc="${escapeHtmlAttr(docId)}" data-evidence-anchor="${escapeHtmlAttr(anchorId)}">${text}</a>`,
  );
  // Pattern 3: da-evidence:// without anchor (raw markdown)
  result = result.replace(
    /\[([^\]]+)\]\(da-evidence:\/\/([^/]+)\/([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})\)/gi,
    (_match, text: string, kbId: string, docId: string) =>
      `<a href="#" class="evidence-link" data-evidence-kb="${escapeHtmlAttr(kbId)}" data-evidence-doc="${escapeHtmlAttr(docId)}">${escapeHtmlAttr(text)}</a>`,
  );
  // Pattern 4: da-evidence:// without anchor (HTML <a> tag)
  result = result.replace(
    /<a\s+href="da-evidence:\/\/([^/]+)\/([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})"[^>]*>([\s\S]*?)<\/a>/gi,
    (_match, kbId: string, docId: string, text: string) =>
      `<a href="#" class="evidence-link" data-evidence-kb="${escapeHtmlAttr(kbId)}" data-evidence-doc="${escapeHtmlAttr(docId)}">${text}</a>`,
  );
  // Pattern 5: Plain UUID docId (raw markdown)
  result = result.replace(
    /\[([^\]]+)\]\(([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})\)/gi,
    (_match, text: string, docId: string) =>
      `<a href="#" class="evidence-link" data-evidence-doc="${escapeHtmlAttr(docId)}">${escapeHtmlAttr(text)}</a>`,
  );
  // Pattern 6: Plain UUID docId (HTML <a> tag)
  result = result.replace(
    /<a\s+href="([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})"([^>]*)>([\s\S]*?)<\/a>/gi,
    (_match, docId: string, attrs: string, text: string) =>
      `<a href="#" class="evidence-link" data-evidence-doc="${escapeHtmlAttr(docId)}"${attrs}>${text}</a>`,
  );
  // Pattern 7: Bare bracket [da-evidence://kbId/docId] or [da-evidence://kbId/docId?anchor=anchorId]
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
  // Pattern 11: Bare-text da-evidence:// URLs — LLM sometimes writes these as plain text
  // instead of proper [text](url) markdown links. Convert to clickable 📎 evidence links.
  // Handles: da-evidence://{docId}#{anchor} and da-evidence://{docId} (no anchor).
  // When no anchor is specified, defaults to {docId}:paragraph:0 for better precision.
  // The EvidencePreviewPanel gracefully falls back to document preview if the anchor 404s.
  result = result.replace(
    /da-evidence:\/\/([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})(?:#([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}:[a-z]+:\d+))?/gi,
    (_match, docId: string, anchorId?: string) => {
      const effectiveAnchor = anchorId || `${docId}:paragraph:0`;
      return `<sup><a href="#" class="evidence-link" data-evidence-doc="${escapeHtmlAttr(docId)}" data-evidence-anchor="${escapeHtmlAttr(effectiveAnchor)}">📎</a></sup>`;
    },
  );
  return result;
}

function ReportDetailPanel({ report, kbId, onBack, onExport }: { report: ReportDetail; kbId: string; onBack: () => void; onExport: (id: string, title: string) => void }) {
  const rawHtml = useMarkdown(report.content);
  const htmlContent = useMemo(() => processReportEvidenceLinks(rawHtml), [rawHtml]);
  const navigateToWikiPage = useUIStore((s) => s.navigateToWikiPage);

  return (
    <div style={{ height: "100%", overflowY: "auto" }}>
      <div style={{
        position: "sticky",
        top: 0,
        background: "var(--bg-secondary)",
        borderBottom: "1px solid var(--border-primary)",
        padding: "var(--space-3) var(--space-6)",
        display: "flex",
        alignItems: "center",
        gap: "var(--space-3)",
        zIndex: 10,
      }}>
        <button
          onClick={onBack}
          style={{
            background: "transparent",
            border: "none",
            cursor: "pointer",
            color: "var(--text-tertiary)",
            padding: 0,
            display: "flex",
            transition: "color var(--transition-fast)",
          }}
          onMouseEnter={(e) => { e.currentTarget.style.color = "var(--text-primary)"; }}
          onMouseLeave={(e) => { e.currentTarget.style.color = "var(--text-tertiary)"; }}
        >
          <ChevronLeft size={20} />
        </button>
        <button
          onClick={() => onExport(report.id, report.title)}
          style={{
            display: "flex",
            alignItems: "center",
            gap: "var(--space-1)",
            padding: "4px 10px",
            fontSize: "var(--text-xs)",
            fontWeight: "var(--font-medium)",
            borderRadius: "var(--radius-md)",
            cursor: "pointer",
            border: "1px solid var(--border-primary)",
            background: "transparent",
            color: "var(--text-secondary)",
            transition: "all var(--transition-fast)",
          }}
          onMouseEnter={(e) => { e.currentTarget.style.borderColor = "var(--interactive)"; e.currentTarget.style.color = "var(--interactive)"; }}
          onMouseLeave={(e) => { e.currentTarget.style.borderColor = "var(--border-primary)"; e.currentTarget.style.color = "var(--text-secondary)"; }}
        >
          <FileDown size={14} />
          导出
        </button>
        {kbId && (
          <button
            onClick={() => navigateToWikiPage(kbId, report.id)}
            style={{
              display: "flex",
              alignItems: "center",
              gap: "var(--space-1)",
              padding: "4px 10px",
              fontSize: "var(--text-xs)",
              fontWeight: "var(--font-medium)",
              borderRadius: "var(--radius-md)",
              cursor: "pointer",
              border: "1px solid var(--border-primary)",
              background: "transparent",
              color: "var(--text-secondary)",
              transition: "all var(--transition-fast)",
              marginLeft: "auto",
            }}
            onMouseEnter={(e) => { e.currentTarget.style.borderColor = "var(--interactive)"; e.currentTarget.style.color = "var(--interactive)"; }}
            onMouseLeave={(e) => { e.currentTarget.style.borderColor = "var(--border-primary)"; e.currentTarget.style.color = "var(--text-secondary)"; }}
          >
            <ExternalLink size={14} />
            在知识库中查看
          </button>
        )}
        <div>
          <h3 style={{
            fontSize: "var(--text-sm)",
            fontWeight: "var(--font-medium)",
            color: "var(--text-primary)",
            margin: 0,
          }}>
            {report.title}
          </h3>
          <p style={{
            fontSize: 10,
            color: "var(--text-tertiary)",
            margin: 0,
          }}>
            {new Date(report.createdAt).toLocaleString("zh-CN")} | {report.tokenCount} tokens
          </p>
        </div>
      </div>
      <div style={{ padding: "var(--space-4) var(--space-6)", maxWidth: 900, margin: "0 auto" }}>
        <div
          className="markdown-content"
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
              const resolvedKbId = docEl.dataset.evidenceKb || kbId;
              if (resolvedKbId) {
                useEvidencePreviewStore.getState().openDocumentPreview(resolvedKbId, docId);
              }
            }
          }}
        />
      </div>
    </div>
  );
}
