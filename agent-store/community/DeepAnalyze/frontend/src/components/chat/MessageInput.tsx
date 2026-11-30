// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 编码规范：为单语句分支补充花括号

import { useState, useRef, useCallback, useEffect, useMemo } from "react";
import { useChatStore } from "../../store/chat";
import { useVoiceInput } from "../../hooks/useVoiceInput";
import { useChatMedia } from "../../hooks/useChatMedia.js";
import { api } from "../../api/client";
import type { AgentSkillInfo, AnalysisScope } from "../../types/index";
import { Send, Square, Paperclip, Mic, MicOff, Loader2, FileText, Zap, ListPlus } from "lucide-react";

export function MessageInput({ scope }: { scope?: AnalysisScope }) {
  const [text, setText] = useState("");
  const textareaRef = useRef<HTMLTextAreaElement>(null);
  const isStreaming = useChatStore((s) => s.isStreaming);
  const currentSessionId = useChatStore((s) => s.currentSessionId);
  const stopStreaming = useChatStore((s) => s.stopStreaming);
  const sendMessage = useChatStore((s) => s.sendMessage);
  const injectMessage = useChatStore((s) => s.injectMessage);
  const createSession = useChatStore((s) => s.createSession);
  const { pendingMedia, addFiles: addMediaFiles, remove: removeMedia, uploadAll: uploadMediaAll, clearDone: clearMediaDone, hasPending: hasMediaPending } = useChatMedia();
  const voice = useVoiceInput();

  // --- Skill autocomplete state ---
  const [skills, setSkills] = useState<AgentSkillInfo[]>([]);
  const [showSkillMention, setShowSkillMention] = useState(false);
  const [skillQuery, setSkillQuery] = useState("");
  const [selectedSkillIdx, setSelectedSkillIdx] = useState(0);
  const mentionStartRef = useRef(-1); // character index of '@'

  // Load skills once on mount
  useEffect(() => {
    api.listAgentSkills().then(setSkills).catch(() => {});
  }, []);

  const filteredSkills = useMemo(() => {
    const active = skills.filter(s => s.isActive);
    if (!skillQuery) {
      // No query: show all active skills sorted by name
      return active.sort((a, b) => a.name.localeCompare(b.name));
    }
    const q = skillQuery.toLowerCase();
    return active
      .filter(s => s.name.toLowerCase().includes(q) || (s.description ?? "").toLowerCase().includes(q))
      .sort((a, b) => {
        // Exact match first
        const aExact = a.name.toLowerCase() === q ? -1 : 0;
        const bExact = b.name.toLowerCase() === q ? -1 : 0;
        if (aExact !== bExact) { return aExact - bExact; }
        // Starts-with match second
        const aStart = a.name.toLowerCase().startsWith(q) ? -1 : 0;
        const bStart = b.name.toLowerCase().startsWith(q) ? -1 : 0;
        if (aStart !== bStart) { return aStart - bStart; }
        // Alphabetical fallback
        return a.name.localeCompare(b.name);
      });
  }, [skills, skillQuery]);

  // Clear input text when switching sessions
  const prevSessionRef = useRef<string | null>(currentSessionId);
  useEffect(() => {
    if (currentSessionId !== prevSessionRef.current) {
      prevSessionRef.current = currentSessionId;
      setText("");
      voice.clearError();
    }
  }, [currentSessionId, voice.clearError]);

  const handleVoiceResult = useCallback((transcribedText: string | null) => {
    if (transcribedText) {
      setText((prev) => {
        const separator = prev.trim().length > 0 ? " " : "";
        return prev + separator + transcribedText;
      });
    }
  }, []);

  const canSend = text.trim().length > 0 || pendingMedia.length > 0;

  // Auto-resize textarea
  useEffect(() => {
    const ta = textareaRef.current;
    if (ta) {
      ta.style.height = "auto";
      ta.style.height = Math.min(ta.scrollHeight, 200) + "px";
    }
  }, [text]);

  // --- @-mention detection ---
  const checkMention = useCallback((value: string, cursorPos: number) => {
    // Find '@' before cursor that is at start of text or preceded by whitespace
    const beforeCursor = value.substring(0, cursorPos);
    const atMatch = beforeCursor.match(/(?:^|\s)@([^\s@]*)$/);
    if (atMatch) {
      const atIdx = beforeCursor.length - atMatch[0].length + (atMatch[0].startsWith("@") ? 0 : 1);
      mentionStartRef.current = atIdx;
      setSkillQuery(atMatch[1]);
      setShowSkillMention(true);
      setSelectedSkillIdx(0);
    } else {
      setShowSkillMention(false);
      mentionStartRef.current = -1;
    }
  }, []);

  const insertSkillMention = useCallback((skill: AgentSkillInfo) => {
    const ta = textareaRef.current;
    if (!ta || mentionStartRef.current < 0) { return; }
    const before = text.substring(0, mentionStartRef.current);
    const after = text.substring(ta.selectionStart);
    const newText = `${before}@${skill.name} ${after}`;
    setText(newText);
    setShowSkillMention(false);
    mentionStartRef.current = -1;
    // Focus and set cursor after the inserted text
    requestAnimationFrame(() => {
      const newPos = before.length + skill.name.length + 2; // @name + space
      ta.focus();
      ta.setSelectionRange(newPos, newPos);
    });
  }, [text]);

  const handleSend = useCallback(async () => {
    const content = text.trim();
    if (!content && pendingMedia.length === 0) { return; }

    setText("");
    setShowSkillMention(false);

    let sessionId = currentSessionId;
    if (!sessionId) {
      sessionId = await createSession();
      if (!sessionId) { return; }
    }

    let uploadedMediaIds: string[] = [];
    if (pendingMedia.length > 0 && sessionId) {
      uploadedMediaIds = await uploadMediaAll(sessionId);
      if (uploadedMediaIds.length === 0 && pendingMedia.some(m => m.status === "error")) {
        setText(content);
        return;
      }
    }

    clearMediaDone();

    const mediaAttachments = uploadedMediaIds.length > 0
      ? uploadedMediaIds.map(id => {
          const item = pendingMedia.find(m => m.mediaId === id);
          return {
            mediaId: id,
            fileName: item?.file.name ?? "unknown",
            mimeType: item?.file.type ?? "application/octet-stream",
            size: item?.file.size ?? 0,
          };
        })
      : undefined;

    // v0.9.4+: 流式进行中时，把消息加入队列（不打断当前 Agent）。
    // injectMessage 会立即在 UI 显示用户消息（带「队列中」徽章），
    // 并 POST 到后端 /api/agents/inject/:taskId，后端在合适断点处理。
    if (isStreaming) {
      // 中途消息暂不支持附件（附件需要后端先关联到 session，再被新 turn 引用）
      void injectMessage(content);
    } else {
      sendMessage(content, scope, uploadedMediaIds.length > 0 ? uploadedMediaIds : undefined, mediaAttachments);
    }
    textareaRef.current?.focus();
  }, [text, pendingMedia, currentSessionId, createSession, scope, sendMessage, injectMessage, isStreaming, uploadMediaAll, clearMediaDone]);

  const handleKeyDown = useCallback(
    (e: React.KeyboardEvent) => {
      // --- Skill mention keyboard navigation ---
      if (showSkillMention && filteredSkills.length > 0) {
        if (e.key === "ArrowDown") {
          e.preventDefault();
          setSelectedSkillIdx((prev) => (prev + 1) % filteredSkills.length);
          return;
        }
        if (e.key === "ArrowUp") {
          e.preventDefault();
          setSelectedSkillIdx((prev) => (prev - 1 + filteredSkills.length) % filteredSkills.length);
          return;
        }
        if (e.key === "Enter" && !e.shiftKey) {
          e.preventDefault();
          insertSkillMention(filteredSkills[selectedSkillIdx]);
          return;
        }
        if (e.key === "Escape") {
          e.preventDefault();
          setShowSkillMention(false);
          return;
        }
        if (e.key === "Tab") {
          e.preventDefault();
          insertSkillMention(filteredSkills[selectedSkillIdx]);
          return;
        }
      }

      if (e.key === "Enter" && !e.shiftKey) {
        e.preventDefault();
        handleSend();
      }
    },
    [handleSend, showSkillMention, filteredSkills, selectedSkillIdx, insertSkillMention],
  );

  return (
    <div
      onDragOver={(e) => { e.preventDefault(); e.stopPropagation(); }}
      onDrop={(e) => {
        e.preventDefault();
        e.stopPropagation();
        if (e.dataTransfer.files.length > 0) {
          addMediaFiles(e.dataTransfer.files);
        }
      }}
      style={{
        flexShrink: 0,
        borderTop: "1px solid var(--border-primary)",
        background: "var(--bg-secondary)",
        padding: "var(--space-4) var(--space-5)",
      }}
    >
      <div
        style={{
          display: "flex",
          alignItems: "flex-end",
          gap: "var(--space-3)",
          maxWidth: 800,
          margin: "0 auto",
        }}
      >
        {/* Attach button */}
        <button
          title="添加附件"
          onClick={() => {
            const input = document.createElement("input");
            input.type = "file";
            input.multiple = true;
            input.accept = "*/*";
            input.onchange = (e) => {
              const files = (e.target as HTMLInputElement).files;
              if (files) { addMediaFiles(files); }
            };
            input.click();
          }}
          style={{
            width: 36,
            height: 36,
            flexShrink: 0,
            display: "flex",
            alignItems: "center",
            justifyContent: "center",
            border: "1px solid var(--border-primary)",
            borderRadius: "var(--radius-xl)",
            background: "var(--surface-primary)",
            color: "var(--text-tertiary)",
            cursor: "pointer",
            transition: "all var(--transition-fast)",
          }}
          onMouseEnter={(e) => {
            e.currentTarget.style.borderColor = "var(--interactive)";
            e.currentTarget.style.color = "var(--interactive)";
          }}
          onMouseLeave={(e) => {
            e.currentTarget.style.borderColor = "var(--border-primary)";
            e.currentTarget.style.color = "var(--text-tertiary)";
          }}
        >
          <Paperclip size={16} />
        </button>

        {/* Textarea + skill mention popover */}
        <div style={{ flex: 1, position: "relative" }}>
          {/* Skill mention autocomplete */}
          {showSkillMention && filteredSkills.length > 0 && (
            <div
              style={{
                position: "absolute",
                bottom: "100%",
                left: 0,
                right: 0,
                marginBottom: 4,
                background: "var(--surface-primary)",
                border: "1px solid var(--border-primary)",
                borderRadius: "var(--radius-lg)",
                boxShadow: "var(--shadow-lg)",
                zIndex: "var(--z-dropdown)",
                maxHeight: 320,
                overflowY: "auto",
              }}
            >
              <div style={{
                padding: "6px 10px",
                fontSize: "var(--text-xs)",
                color: "var(--text-tertiary)",
                borderBottom: "1px solid var(--border-primary)",
                display: "flex",
                alignItems: "center",
                gap: 4,
              }}>
                <Zap size={10} /> 技能列表 — ↑↓ 选择, Enter/Tab 确认, Esc 取消
              </div>
              {filteredSkills.map((skill, idx) => (
                <button
                  key={skill.id}
                  onClick={() => insertSkillMention(skill)}
                  style={{
                    width: "100%",
                    padding: "8px 10px",
                    display: "flex",
                    alignItems: "center",
                    gap: "var(--space-2)",
                    background: idx === selectedSkillIdx ? "var(--interactive-light)" : "transparent",
                    border: "none",
                    borderBottom: idx < filteredSkills.length - 1 ? "1px solid var(--border-primary)" : "none",
                    cursor: "pointer",
                    textAlign: "left",
                    transition: "background var(--transition-fast)",
                  }}
                  onMouseEnter={() => setSelectedSkillIdx(idx)}
                >
                  <Zap size={12} style={{ color: "var(--interactive)", flexShrink: 0 }} />
                  <div style={{ minWidth: 0, flex: 1 }}>
                    <div style={{
                      fontSize: "var(--text-sm)",
                      fontWeight: 500,
                      color: "var(--text-primary)",
                      overflow: "hidden",
                      textOverflow: "ellipsis",
                      whiteSpace: "nowrap",
                    }}>
                      {skill.name}
                    </div>
                    {skill.description && (
                      <div style={{
                        fontSize: "var(--text-xs)",
                        color: "var(--text-tertiary)",
                        overflow: "hidden",
                        textOverflow: "ellipsis",
                        whiteSpace: "nowrap",
                      }}>
                        {skill.description}
                      </div>
                    )}
                  </div>
                </button>
              ))}
            </div>
          )}

          <textarea
            ref={textareaRef}
            value={text}
            onChange={(e) => {
              setText(e.target.value);
              checkMention(e.target.value, e.target.selectionStart);
            }}
            onKeyDown={handleKeyDown}
            onBlur={() => {
              // Delay to allow click on popover items
              setTimeout(() => setShowSkillMention(false), 150);
            }}
            placeholder={voice.state === "recording" ? "正在录音..." : voice.state === "transcribing" ? "正在转写..." : "输入消息... (Enter 发送, Shift+Enter 换行, @ 触发技能)"}
            rows={1}
            disabled={voice.state === "transcribing"}
            style={{
              width: "100%",
              padding: "8px 14px",
              background: voice.state === "recording" ? "rgba(239, 68, 68, 0.04)" : "var(--surface-primary)",
              border: voice.state === "recording" ? "1px solid rgba(239, 68, 68, 0.3)" : "1px solid var(--border-primary)",
              borderRadius: "var(--radius-xl)",
              fontSize: "var(--text-sm)",
              color: "var(--text-primary)",
              lineHeight: "var(--leading-normal)",
              resize: "none",
              outline: "none",
              transition: "border-color var(--transition-fast), box-shadow var(--transition-fast)",
              fontFamily: "inherit",
            }}
            onFocus={(e) => {
              if (voice.state !== "recording") {
                e.currentTarget.style.borderColor = "var(--border-focus)";
                e.currentTarget.style.boxShadow = "0 0 0 3px rgba(51, 65, 85, 0.08)";
              }
            }}
          />
        </div>

        {/* Microphone button */}
        <button
          onClick={async () => {
            if (voice.state === "idle") {
              voice.start();
            } else if (voice.state === "recording") {
              const result = await voice.stop();
              handleVoiceResult(result);
            }
          }}
          title={voice.state === "idle" ? "语音输入" : voice.state === "recording" ? "停止录音" : "转写中..."}
          disabled={voice.state === "transcribing"}
          style={{
            width: 36,
            height: 36,
            flexShrink: 0,
            display: "flex",
            alignItems: "center",
            justifyContent: "center",
            border: voice.state === "recording" ? "none" : "1px solid var(--border-primary)",
            borderRadius: "var(--radius-xl)",
            background: voice.state === "recording"
              ? "var(--error)"
              : voice.state === "transcribing"
                ? "var(--surface-primary)"
                : "var(--surface-primary)",
            color: voice.state === "recording"
              ? "#fff"
              : voice.state === "transcribing"
                ? "var(--interactive)"
                : "var(--text-tertiary)",
            cursor: voice.state !== "transcribing" ? "pointer" : "default",
            transition: "all var(--transition-fast)",
            animation: voice.state === "recording" ? "pulse-recording 1.5s ease-in-out infinite" : undefined,
          }}
        >
          {voice.state === "transcribing" ? <Loader2 size={16} className="animate-spin" /> : voice.state === "recording" ? <MicOff size={16} /> : <Mic size={16} />}
        </button>

        {/* Send button — 流式中变为「加入队列」语义 */}
        <button
          onClick={handleSend}
          disabled={!canSend}
          title={isStreaming ? "加入队列（不打断当前任务）" : "发送消息"}
          style={{
            width: 36,
            height: 36,
            flexShrink: 0,
            display: "flex",
            alignItems: "center",
            justifyContent: "center",
            border: canSend ? "none" : "1px solid var(--border-primary)",
            borderRadius: "var(--radius-xl)",
            // 流式中：用 warning 色提示「这是队列操作」而非立即发送
            background: canSend
              ? (isStreaming ? "var(--warning)" : "var(--brand-primary)")
              : "var(--surface-primary)",
            color: canSend
              ? (isStreaming ? "#fff" : "var(--brand-foreground)")
              : "var(--text-tertiary)",
            cursor: canSend ? "pointer" : "default",
            transition: "all var(--transition-fast)",
          }}
        >
          {isStreaming ? <ListPlus size={16} /> : <Send size={16} />}
        </button>

        {/* Stop button */}
        {isStreaming && (
          <button
            onClick={stopStreaming}
            title="停止所有任务"
            style={{
              width: 36,
              height: 36,
              flexShrink: 0,
              display: "flex",
              alignItems: "center",
              justifyContent: "center",
              border: "none",
              borderRadius: "var(--radius-xl)",
              background: "var(--error)",
              color: "#fff",
              cursor: "pointer",
              transition: "all var(--transition-fast)",
            }}
          >
            <Square size={14} />
          </button>
        )}
      </div>
      {voice.error && (
        <div
          role="alert"
          aria-live="polite"
          style={{
            maxWidth: 800,
            margin: "var(--space-2) auto 0",
            padding: "var(--space-2) var(--space-3)",
            border: "1px solid rgba(239, 68, 68, 0.24)",
            borderRadius: "var(--radius-lg)",
            background: "rgba(239, 68, 68, 0.06)",
            color: "var(--error)",
            fontSize: "var(--text-xs)",
            lineHeight: "var(--leading-normal)",
          }}
        >
          {voice.error}
        </div>
      )}
      {pendingMedia.length > 0 && (
        <div style={{ display: "flex", gap: "var(--space-2)", padding: "var(--space-2) var(--space-3)", overflowX: "auto", maxWidth: 800, marginLeft: "auto", marginRight: "auto" }}>
          {pendingMedia.map((media) => (
            <div key={media.id} style={{ position: "relative", flexShrink: 0 }} className="group">
              {media.file.type.startsWith("image/") ? (
                <img
                  src={media.previewUrl}
                  alt={media.file.name}
                  style={{ height: 64, width: 64, objectFit: "cover", borderRadius: "var(--radius-md)", border: "1px solid var(--border-primary)" }}
                />
              ) : (
                <div style={{ height: 64, width: 64, display: "flex", flexDirection: "column", alignItems: "center", justifyContent: "center", borderRadius: "var(--radius-md)", border: "1px solid var(--border-primary)", background: "var(--surface-secondary)", padding: 4, overflow: "hidden" }}>
                  <FileText size={18} style={{ color: "var(--text-tertiary)", marginBottom: 2 }} />
                  <span style={{ fontSize: 8, color: "var(--text-tertiary)", textAlign: "center", lineHeight: 1.2, overflow: "hidden", textOverflow: "ellipsis", display: "-webkit-box", WebkitLineClamp: 2, WebkitBoxOrient: "vertical", wordBreak: "break-all" }}>
                    {media.file.name}
                  </span>
                  <span style={{ fontSize: 7, color: "var(--text-quaternary)" }}>
                    {media.file.size >= 1_000_000 ? `${(media.file.size / 1_000_000).toFixed(1)}M` : `${(media.file.size / 1_000).toFixed(0)}K`}
                  </span>
                </div>
              )}
              {media.status === "uploading" && (
                <div style={{ position: "absolute", inset: 0, background: "rgba(0,0,0,0.3)", display: "flex", alignItems: "center", justifyContent: "center", borderRadius: "var(--radius-md)" }}>
                  <span style={{ color: "#fff", fontSize: 12 }}>...</span>
                </div>
              )}
              {media.status === "error" && (
                <div style={{ position: "absolute", inset: 0, background: "rgba(239,68,68,0.3)", display: "flex", alignItems: "center", justifyContent: "center", borderRadius: "var(--radius-md)" }}>
                  <span style={{ color: "#fff", fontSize: 12 }}>!</span>
                </div>
              )}
              <button
                onClick={() => removeMedia(media.id)}
                style={{
                  position: "absolute",
                  top: -4,
                  right: -4,
                  width: 16,
                  height: 16,
                  borderRadius: "50%",
                  background: "var(--error)",
                  color: "#fff",
                  fontSize: 12,
                  display: "flex",
                  alignItems: "center",
                  justifyContent: "center",
                  border: "none",
                  cursor: "pointer",
                  opacity: 0,
                  transition: "opacity var(--transition-fast)",
                }}
                className="group-hover:!opacity-100"
              >
                ×
              </button>
            </div>
          ))}
        </div>
      )}
    </div>
  );
}
