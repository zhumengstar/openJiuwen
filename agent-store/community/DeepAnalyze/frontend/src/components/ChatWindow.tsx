// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 编码规范：为单语句分支补充花括号；修复失效会话 URL 反复触发 messages 请求；修复新会话无标题时误显示加载中

import { useState, useEffect, useCallback, useMemo, useRef } from "react";
import { useParams } from "react-router-dom";
import { useChatStore } from "../store/chat";
import { useUIStore } from "../store/ui";
import { useWorkflowStore } from "../store/workflow";
import { MessageList } from "./chat/MessageList";
import { JumpToLatestButton } from "./chat/JumpToLatestButton";
import { useJumpToLatestShortcut } from "./chat/chat-navigation";
import { MessageInput } from "./chat/MessageInput";
import { ScopeSelector } from "./chat/ScopeSelector";

import { SubAgentPanel } from "./teams/SubAgentPanel";
import {
  selectPanelMode,
  computeAutoCompact,
  type PanelMode,
} from "./teams/panel-mode";
import { useKeyboard } from "../hooks/useKeyboard";
import { api } from "../api/client";
import { AlertCircle, Sparkles, Upload, BookOpen, MessageSquare, ChevronsDownUp, ChevronsUpDown, X } from "lucide-react";
import type { AnalysisScope } from "../types/index";
import { AskUserDialog } from "./chat/AskUserDialog";

/** 窗口重新获得焦点时重新加载知识库列表的最短间隔。 */
const KB_FOCUS_RELOAD_INTERVAL_MS = 30_000;

interface KbEntry {
  id: string;
  name: string;
  documents: Array<{ id: string; filename: string; status: string }>;
}

export function ChatWindow() {
  const { sessionId: urlSessionId } = useParams<{ sessionId?: string }>();
  const currentSessionId = useChatStore((s) => s.currentSessionId);
  const invalidSessionIds = useChatStore((s) => s.invalidSessionIds);
  const sessions = useChatStore((s) => s.sessions);
  const isSessionLoading = useChatStore((s) => s.isSessionLoading);
  const selectSession = useChatStore((s) => s.selectSession);
  const createSession = useChatStore((s) => s.createSession);
  const sendMessage = useChatStore((s) => s.sendMessage);
  const updateSessionKbScope = useChatStore((s) => s.updateSessionKbScope);
  const error = useChatStore((s) => s.error);
  const clearError = useChatStore((s) => s.clearError);
  const currentKbId = useUIStore((s) => s.currentKbId);
  useJumpToLatestShortcut();

  // Sync URL sessionId to store on mount or URL change
  useEffect(() => {
    if (urlSessionId && invalidSessionIds.includes(urlSessionId)) {
      window.location.hash = '#/chat';
      return;
    }
    if (urlSessionId && urlSessionId !== currentSessionId) {
      selectSession(urlSessionId);
    } else if (!urlSessionId && currentSessionId) {
      // URL is /chat but store has a session selected — fix the URL to match.
      // This prevents the URL and store state from being out of sync.
      window.location.hash = '#/sessions/' + currentSessionId;
    }
  }, [urlSessionId, currentSessionId, invalidSessionIds]); // eslint-disable-line react-hooks/exhaustive-deps

  // Workflow state — show SubAgentPanel only for workflows belonging to the current session
  const activeWorkflows = useWorkflowStore((s) => s.activeWorkflows);
  const globalPanelMode = useWorkflowStore((s) => s.globalPanelMode);
  const setGlobalPanelMode = useWorkflowStore((s) => s.setGlobalPanelMode);
  const userOverride = useWorkflowStore((s) => s.userOverride);

  const sessionWorkflowIds = useMemo(() => {
    if (!activeWorkflows || !currentSessionId) { return []; }
    const ids: string[] = [];
    activeWorkflows.forEach((wf, wfId) => {
      // Include workflows with matching sessionId, or legacy workflows without sessionId
      if (!wf.sessionId || wf.sessionId === currentSessionId) {
        ids.push(wfId);
      }
    });
    return ids;
  }, [activeWorkflows, currentSessionId]);

  // ---- Compaction UI state (see docs/superpowers/specs/2026-06-27-subagent-panel-compaction-design.md) ----

  // Track viewport height so the auto-compact heuristic can recompute on resize.
  const [viewportHeight, setViewportHeight] = useState(
    typeof window !== "undefined" ? window.innerHeight : 800,
  );
  useEffect(() => {
    const onResize = () => setViewportHeight(window.innerHeight);
    window.addEventListener("resize", onResize);
    return () => window.removeEventListener("resize", onResize);
  }, []);

  // Build a compact workflow-info list for the selector functions.
  const sessionWorkflowInfos = useMemo(() => {
    return sessionWorkflowIds.map((id) => {
      const wf = activeWorkflows.get(id);
      return {
        workflowId: id,
        agents: wf
          ? Array.from(wf.agents.values()).map((a) => ({ status: a.status }))
          : [],
      };
    });
  }, [sessionWorkflowIds, activeWorkflows]);

  // Auto-compaction heuristic — true when stack height estimate exceeds 40vh.
  const autoCompact = useMemo(
    () => computeAutoCompact(sessionWorkflowInfos, viewportHeight),
    [sessionWorkflowInfos, viewportHeight],
  );

  const panelModeContext = useMemo<{
    globalPanelMode: PanelMode | null;
    userOverride: Map<string, PanelMode>;
    autoCompact: boolean;
  }>(
    () => ({ globalPanelMode, userOverride, autoCompact }),
    [globalPanelMode, userOverride, autoCompact],
  );

  // Per-workflow mode map (id → mode), computed once per render.
  const panelModesByKey = useMemo(() => {
    const map = new Map<string, PanelMode>();
    for (const info of sessionWorkflowInfos) {
      map.set(info.workflowId, selectPanelMode(info, panelModeContext));
    }
    return map;
  }, [sessionWorkflowInfos, panelModeContext]);

  // Header summary counters
  const headerSummary = useMemo(() => {
    let running = 0;
    let completed = 0;
    for (const info of sessionWorkflowInfos) {
      const anyRunning = info.agents.some(
        (a) => a.status === "running" || a.status === "waiting" || a.status === "queued",
      );
      if (anyRunning) { running++; }
      else { completed++; }
    }
    return { total: sessionWorkflowInfos.length, running, completed };
  }, [sessionWorkflowInfos]);

  const [scope, setScope] = useState<AnalysisScope>({ knowledgeBases: [], webSearch: true });
  const [kbList, setKbList] = useState<KbEntry[]>([]);
  const kbListRef = useRef<KbEntry[]>([]);
  const kbLoadSeqRef = useRef(0);
  const kbLoadedAtRef = useRef(0);
  const scopeTimersRef = useRef<Map<string, ReturnType<typeof setTimeout>>>(new Map());

  // Load knowledge bases with their documents. 停在聊天页时知识库里的文档可能在别处被增删，
  // 所以切换会话、打开范围下拉框、窗口重新获得焦点时也重新加载，会话顶部的文档数跟着变。
  const reloadKbList = useCallback(async () => {
    const seq = ++kbLoadSeqRef.current;
    kbLoadedAtRef.current = Date.now();
    try {
      const kbs = await api.listKnowledgeBases();
      // Load documents for each KB
      const entries: KbEntry[] = await Promise.all(
        kbs.map(async (kb) => {
          try {
            const docs = await api.listDocuments(kb.id);
            return {
              id: kb.id,
              name: kb.name,
              documents: docs.map((d) => ({ id: d.id, filename: d.filename, status: d.status })),
            };
          } catch {
            // 这一库加载失败时沿用上一次的文档列表，文档数不会忽然变成 0
            const previous = kbListRef.current.find((entry) => entry.id === kb.id);
            return { id: kb.id, name: kb.name, documents: previous?.documents ?? [] };
          }
        }),
      );
      // 只用最新一次加载的结果：几次加载乱序返回时，旧结果不覆盖新结果
      if (seq !== kbLoadSeqRef.current) { return; }
      kbListRef.current = entries;
      setKbList(entries);
    } catch {
      // Non-critical
    }
  }, []);

  useEffect(() => {
    void reloadKbList();
  }, [reloadKbList, currentSessionId]);

  useEffect(() => {
    const onFocus = () => {
      if (Date.now() - kbLoadedAtRef.current < KB_FOCUS_RELOAD_INTERVAL_MS) { return; }
      void reloadKbList();
    };
    window.addEventListener("focus", onFocus);
    return () => {
      window.removeEventListener("focus", onFocus);
      // 卸载后作废还在路上的加载
      kbLoadSeqRef.current += 1;
    };
  }, [reloadKbList]);

  useKeyboard({ key: "n", ctrl: true }, () => {
    createSession();
  });

  const currentSession = sessions.find((s) => s.id === currentSessionId);

  // Parse persisted scope from current session
  const parsedScope = useMemo<AnalysisScope | undefined>(() => {
    if (!currentSession?.kbScope) { return undefined; }
    try {
      return typeof currentSession.kbScope === "string"
        ? JSON.parse(currentSession.kbScope)
        : currentSession.kbScope;
    } catch { return undefined; }
  }, [currentSession?.kbScope]);

  const handleScopeChange = useCallback((newScope: AnalysisScope) => {
    setScope(newScope);
    // 空范围也要落库：用户清空知识库选择后若只跳过写回，下次进会话会恢复旧范围
    if (!currentSessionId) { return; }
    // 乐观回写本地 store：切页重挂时 ScopeSelector 从 sessions 的 kbScope 重建，
    // 只 PATCH 后端不回写 store 会让界面回到旧范围。
    updateSessionKbScope(currentSessionId, JSON.stringify(newScope));
    // 每个会话独立的防抖定时器：切换会话后发起的变更不能清掉本会话待写回的 PATCH。
    const timers = scopeTimersRef.current;
    const pending = timers.get(currentSessionId);
    if (pending) { clearTimeout(pending); }
    timers.set(currentSessionId, setTimeout(() => {
      timers.delete(currentSessionId);
      api.updateSessionScope(currentSessionId, newScope as unknown as Record<string, unknown>).catch(() => {});
    }, 500));
  }, [currentSessionId, updateSessionKbScope]);

  // Welcome screen when no session active
  // Note: only check currentSessionId, not currentSession — during loading,
  // currentSessionId is set but currentSession may be undefined until fetch completes
  if (!currentSessionId) {
    return (
      <div
        style={{
          flex: 1,
          display: "flex",
          flexDirection: "column",
          background: "var(--bg-primary)",
        }}
      >
        <ChatErrorBanner error={error} onClose={clearError} />
        <div
          style={{
            flex: 1,
            display: "flex",
            alignItems: "center",
            justifyContent: "center",
            padding: "var(--space-8)",
          }}
        >
          <div
            style={{
              textAlign: "center",
              maxWidth: 520,
              animation: "fadeIn 0.4s ease-out",
            }}
          >
          {/* Logo */}
          <div
            style={{
              width: 64,
              height: 64,
              margin: "0 auto var(--space-6)",
              borderRadius: "var(--radius-xl)",
              background: "linear-gradient(135deg, #3b82f6, #06b6d4)",
              display: "flex",
              alignItems: "center",
              justifyContent: "center",
              boxShadow: "0 8px 24px rgba(59, 130, 246, 0.25)",
            }}
          >
            <Sparkles size={28} color="#fff" />
          </div>

          <h2
            style={{
              fontSize: "var(--text-3xl)",
              fontWeight: 700,
              color: "var(--text-primary)",
              margin: "0 0 var(--space-2)",
            }}
          >
            DeepAnalyze
          </h2>
          <p
            style={{
              fontSize: "var(--text-base)",
              color: "var(--text-secondary)",
              margin: "0 0 var(--space-8)",
              lineHeight: "var(--leading-relaxed)",
            }}
          >
            深度分析系统 — Agent驱动的文档分析与报告生成平台
          </p>

          {/* Action buttons */}
          <div
            style={{
              display: "flex",
              gap: "var(--space-3)",
              justifyContent: "center",
              marginBottom: "var(--space-8)",
            }}
          >
            <WelcomeAction
              icon={<Upload size={18} />}
              label="上传文档"
              onClick={() => { window.location.hash = "#/knowledge/" + (currentKbId || ""); }}
            />
            <WelcomeAction
              icon={<BookOpen size={18} />}
              label="选择知识库"
              onClick={() => { window.location.hash = "#/knowledge/" + (currentKbId || ""); }}
            />
            <WelcomeAction
              icon={<MessageSquare size={18} />}
              label="开始对话"
              onClick={() => createSession()}
              primary
            />
          </div>

          {/* Quick hints */}
          <div
            style={{
              display: "flex",
              flexWrap: "wrap",
              gap: "var(--space-2)",
              justifyContent: "center",
              marginBottom: "var(--space-6)",
            }}
          >
            {["分析一份文档的关键条款", "提取文档中的时间线", "对比分析多份文档的差异"].map(
              (hint) => (
                <button
                  key={hint}
                  onClick={async () => {
                    const sessionId = await createSession();
                    if (sessionId) {
                      sendMessage(hint);
                    }
                  }}
                  style={{
                    padding: "var(--space-1) var(--space-3)",
                    background: "var(--surface-primary)",
                    border: "1px solid var(--border-primary)",
                    borderRadius: "var(--radius-full)",
                    fontSize: "var(--text-sm)",
                    color: "var(--text-secondary)",
                    cursor: "pointer",
                    transition: "all var(--transition-fast)",
                  }}
                  onMouseEnter={(e) => {
                    e.currentTarget.style.borderColor = "var(--interactive)";
                    e.currentTarget.style.color = "var(--interactive)";
                    e.currentTarget.style.background = "var(--interactive-light)";
                  }}
                  onMouseLeave={(e) => {
                    e.currentTarget.style.borderColor = "var(--border-primary)";
                    e.currentTarget.style.color = "var(--text-secondary)";
                    e.currentTarget.style.background = "var(--surface-primary)";
                  }}
                >
                  {hint}
                </button>
              ),
            )}
          </div>

          {/* Scope selector on welcome screen */}
          {kbList.length > 0 && (
            <div style={{ maxWidth: 480, margin: "0 auto" }}>
              <p style={{
                fontSize: "var(--text-xs)",
                color: "var(--text-tertiary)",
                marginBottom: "var(--space-2)",
                textTransform: "uppercase" as const,
                letterSpacing: "0.05em",
              }}>
                分析范围
              </p>
              <ScopeSelector
                kbList={kbList}
                currentKbId={currentKbId}
                initialScope={parsedScope}
                onScopeChange={handleScopeChange}
                disabled={false}
                scopeHydrated={!!currentSession}
                onOpen={reloadKbList}
              />
            </div>
          )}
        </div>
      </div>
      {/* Input — always visible even without active session (#94) */}
      <JumpToLatestButton />
      <MessageInput scope={scope} />
    </div>
    );
  }

  // Active chat session
  return (
    <div
      style={{
        display: "flex",
        flexDirection: "column",
        height: "100%",
        background: "var(--bg-primary)",
        position: "relative",
      }}
    >
      {/* Chat header bar */}
      <div
        style={{
          height: 44,
          display: "flex",
          alignItems: "center",
          justifyContent: "space-between",
          padding: "0 var(--space-4)",
          borderBottom: "1px solid var(--border-primary)",
          flexShrink: 0,
        }}
      >
        <span
          style={{
            fontSize: "var(--text-sm)",
            fontWeight: 600,
            color: "var(--text-primary)",
            overflow: "hidden",
            textOverflow: "ellipsis",
            whiteSpace: "nowrap",
          }}
        >
          {currentSession?.title || (isSessionLoading ? "加载中…" : "新对话")}
        </span>
        <ScopeSelector
          kbList={kbList}
          currentKbId={currentKbId}
          initialScope={parsedScope}
          onScopeChange={handleScopeChange}
          disabled={false}
          scopeHydrated={!!currentSession}
          onOpen={reloadKbList}
        />
      </div>

      {/* Agent ask_user dialog */}
      <AskUserDialog />

      <ChatErrorBanner error={error} onClose={clearError} />

      {/* Messages */}
      <div style={{ flex: 1, overflow: "hidden" }}>
        <MessageList />
      </div>

      {/* Active workflow sub-agent panels (filtered to current session only) */}
      {/* Wrapper caps stack at 50vh with internal scroll as a safety net; the */}
      {/* auto-compaction heuristic above prefers shrinking non-running panels  */}
      {/* before scroll ever kicks in. */}
      {sessionWorkflowIds.length > 0 && (
        <div
          data-testid="subagent-stack"
          style={{
            flexShrink: 0,
            maxHeight: "50vh",
            overflowY: "auto",
            borderBottom: "1px solid var(--border-primary)",
            background: "var(--bg-secondary)",
            transition: "max-height 0.2s ease",
          }}
        >
          {/* Stack header: summary + collapse-all toggle */}
          <div
            data-testid="subagent-stack-header"
            style={{
              display: "flex",
              alignItems: "center",
              justifyContent: "space-between",
              padding: "var(--space-1) var(--space-3)",
              borderBottom: "1px solid var(--border-primary)",
              background: "var(--bg-tertiary)",
              position: "sticky",
              top: 0,
              zIndex: 1,
            }}
          >
            <span
              style={{
                fontSize: 11,
                color: "var(--text-secondary)",
                display: "inline-flex",
                alignItems: "center",
                gap: "var(--space-2)",
              }}
            >
              <span
                style={{
                  display: "inline-flex",
                  alignItems: "center",
                  gap: 4,
                }}
              >
                {headerSummary.running > 0 && (
                  <span
                    style={{
                      width: 6,
                      height: 6,
                      borderRadius: "var(--radius-full)",
                      background: "var(--success)",
                      animation: "pulse 1.5s ease-in-out infinite",
                    }}
                  />
                )}
                {headerSummary.total} 个工作流
              </span>
              <span style={{ color: "var(--text-tertiary)" }}>·</span>
              <span>{headerSummary.running} 运行中</span>
              {headerSummary.completed > 0 && (
                <>
                  <span style={{ color: "var(--text-tertiary)" }}>·</span>
                  <span>{headerSummary.completed} 已完成</span>
                </>
              )}
            </span>

            <button
              type="button"
              data-testid="subagent-collapse-all"
              onClick={() => setGlobalPanelMode(globalPanelMode === "compact" ? "expanded" : "compact")}
              title={globalPanelMode === "compact" ? "展开全部" : "收起全部"}
              style={{
                display: "inline-flex",
                alignItems: "center",
                gap: 4,
                fontSize: 11,
                padding: "2px 8px",
                borderRadius: "var(--radius-sm)",
                background: "transparent",
                border: "1px solid var(--border-primary)",
                color: "var(--text-secondary)",
                cursor: "pointer",
              }}
            >
              {globalPanelMode === "compact" ? (
                <ChevronsUpDown size={12} />
              ) : (
                <ChevronsDownUp size={12} />
              )}
              {globalPanelMode === "compact" ? "展开全部" : "收起全部"}
            </button>
          </div>

          {/* Global collapse hides the whole list; automatic compaction still renders compact rows. */}
          {globalPanelMode !== "compact" && sessionWorkflowIds.map((wfId) => (
            <SubAgentPanel
              key={wfId}
              workflowId={wfId}
              panelMode={panelModesByKey.get(wfId) ?? "expanded"}
            />
          ))}
        </div>
      )}

      {/* Input */}
      <JumpToLatestButton />
      <MessageInput scope={scope} />
    </div>
  );
}

function ChatErrorBanner({ error, onClose }: { error: string | null; onClose: () => void }) {
  if (!error) { return null; }
  return (
    <div
      role="alert"
      style={{
        display: "flex",
        alignItems: "flex-start",
        gap: "var(--space-2)",
        flexShrink: 0,
        padding: "var(--space-2) var(--space-4)",
        borderBottom: "1px solid var(--error)",
        background: "var(--error-light)",
        color: "var(--error-dark)",
        fontSize: "var(--text-sm)",
        lineHeight: "var(--leading-relaxed)",
      }}
    >
      <AlertCircle size={16} style={{ flexShrink: 0, marginTop: 3 }} />
      <span style={{ flex: 1, minWidth: 0, overflowWrap: "anywhere" }}>{error}</span>
      <button
        type="button"
        aria-label="关闭错误提示"
        title="关闭错误提示"
        onClick={onClose}
        style={{
          display: "inline-flex",
          alignItems: "center",
          justifyContent: "center",
          width: 24,
          height: 24,
          flexShrink: 0,
          padding: 0,
          border: 0,
          borderRadius: "var(--radius-sm)",
          background: "transparent",
          color: "inherit",
          cursor: "pointer",
        }}
      >
        <X size={14} />
      </button>
    </div>
  );
}

function WelcomeAction({
  icon,
  label,
  onClick,
  primary = false,
}: {
  icon: React.ReactNode;
  label: string;
  onClick: () => void;
  primary?: boolean;
}) {
  return (
    <button
      onClick={onClick}
      style={{
        display: "flex",
        alignItems: "center",
        gap: "var(--space-2)",
        padding: "var(--space-2) var(--space-4)",
        border: primary ? "none" : "1px solid var(--border-primary)",
        borderRadius: "var(--radius-xl)",
        background: primary ? "var(--brand-primary)" : "var(--surface-primary)",
        color: primary ? "var(--brand-foreground)" : "var(--text-secondary)",
        fontSize: "var(--text-sm)",
        fontWeight: 500,
        cursor: "pointer",
        transition: "all var(--transition-fast)",
        boxShadow: primary ? "var(--shadow-md)" : "none",
      }}
      onMouseEnter={(e) => {
        if (primary) {
          e.currentTarget.style.background = "var(--brand-hover)";
          e.currentTarget.style.boxShadow = "var(--shadow-lg)";
        } else {
          e.currentTarget.style.borderColor = "var(--interactive)";
          e.currentTarget.style.color = "var(--interactive)";
        }
      }}
      onMouseLeave={(e) => {
        if (primary) {
          e.currentTarget.style.background = "var(--brand-primary)";
          e.currentTarget.style.boxShadow = "var(--shadow-md)";
        } else {
          e.currentTarget.style.borderColor = "var(--border-primary)";
          e.currentTarget.style.color = "var(--text-secondary)";
        }
      }}
    >
      {icon}
      {label}
    </button>
  );
}
