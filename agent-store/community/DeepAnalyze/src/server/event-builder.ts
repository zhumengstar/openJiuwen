import { isToolResultError } from '../services/agent/tool-result-status.js';
// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 编码规范：为单语句分支补充花括号；为 switch 补充显式 default 分支

// =============================================================================
// DeepAnalyze - Server-side Event Tracker (v0.9.4+)
// =============================================================================
// 镜像前端 EventTracker 的逻辑，在后端从 AgentEvent 流构建 ChatTimelineEvent[]。
// 在 agent run 完成时调用 buildTimeline，把结果保存到 message.metadata.events。
//
// 这样即使前端 SSE 连接断开（刷新/切换页面），events 仍然持久化。
// =============================================================================

export interface ServerTimelineEvent {
  id: string;
  type: "thinking" | "tool_call" | "tool_result" | "content" | "pushed" | "subagent";
  text: string;
  status: "streaming" | "complete" | "error" | "cancelled";
  startedAt?: number;
  completedAt?: number;
  durationMs?: number;
  meta?: {
    toolName?: string;
    toolCallId?: string;
    toolArgs?: unknown;
    errorMessage?: string;
    pushType?: string;
    itemId?: string;
    title?: string;
    contentType?: string;
    metadata?: Record<string, unknown>;
    subAgentId?: string;
    subAgentType?: string;
    parentTaskId?: string;
    goal?: string;
    thinkingReason?: string;
    turn?: number;
  };
  children?: ServerTimelineEvent[];
}

/**
 * 从 taskEventBuffer 的 BufferedEvent[] 构建 ChatTimelineEvent[]。
 * BufferedEvent 格式: { id, event, data, timestamp, seq }
 */
export function buildTimelineFromBuffer(
  bufferedEvents: Array<{ id: string; event: string; data: unknown; timestamp: number }>,
): ServerTimelineEvent[] {
  const events: ServerTimelineEvent[] = [];
  let activeThinkingId: string | null = null;
  let activeContentId: string | null = null;
  const toolCallMap = new Map<string, string>(); // callId → event index
  let seq = 0;
  const nextId = () => `srv-evt-${++seq}`;

  for (const be of bufferedEvents) {
    const d = (be.data || {}) as Record<string, any>;
    const turn = typeof d.turn === "number" ? d.turn : undefined;

    switch (be.event) {
      case "thinking_start": {
        if (activeThinkingId) {
          const e = events.find(e => e.id === activeThinkingId);
          if (e) {
            e.status = "complete";
            e.completedAt = be.timestamp;
            if (e.startedAt) { e.durationMs = be.timestamp - e.startedAt; }
          }
        }
        const id = nextId();
        events.push({
          id, type: "thinking", text: "", status: "streaming",
          startedAt: be.timestamp,
          meta: { turn },
        });
        activeThinkingId = id;
        break;
      }
      case "thinking_delta": {
        if (!activeThinkingId) {
          const id = nextId();
          events.push({
            id, type: "thinking", text: "", status: "streaming",
            startedAt: be.timestamp, meta: { turn },
          });
          activeThinkingId = id;
        }
        const e = events.find(e => e.id === activeThinkingId);
        if (e) {
          e.text += d.delta || "";
          if (turn !== undefined) { e.meta = e.meta || {}; e.meta.turn = turn; }
        }
        break;
      }
      case "thinking_end": {
        if (activeThinkingId) {
          const e = events.find(e => e.id === activeThinkingId);
          if (e) {
            e.status = "complete";
            e.completedAt = be.timestamp;
            if (d.durationMs !== undefined) { e.durationMs = d.durationMs; }
            else if (e.startedAt) { e.durationMs = be.timestamp - e.startedAt; }
          }
          activeThinkingId = null;
        }
        break;
      }
      case "content_start": {
        if (activeContentId) {
          const e = events.find(e => e.id === activeContentId);
          if (e) {
            e.status = "complete";
            e.completedAt = be.timestamp;
            if (e.startedAt) { e.durationMs = be.timestamp - e.startedAt; }
          }
        }
        const id = nextId();
        events.push({
          id, type: "content", text: "", status: "streaming",
          startedAt: be.timestamp, meta: { turn },
        });
        activeContentId = id;
        break;
      }
      case "content_delta":
      case "text_delta": {
        if (!activeContentId) {
          const id = nextId();
          events.push({
            id, type: "content", text: "", status: "streaming",
            startedAt: be.timestamp, meta: { turn },
          });
          activeContentId = id;
        }
        const e = events.find(e => e.id === activeContentId);
        if (e) {
          e.text += d.delta || "";
          if (turn !== undefined) { e.meta = e.meta || {}; e.meta.turn = turn; }
        }
        break;
      }
      case "content_end": {
        if (activeContentId) {
          const e = events.find(e => e.id === activeContentId);
          if (e) {
            e.status = "complete";
            e.completedAt = be.timestamp;
            if (d.durationMs !== undefined) { e.durationMs = d.durationMs; }
            else if (e.startedAt) { e.durationMs = be.timestamp - e.startedAt; }
          }
          activeContentId = null;
        }
        break;
      }
      case "content_reset": {
        // 标记当前 content 为 cancelled
        if (activeContentId) {
          const e = events.find(e => e.id === activeContentId);
          if (e) {
            e.status = "cancelled";
            e.completedAt = be.timestamp;
          }
          activeContentId = null;
        }
        break;
      }
      case "tool_call": {
        // 关闭任何打开的 thinking/content 段
        if (activeThinkingId) {
          const e = events.find(e => e.id === activeThinkingId);
          if (e) {
            e.status = "complete";
            e.completedAt = be.timestamp;
            if (e.startedAt) { e.durationMs = be.timestamp - e.startedAt; }
          }
          activeThinkingId = null;
        }
        if (activeContentId) {
          const e = events.find(e => e.id === activeContentId);
          if (e) {
            e.status = "complete";
            e.completedAt = be.timestamp;
            if (e.startedAt) { e.durationMs = be.timestamp - e.startedAt; }
          }
          activeContentId = null;
        }
        const callId = d.id as string;
        if (callId && !toolCallMap.has(callId)) {
          const id = nextId();
          events.push({
            id, type: "tool_call", text: "", status: "streaming",
            startedAt: be.timestamp,
            meta: {
              toolName: d.toolName,
              toolCallId: callId,
              toolArgs: d.input,
              turn,
            },
          });
          toolCallMap.set(callId, id);
        }
        break;
      }
      case "tool_result": {
        const callId = d.id as string;
        const eventId = callId ? toolCallMap.get(callId) : undefined;
        if (eventId) {
          const e = events.find(e => e.id === eventId);
          if (e) {
            const outputStr = typeof d.output === "string" ? d.output : JSON.stringify(d.output || "");
            const isError = isToolResultError(d.output ?? d.result, d.status, d.isError);
            e.status = isError ? "error" : "complete";
            e.completedAt = be.timestamp;
            if (e.startedAt) { e.durationMs = be.timestamp - e.startedAt; }
          }
          const observation: ServerTimelineEvent = {
            id: nextId(),
            type: "tool_result",
            text: typeof d.output === "string" ? d.output : JSON.stringify(d.output || ""),
            status: isToolResultError(d.output ?? d.result, d.status, d.isError) ? "error" : "complete",
            startedAt: be.timestamp,
            completedAt: be.timestamp,
            meta: { toolCallId: callId },
          };
          const existing = events.find(event => event.type === 'tool_result' && event.meta?.toolCallId === callId);
          if(existing){Object.assign(existing,observation,{id:existing.id});} else {events.push(observation);}
        }
        break;
      }
      case "push_content": {
        events.push({
          id: nextId(),
          type: "pushed",
          text: d.data || "",
          status: "complete",
          startedAt: be.timestamp,
          completedAt: be.timestamp,
          meta: {
            pushType: d.type,
            title: d.title,
            metadata: {
              fileName: d.fileName,
              fileSize: d.fileSize,
              mimeType: d.mimeType,
              downloadUrl: d.downloadUrl,
              format: d.format,
              timestamp: d.timestamp,
            },
          },
        });
        break;
      }
      case "done":
      case "complete":
      case "error":
      case "cancelled": {
        // 关闭所有 streaming 事件
        const taskStatus = d.status ?? (be.event === "error" ? "failed" : be.event === "cancelled" ? "cancelled" : "completed");
        const terminal = ["completed", "failed", "cancelled"].includes(taskStatus);
        for (const e of events) {
          // A suspended question keeps its pending tool open for continuation.
          if (e.status === "streaming" && (terminal || e.type !== "tool_call")) {
            e.status = taskStatus === "failed" ? "error" : taskStatus === "cancelled" ? "cancelled" : "complete";
            e.completedAt = be.timestamp;
            if (e.startedAt && !e.durationMs) { e.durationMs = be.timestamp - e.startedAt; }
          }
        }
        activeThinkingId = null;
        activeContentId = null;
        break;
      }
      // 忽略 progress, turn_usage, turn, start, advisory_limit_reached, compaction 等
    default: break;
    }
  }

  return events;
}
