// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 编码规范：为单语句分支补充花括号

import React, { useState, useMemo, useCallback, useEffect, useRef } from "react";
import { ChevronDown, Globe, Database, FileText, Search, ChevronRight } from "lucide-react";
import type { AnalysisScope } from "../../types/index";

interface KbDocument {
  id: string;
  filename: string;
  status: string;
}

interface KbEntry {
  id: string;
  name: string;
  documents: KbDocument[];
}

interface ScopeSelectorProps {
  kbList: KbEntry[];
  currentKbId?: string;
  initialScope?: AnalysisScope;
  onScopeChange?: (scope: AnalysisScope) => void;
  /** False while the parent is still loading the selected session metadata. */
  scopeHydrated?: boolean;
  /** 打开范围下拉框时调用，父组件据此重新加载知识库列表。 */
  onOpen?: () => void;
  /** When true (agent running), the selector is locked to prevent scope
   * changes that the running agent cannot pick up (its scopeKbIds are frozen
   * at task creation time). */
  disabled?: boolean;
}

export function ScopeSelector({ kbList, currentKbId, initialScope, onScopeChange, disabled, scopeHydrated = true, onOpen }: ScopeSelectorProps) {
  const [expanded, setExpanded] = useState(false);
  // Track whether initialScope has been applied to prevent premature scope propagation
  const scopeReadyRef = useRef(false);
  const pendingHydrationScopeRef = useRef<string | null>(null);
  const lastHydrationInputRef = useRef<{ initialScope?: AnalysisScope; scopeHydrated: boolean } | null>(null);
  const [selectedKbs, setSelectedKbs] = useState<Set<string>>(() => {
    // Prefer initialScope (from session's kbScope) over currentKbId (from localStorage).
    // This prevents the race where localStorage value overrides the API-set session scope.
    // Support both { knowledgeBases: [{kbId, mode}] } and legacy { kbIds: [...] } formats.
    if (initialScope?.knowledgeBases?.length) {
      return new Set(initialScope.knowledgeBases.map(kb => kb.kbId ?? kb.id).filter((id): id is string => typeof id === "string"));
    }
    if ((initialScope as any)?.kbIds?.length) {
      return new Set((initialScope as any).kbIds);
    }
    if (!scopeHydrated) { return new Set(); }
    // 显式空范围（用户已清空）不回填 currentKbId；仅"从未持久化范围"才兜底，
    // 否则"取消后切页回来"会重新显示已勾选。
    if (initialScope) { return new Set(); }
    return new Set(currentKbId ? [currentKbId] : []);
  });
  const [selectedDocs, setSelectedDocs] = useState<Map<string, Set<string>>>(new Map());
  const [expandedKbs, setExpandedKbs] = useState<Set<string>>(new Set());
  const [webSearch, setWebSearch] = useState<boolean>(initialScope ? (initialScope.webSearch ?? false) : true);
  const [kbModes, setKbModes] = useState<Map<string, "all" | "selected">>(new Map());
  const ref = useRef<HTMLDivElement>(null);
  const onScopeChangeRef = useRef(onScopeChange);

  // A session switch replaces the callback before the selector has hydrated
  // that session's scope. Keep the latest callback without treating its new
  // identity as a user scope change; otherwise the previous session's scope is
  // written into the new session and the two effects keep overwriting it.
  useEffect(() => {
    onScopeChangeRef.current = onScopeChange;
  }, [onScopeChange]);

  // Close on click outside when expanded as a panel
  useEffect(() => {
    if (!expanded) { return; }
    const mouseHandler = (e: MouseEvent) => {
      if (ref.current && !ref.current.contains(e.target as Node)) { setExpanded(false); }
    };
    const keyHandler = (e: KeyboardEvent) => {
      if (e.key === "Escape") { setExpanded(false); }
    };
    document.addEventListener("mousedown", mouseHandler);
    document.addEventListener("keydown", keyHandler);
    return () => {
      document.removeEventListener("mousedown", mouseHandler);
      document.removeEventListener("keydown", keyHandler);
    };
  }, [expanded]);

  // Restore state from initialScope when it changes (e.g., session switch)
  // Also marks scope as ready so that onScopeChange can start firing.
  // Supports canonical { knowledgeBases: [{kbId, mode}] }, legacy { id, type }, and { kbIds: [...] } formats.
  useEffect(() => {
    const isFirstHydration = !scopeReadyRef.current;
    const previousInput = lastHydrationInputRef.current;
    if (!isFirstHydration
      && previousInput
      && previousInput.scopeHydrated === scopeHydrated
      && previousInput.initialScope === initialScope) {
      // StrictMode replays effects with the same input. Do not mistake that
      // replay for a later session switch and clear the first fallback scope.
      return;
    }
    lastHydrationInputRef.current = { initialScope, scopeHydrated };
    if (!scopeHydrated) { return; }
    // A cold-opened session can become hydrated before App finishes restoring
    // the default KB. Wait for that KB instead of persisting an intermediate
    // empty scope which would otherwise replace the fallback when it arrives.
    if (isFirstHydration && !initialScope && !currentKbId) { return; }

    const legacyKbIds = (initialScope as { kbIds?: unknown } | undefined)?.kbIds;
    const kbIds: string[] | null = initialScope?.knowledgeBases?.length
      ? initialScope.knowledgeBases.map(kb => kb.kbId ?? kb.id).filter((id): id is string => typeof id === "string")
      : Array.isArray(legacyKbIds)
        ? legacyKbIds.filter((id): id is string => typeof id === "string")
        : null;

    if (!initialScope || !kbIds || kbIds.length === 0) {
      // Only the first hydration may adopt the locally selected KB. A later
      // session without a persisted scope must not inherit the previous one.
      const fallbackKbIds = isFirstHydration && !initialScope && currentKbId ? [currentKbId] : [];
      const nextWebSearch = initialScope?.webSearch ?? true;
      pendingHydrationScopeRef.current = JSON.stringify({
        knowledgeBases: fallbackKbIds.map((kbId) => ({ kbId, mode: "all" })),
        webSearch: nextWebSearch,
      });
      setSelectedKbs(new Set(fallbackKbIds));
      setSelectedDocs(new Map());
      setKbModes(new Map(fallbackKbIds.map((kbId) => [kbId, "all"])));
      setWebSearch(nextWebSearch);
      scopeReadyRef.current = true;
      return;
    }

    const normalizedKbIds = Array.from(new Set(kbIds));
    const docs = new Map<string, Set<string>>();
    const modes = new Map<string, "all" | "selected">();
    if (initialScope.knowledgeBases?.length) {
      for (const kb of initialScope.knowledgeBases) {
        const id = kb.kbId ?? kb.id;
        if (typeof id !== "string") { continue; }
        const mode = kb.mode ?? (kb.type === "selected" ? "selected" : "all");
        modes.set(id, mode);
        if (kb.documentIds && kb.documentIds.length > 0) {
          docs.set(id, new Set(kb.documentIds));
        }
      }
    } else {
      // Legacy format: no mode/doc info, default to "all"
      for (const id of normalizedKbIds) {
        modes.set(id, "all");
      }
    }
    const nextWebSearch = initialScope.webSearch ?? false;
    pendingHydrationScopeRef.current = JSON.stringify({
      knowledgeBases: normalizedKbIds.map((kbId) => ({
        kbId,
        mode: modes.get(kbId) ?? "all",
        documentIds: modes.get(kbId) === "selected"
          ? Array.from(docs.get(kbId) ?? [])
          : undefined,
      })),
      webSearch: nextWebSearch,
    });
    setSelectedKbs(new Set(normalizedKbIds));
    setSelectedDocs(docs);
    setKbModes(modes);
    setWebSearch(nextWebSearch);
    scopeReadyRef.current = true;
  }, [initialScope, scopeHydrated, currentKbId]);

  // Build scope and notify parent
  const scope = useMemo<AnalysisScope>(() => {
    const knowledgeBases = Array.from(selectedKbs).map((kbId) => ({
      kbId,
      mode: (kbModes.get(kbId) ?? "all") as "all" | "selected",
      documentIds: kbModes.get(kbId) === "selected"
        ? Array.from(selectedDocs.get(kbId) ?? [])
        : undefined,
    }));
    return { knowledgeBases, webSearch };
  }, [selectedKbs, kbModes, selectedDocs, webSearch]);

  // Notify parent of scope changes (skip until initial scope is resolved)
  useEffect(() => {
    if (!scopeReadyRef.current) { return; }
    const serializedScope = JSON.stringify(scope);
    const pendingHydrationScope = pendingHydrationScopeRef.current;
    if (pendingHydrationScope !== null) {
      // StrictMode runs effects twice. Keep the target until the restored state
      // actually reaches it so an intermediate empty/old scope is never emitted.
      if (serializedScope !== pendingHydrationScope) { return; }
      pendingHydrationScopeRef.current = null;
    }
    onScopeChangeRef.current?.(scope);
  }, [scope]);

  // Summary text for compact mode
  const summaryText = useMemo(() => {
    const parts: string[] = [];
    if (selectedKbs.size > 0) {
      const totalDocs = scope.knowledgeBases.reduce((sum, kb) => {
        const kbData = kbList.find((k) => k.id === kb.kbId);
        if (kb.mode === "all") { return sum + (kbData?.documents.length ?? 0); }
        // 只数仍在知识库里的文档：已删除的文档 ID 留在会话范围里时不计入（不改写会话范围本身）
        const selected = kb.documentIds ?? [];
        if (!kbData) { return sum + selected.length; }
        const existing = new Set(kbData.documents.map((d) => d.id));
        return sum + selected.filter((id) => existing.has(id)).length;
      }, 0);
      parts.push(`${selectedKbs.size}个知识库`);
      if (totalDocs > 0) { parts.push(`${totalDocs}个文档`); }
    }
    if (webSearch) { parts.push("网络搜索"); }
    return parts.length > 0 ? parts.join(", ") : "未选择范围";
  }, [selectedKbs, scope, kbList, webSearch]);

  // Determine icon for compact mode
  const compactIcon = useMemo(() => {
    if (webSearch && selectedKbs.size === 0) { return <Globe size={12} />; }
    if (selectedKbs.size === 1) { return <Database size={12} />; }
    if (selectedKbs.size > 1) { return <Database size={12} />; }
    return <Globe size={12} />;
  }, [selectedKbs, webSearch]);

  const toggleKb = useCallback((kbId: string) => {
    setSelectedKbs((prev) => {
      const next = new Set(prev);
      if (next.has(kbId)) { next.delete(kbId); }
      else { next.add(kbId); }
      return next;
    });
  }, []);

  const toggleDoc = useCallback((kbId: string, docId: string) => {
    setSelectedDocs((prev) => {
      const next = new Map(prev);
      const docs = new Set(next.get(kbId) ?? []);
      if (docs.has(docId)) { docs.delete(docId); }
      else { docs.add(docId); }
      next.set(kbId, docs);
      return next;
    });
  }, []);

  const setKbMode = useCallback((kbId: string, mode: "all" | "selected") => {
    setKbModes((prev) => {
      const next = new Map(prev);
      next.set(kbId, mode);
      return next;
    });
  }, []);

  const toggleExpandKb = useCallback((kbId: string) => {
    setExpandedKbs((prev) => {
      const next = new Set(prev);
      if (next.has(kbId)) { next.delete(kbId); }
      else { next.add(kbId); }
      return next;
    });
  }, []);

  const selectAllInKb = useCallback((kbId: string) => {
    const kb = kbList.find((k) => k.id === kbId);
    if (!kb) { return; }
    setSelectedDocs((prev) => {
      const next = new Map(prev);
      next.set(kbId, new Set(kb.documents.map((d) => d.id)));
      return next;
    });
    setKbModes((prev) => {
      const next = new Map(prev);
      next.set(kbId, "selected");
      return next;
    });
  }, [kbList]);

  const deselectAllInKb = useCallback((kbId: string) => {
    setSelectedDocs((prev) => {
      const next = new Map(prev);
      next.delete(kbId);
      return next;
    });
  }, []);

  // =====================================================================
  // Collapsed (compact) mode — a button similar to original ScopeSelector
  // =====================================================================
  if (!expanded) {
    return (
      <div ref={ref}>
        <button
          onClick={() => { if (!disabled) { setExpanded(true); onOpen?.(); } }}
          disabled={disabled}
          title={disabled ? "Agent 执行中，完成后方可修改分析范围" : undefined}
          style={{
            display: "flex",
            alignItems: "center",
            gap: "var(--space-1)",
            padding: "4px 8px",
            border: "1px solid var(--border-primary)",
            borderRadius: "var(--radius-md)",
            background: "var(--surface-primary)",
            color: "var(--text-secondary)",
            fontSize: "var(--text-xs)",
            cursor: disabled ? "not-allowed" : "pointer",
            opacity: disabled ? 0.6 : 1,
            transition: "all var(--transition-fast)",
          }}
          onMouseEnter={(e) => { if (!disabled) { e.currentTarget.style.borderColor = "var(--interactive)"; } }}
          onMouseLeave={(e) => { if (!disabled) { e.currentTarget.style.borderColor = "var(--border-primary)"; } }}
        >
          {compactIcon}
          {summaryText}
          <ChevronDown
            size={10}
            style={{ transition: "transform var(--transition-fast)" }}
          />
        </button>
      </div>
    );
  }

  // =====================================================================
  // Expanded (panel) mode
  // =====================================================================
  return (
    <div ref={ref} style={{ position: "relative" }}>
      <div
        style={{
          position: "absolute",
          top: "100%",
          right: 0,
          marginTop: 4,
          minWidth: 280,
          maxWidth: 380,
          background: "var(--surface-primary)",
          border: "1px solid var(--border-primary)",
          borderRadius: "var(--radius-lg)",
          boxShadow: "var(--shadow-lg)",
          zIndex: "var(--z-dropdown)",
          overflow: "hidden",
        }}
      >
        {/* Header */}
        <div
          style={{
            display: "flex",
            justifyContent: "space-between",
            alignItems: "center",
            padding: "8px 12px",
            borderBottom: "1px solid var(--border-primary)",
            fontSize: "var(--text-xs)",
            fontWeight: 600,
            color: "var(--text-primary)",
          }}
        >
          <span>分析范围</span>
          <button
            onClick={() => setExpanded(false)}
            style={{
              background: "none",
              border: "1px solid var(--border-primary)",
              borderRadius: "var(--radius-sm)",
              padding: "2px 8px",
              cursor: "pointer",
              fontSize: "var(--text-xs)",
              color: "var(--text-secondary)",
              lineHeight: 1,
            }}
          >
            收起
          </button>
        </div>

        {/* Knowledge base list */}
        <div style={{ maxHeight: 260, overflowY: "auto" }}>
          {kbList.length === 0 && (
            <div style={{
              padding: "12px",
              color: "var(--text-tertiary)",
              fontSize: "var(--text-xs)",
              textAlign: "center" as const,
            }}>
              暂无知识库
            </div>
          )}
          {kbList.map((kb) => {
            const isSelected = selectedKbs.has(kb.id);
            const isExpandedKb = expandedKbs.has(kb.id);
            const mode = kbModes.get(kb.id) ?? "all";
            const selectedDocSet = selectedDocs.get(kb.id) ?? new Set<string>();

            return (
              <div key={kb.id}>
                {/* KB row */}
                <div
                  style={{
                    display: "flex",
                    alignItems: "center",
                    gap: "var(--space-2)",
                    padding: "6px 12px",
                    borderTop: "1px solid var(--border-primary)",
                    background: isSelected ? "var(--bg-hover)" : "transparent",
                    cursor: "pointer",
                    transition: "background var(--transition-fast)",
                  }}
                  onMouseEnter={(e) => {
                    if (!isSelected) { e.currentTarget.style.background = "var(--bg-hover)"; }
                  }}
                  onMouseLeave={(e) => {
                    if (!isSelected) { e.currentTarget.style.background = "transparent"; }
                  }}
                >
                  <input
                    type="checkbox"
                    checked={isSelected}
                    onChange={(e) => {
                      e.stopPropagation();
                      toggleKb(kb.id);
                    }}
                    style={{ cursor: "pointer" }}
                  />
                  <span
                    style={{
                      flex: 1,
                      display: "flex",
                      alignItems: "center",
                      gap: "var(--space-1)",
                      color: "var(--text-primary)",
                      fontSize: "var(--text-xs)",
                      userSelect: "none" as const,
                    }}
                    onClick={() => toggleExpandKb(kb.id)}
                  >
                    <ChevronRight
                      size={10}
                      style={{
                        transition: "transform var(--transition-fast)",
                        transform: isExpandedKb ? "rotate(90deg)" : "rotate(0deg)",
                        flexShrink: 0,
                      }}
                    />
                    {kb.name}
                    <span style={{ color: "var(--text-tertiary)", marginLeft: "auto", fontSize: "var(--text-xs)" }}>
                      {kb.documents?.length ?? 0} 文档
                    </span>
                  </span>
                  {isSelected && (
                    <select
                      value={mode}
                      onChange={(e) => setKbMode(kb.id, e.target.value as "all" | "selected")}
                      onClick={(e) => e.stopPropagation()}
                      style={{
                        fontSize: "var(--text-xs)",
                        padding: "1px 4px",
                        border: "1px solid var(--border-primary)",
                        borderRadius: "var(--radius-sm)",
                        background: "var(--surface-primary)",
                        cursor: "pointer",
                      }}
                    >
                      <option value="all">全选</option>
                      <option value="selected">指定文档</option>
                    </select>
                  )}
                </div>

                {/* Document list (when expanded and mode is "selected") */}
                {isSelected && isExpandedKb && mode === "selected" && (
                  <div style={{
                    marginLeft: 32,
                    marginTop: 2,
                    marginBottom: 4,
                  }}>
                    <div
                      style={{
                        display: "flex",
                        gap: "var(--space-2)",
                        marginBottom: 4,
                        fontSize: "var(--text-xs)",
                      }}
                    >
                      <button
                        onClick={() => selectAllInKb(kb.id)}
                        style={{
                          background: "none",
                          border: "none",
                          cursor: "pointer",
                          color: "var(--interactive)",
                          padding: 0,
                          fontSize: "var(--text-xs)",
                        }}
                      >
                        全选
                      </button>
                      <button
                        onClick={() => deselectAllInKb(kb.id)}
                        style={{
                          background: "none",
                          border: "none",
                          cursor: "pointer",
                          color: "var(--text-tertiary)",
                          padding: 0,
                          fontSize: "var(--text-xs)",
                        }}
                      >
                        取消全选
                      </button>
                    </div>
                    {(kb.documents?.length ?? 0) === 0 && (
                      <div style={{
                        color: "var(--text-tertiary)",
                        fontSize: "var(--text-xs)",
                        padding: "2px 0",
                      }}>
                        暂无文档
                      </div>
                    )}
                    {kb.documents.map((doc) => (
                      <div
                        key={doc.id}
                        style={{
                          display: "flex",
                          alignItems: "center",
                          gap: "var(--space-1)",
                          padding: "2px 0",
                          fontSize: "var(--text-xs)",
                          color: "var(--text-primary)",
                        }}
                      >
                        <input
                          type="checkbox"
                          checked={selectedDocSet.has(doc.id)}
                          onChange={() => toggleDoc(kb.id, doc.id)}
                          style={{ cursor: "pointer" }}
                        />
                        <FileText size={10} style={{ flexShrink: 0, color: "var(--text-tertiary)" }} />
                        <span style={{ overflow: "hidden", textOverflow: "ellipsis", whiteSpace: "nowrap" as const }}>
                          {doc.filename}
                        </span>
                      </div>
                    ))}
                  </div>
                )}

                {/* Document count summary when expanded but mode is "all" */}
                {isSelected && isExpandedKb && mode === "all" && (kb.documents?.length ?? 0) > 0 && (
                  <div style={{
                    marginLeft: 32,
                    marginTop: 2,
                    marginBottom: 4,
                    color: "var(--text-tertiary)",
                    fontSize: "var(--text-xs)",
                  }}>
                    已选择全部 {kb.documents?.length ?? 0} 个文档
                  </div>
                )}
              </div>
            );
          })}
        </div>

        {/* Web search toggle */}
        <div
          style={{
            display: "flex",
            alignItems: "center",
            gap: "var(--space-2)",
            padding: "8px 12px",
            borderTop: "1px solid var(--border-primary)",
            fontSize: "var(--text-xs)",
            color: "var(--text-primary)",
          }}
        >
          <input
            type="checkbox"
            checked={webSearch}
            onChange={(e) => setWebSearch(e.target.checked)}
            style={{ cursor: "pointer" }}
          />
          <Search size={12} style={{ color: "var(--text-tertiary)" }} />
          <span>网络搜索</span>
        </div>
      </div>
    </div>
  );
}
