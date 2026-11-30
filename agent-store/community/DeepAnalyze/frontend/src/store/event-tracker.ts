// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 编码规范：为单语句分支补充花括号、合并重复导入；为单语句循环补充大括号

// =============================================================================
// DeepAnalyze - Chat Event Tracker
// =============================================================================
// 把 SSE 流式事件转换为「时间线事件」(ChatTimelineEvent[]) 的辅助工具。
// 设计目标：
//   1. 每个思考段 / 工具调用 / 工具结果 / 正文段 / 推送内容都是独立事件
//   2. 事件按 SSE 到达顺序追加，渲染时按数组顺序展开
//   3. 增量累积（永不覆盖），消除旧版 length-based dedup 丢字问题
//   4. content_reset 不丢已产生内容：旧事件保留并标 cancelled，下一段新开事件
//   5. 中途消息队列：message_queued/accepted 改变 message.queueState
//
// 该模块是纯函数集合，不持有 React/Zustand 状态，便于测试和复用。
// =============================================================================

import type { ChatTimelineEvent, ChatEventType, ChatEventStatus, MessageInfo, ToolCallInfo, ChatTurnUsage } from "../types/index.js";

/** 生成客户端唯一事件 ID（用于 React key 和幂等去重） */
export function genEventId(prefix = "evt"): string {
  return `${prefix}-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 8)}`;
}

/**
 * EventTracker：每次 sendMessage 创建一个独立实例，跟踪该次 turn 的事件流。
 * 实例内部维护 `events: ChatTimelineEvent[]`，由调用方读出后写入 Zustand。
 */
export class EventTracker {
  private events: ChatTimelineEvent[] = [];
  /** 已收到的 SSE 事件 ID（用于幂等去重，重连重放时不重复添加） */
  private seenSseIds = new Set<string>();
  /** 当前思考/正文段事件 ID（用于追加 delta） */
  private activeThinkingId: string | null = null;
  private activeContentId: string | null = null;
  /** 工具调用 callId → 事件 ID 映射（用于关联 tool_result） */
  private toolCallEvents = new Map<string, string>();
  /** 推送 itemId → 聚合状态（用于分片重组） */
  private pushAggregates = new Map<string, { chunks: string[]; total?: number }>();
  /** 子 Agent subAgentId → 事件 ID 映射 */
  private subagentEvents = new Map<string, string>();
  /** 单调递增序号 */
  private seq = 0;
  /** v0.9.4+: 当前 LLM turn 号（用于按步骤分组）。最后已知 turn。 */
  private currentTurn: number = -1;

  /** 拷贝当前事件列表（用于写入 store）*/
  snapshot(): ChatTimelineEvent[] {
    return this.events.map((e) => ({ ...e, children: e.children?.map((c) => ({ ...c })) }));
  }

  /** 已收到的 SSE id 是否处理过（用于幂等去重）*/
  hasSeenSseId(sseId: string | undefined | null): boolean {
    if (!sseId) { return false; }
    return this.seenSseIds.has(sseId);
  }

  /** 标记 SSE id 已处理 */
  markSeenSseId(sseId: string | undefined | null): void {
    if (sseId) { this.seenSseIds.add(sseId); }
  }

  /** Restore a persisted timeline so incremental replay can append to it. */
  restore(events: ChatTimelineEvent[]): void {
    this.reset();
    this.events = events.map((event) => ({
      ...event,
      meta: event.meta ? { ...event.meta } : undefined,
      children: event.children?.map((child) => ({ ...child })),
    }));

    for (const event of this.events) {
      const trailingNumber = /(\d+)$/.exec(event.id);
      if (trailingNumber) {
        this.seq = Math.max(this.seq, Number(trailingNumber[1]));
      }
      if (event.type === "tool_call" && event.meta?.toolCallId) {
        this.toolCallEvents.set(event.meta.toolCallId, event.id);
      }
      if (event.type === "subagent" && event.meta?.subAgentId) {
        this.subagentEvents.set(event.meta.subAgentId, event.id);
      }
      if (event.meta?.turn !== undefined) {
        this.currentTurn = event.meta.turn;
      }
    }

    for (let i = this.events.length - 1; i >= 0; i--) {
      const event = this.events[i];
      if (event.type === "thinking" && event.status === "streaming") {
        this.activeThinkingId = event.id;
        break;
      }
    }
    for (let i = this.events.length - 1; i >= 0; i--) {
      const event = this.events[i];
      if (event.type === "content" && event.status === "streaming") {
        this.activeContentId = event.id;
        break;
      }
    }
  }

  /** Clear tracker state before a full replay rebuild. */
  reset(): void {
    this.events = [];
    this.seenSseIds.clear();
    this.activeThinkingId = null;
    this.activeContentId = null;
    this.toolCallEvents.clear();
    this.pushAggregates.clear();
    this.subagentEvents.clear();
    this.seq = 0;
    this.currentTurn = -1;
  }

  private nextId(): string {
    return `evt-${++this.seq}`;
  }

  // --- 思考段 ---

  thinkingStart(startedAt = Date.now(), reason?: string, turn?: number): void {
    if (this.activeThinkingId) { this.thinkingEnd(); }
    if (turn !== undefined) { this.currentTurn = turn; }
    const id = this.nextId();
    this.events.push({
      id,
      type: "thinking",
      text: "",
      status: "streaming",
      startedAt,
      meta: {
        ...(reason ? { thinkingReason: reason } : {}),
        ...(this.currentTurn >= 0 ? { turn: this.currentTurn } : {}),
      },
    });
    this.activeThinkingId = id;
  }

  thinkingDelta(text: string, turn?: number): void {
    if (!text) { return; }
    if (turn !== undefined) { this.currentTurn = turn; }
    if (!this.activeThinkingId) { this.thinkingStart(Date.now(), undefined, turn); }
    const evt = this.events.find((e) => e.id === this.activeThinkingId);
    if (evt) {
      evt.text += text;
      if (this.currentTurn >= 0 && evt.meta) { evt.meta.turn = this.currentTurn; }
    }
  }

  thinkingEnd(durationMs?: number): void {
    if (!this.activeThinkingId) { return; }
    const evt = this.events.find((e) => e.id === this.activeThinkingId);
    if (evt) {
      evt.status = "complete";
      evt.completedAt = Date.now();
      if (durationMs !== undefined) { evt.durationMs = durationMs; }
      else if (evt.startedAt) { evt.durationMs = evt.completedAt - evt.startedAt; }
    }
    this.activeThinkingId = null;
  }

  // --- 正文段 ---

  contentStart(startedAt = Date.now(), turn?: number): void {
    if (this.activeContentId) { this.contentEnd(); }
    if (turn !== undefined) { this.currentTurn = turn; }
    const id = this.nextId();
    this.events.push({
      id,
      type: "content",
      text: "",
      status: "streaming",
      startedAt,
      meta: this.currentTurn >= 0 ? { turn: this.currentTurn } : undefined,
    });
    this.activeContentId = id;
  }

  contentDelta(text: string, turn?: number): void {
    if (!text) { return; }
    if (turn !== undefined) { this.currentTurn = turn; }
    if (!this.activeContentId) { this.contentStart(Date.now(), turn); }
    const evt = this.events.find((e) => e.id === this.activeContentId);
    if (evt) {
      evt.text += text;
      if (this.currentTurn >= 0) {
        evt.meta = evt.meta || {};
        evt.meta.turn = this.currentTurn;
      }
    }
  }

  contentEnd(durationMs?: number): void {
    if (!this.activeContentId) { return; }
    const evt = this.events.find((e) => e.id === this.activeContentId);
    if (evt) {
      evt.status = "complete";
      evt.completedAt = Date.now();
      if (durationMs !== undefined) { evt.durationMs = durationMs; }
      else if (evt.startedAt) { evt.durationMs = evt.completedAt - evt.startedAt; }
    }
    this.activeContentId = null;
  }

  /**
   * content_reset 处理：标记当前段为 cancelled（保留可查看），下一段将新开。
   * 这修复了旧版「清空 content 但不清 thinkingContent」的错配问题。
   */
  contentReset(): void {
    if (this.activeContentId) {
      const evt = this.events.find((e) => e.id === this.activeContentId);
      if (evt) {
        evt.status = "cancelled";
        evt.completedAt = Date.now();
        if (evt.startedAt) { evt.durationMs = evt.completedAt - evt.startedAt; }
      }
      this.activeContentId = null;
    }
    if (this.activeThinkingId) {
      const evt = this.events.find((e) => e.id === this.activeThinkingId);
      if (evt) {
        evt.status = "cancelled";
        evt.completedAt = Date.now();
        if (evt.startedAt) { evt.durationMs = evt.completedAt - evt.startedAt; }
      }
      this.activeThinkingId = null;
    }
  }

  // --- 工具调用 ---

  toolCallStart(callId: string, toolName: string, args?: unknown, turn?: number): void {
    // 若 callId 已存在，跳过（幂等）
    if (this.toolCallEvents.has(callId)) { return; }
    if (turn !== undefined) { this.currentTurn = turn; }
    const id = this.nextId();
    this.events.push({
      id,
      type: "tool_call",
      text: "",
      status: "streaming",
      startedAt: Date.now(),
      meta: {
        toolName, toolCallId: callId, toolArgs: args,
        ...(this.currentTurn >= 0 ? { turn: this.currentTurn } : {}),
      },
    });
    this.toolCallEvents.set(callId, id);
  }

  toolCallEnd(callId: string, argsFull?: unknown): void {
    const id = this.toolCallEvents.get(callId);
    if (!id) { return; }
    const evt = this.events.find((e) => e.id === id);
    if (evt && argsFull !== undefined) {
      evt.meta = { ...evt.meta, toolArgs: argsFull };
    }
  }

  toolExecEnd(callId: string, status: "completed" | "error" | "unavailable", durationMs?: number, errorMessage?: string): void {
    const id = this.toolCallEvents.get(callId);
    if (!id) { return; }
    const evt = this.events.find((e) => e.id === id);
    if (evt) {
      evt.status = status === "unavailable" ? "unavailable" : status === "error" ? "error" : "complete";
      evt.completedAt = Date.now();
      if (durationMs !== undefined) { evt.durationMs = durationMs; }
      else if (evt.startedAt) { evt.durationMs = evt.completedAt - evt.startedAt; }
      if (errorMessage) { evt.meta = { ...evt.meta, errorMessage }; }
    }
  }

  // --- 工具结果（独立的 tool_result 事件） ---

  toolResultStart(callId: string, contentType?: string): void {
    const id = this.nextId();
    this.events.push({
      id,
      type: "tool_result",
      text: "",
      status: "streaming",
      startedAt: Date.now(),
      meta: { toolCallId: callId, contentType },
    });
  }

  toolResultDelta(callId: string, text: string): void {
    if (!text) { return; }
    // 找最后一个属于该 callId 的 tool_result 事件
    for (let i = this.events.length - 1; i >= 0; i--) {
      const e = this.events[i];
      if (e.type === "tool_result" && e.meta?.toolCallId === callId && e.status === "streaming") {
        e.text += text;
        return;
      }
    }
    // 没找到则新开一个
    this.toolResultStart(callId);
    const last = this.events[this.events.length - 1];
    if (last) { last.text += text; }
  }

  toolResultEnd(callId: string, length?: number): void {
    for (let i = this.events.length - 1; i >= 0; i--) {
      const e = this.events[i];
      if (e.type === "tool_result" && e.meta?.toolCallId === callId && e.status === "streaming") {
        e.status = "complete";
        e.completedAt = Date.now();
        if (e.startedAt) { e.durationMs = e.completedAt - e.startedAt; }
        return;
      }
    }
  }

  // --- 推送内容 ---

  pushContent(item: {
    pushType: string;
    itemId?: string;
    title?: string;
    summary?: string;
    contentType?: string;
    content?: string;
    metadata?: Record<string, unknown>;
    timestamp?: string;
  }): void {
    const itemId = item.itemId || `push-${++this.seq}`;
    this.events.push({
      id: this.nextId(),
      type: "pushed",
      text: item.content || "",
      status: "complete",
      startedAt: Date.now(),
      completedAt: Date.now(),
      meta: {
        pushType: item.pushType,
        itemId,
        title: item.title,
        summary: item.summary,
        contentType: item.contentType,
        metadata: item.metadata,
      },
    });
  }

  /**
   * 推送内容分片：按 itemId 聚合，所有分片到齐后合成一个事件。
   */
  pushContentChunk(itemId: string, chunkIndex: number, chunkCount: number, chunk: string, totalSize?: number): void {
    let agg = this.pushAggregates.get(itemId);
    if (!agg) {
      agg = { chunks: [], total: totalSize };
      this.pushAggregates.set(itemId, agg);
    }
    // 确保分片按序填入
    while (agg.chunks.length < chunkIndex) {
agg.chunks.push("");
    }
    agg.chunks[chunkIndex] = chunk;
    if (totalSize !== undefined) { agg.total = totalSize; }

    // 检查是否到齐
    if (agg.chunks.length === chunkCount && agg.chunks.every((c) => typeof c === "string" && c.length > 0)) {
      this.events.push({
        id: this.nextId(),
        type: "pushed",
        text: agg.chunks.join(""),
        status: "complete",
        startedAt: Date.now(),
        completedAt: Date.now(),
        meta: {
          pushType: "report",
          itemId,
          contentType: "markdown",
          metadata: { chunked: true, totalSize: agg.total },
        },
      });
      this.pushAggregates.delete(itemId);
    }
  }

  // --- 子 Agent 时间线 ---

  subagentStart(subAgentId: string, subAgentType: string, parentTaskId?: string, goal?: string): void {
    if (this.subagentEvents.has(subAgentId)) { return; }
    const id = this.nextId();
    this.events.push({
      id,
      type: "subagent",
      text: "",
      status: "streaming",
      startedAt: Date.now(),
      meta: { subAgentId, subAgentType, parentTaskId, goal },
      children: [],
    });
    this.subagentEvents.set(subAgentId, id);
  }

  /**
   * 把一个事件追加到指定子 Agent 的时间线（用于多 Agent 场景）。
   * 若 subAgentId 未知则忽略（调用方应先发 subagent_start）。
   */
  appendSubagentChild(subAgentId: string, child: ChatTimelineEvent): void {
    const id = this.subagentEvents.get(subAgentId);
    if (!id) { return; }
    const evt = this.events.find((e) => e.id === id);
    if (evt) {
      evt.children = evt.children || [];
      evt.children.push(child);
    }
  }

  subagentEnd(subAgentId: string, status: "completed" | "failed" | "cancelled", durationMs?: number, summary?: string): void {
    const id = this.subagentEvents.get(subAgentId);
    if (!id) { return; }
    const evt = this.events.find((e) => e.id === id);
    if (evt) {
      evt.status = status === "failed" || status === "cancelled" ? "cancelled" : "complete";
      evt.completedAt = Date.now();
      if (durationMs !== undefined) { evt.durationMs = durationMs; }
      else if (evt.startedAt) { evt.durationMs = evt.completedAt - evt.startedAt; }
      if (summary) { evt.text = summary; }
    }
    this.subagentEvents.delete(subAgentId);
  }

  // --- 每轮用量 ---

  turnUsage(turn: number, usage: ChatTurnUsage): void {
    const now = Date.now();
    this.events.push({
      id: this.nextId(),
      type: "usage",
      text: "",
      status: "complete",
      startedAt: now,
      completedAt: now,
      meta: {
        turn,
        usage: {
          inputTokens: usage.inputTokens ?? 0,
          outputTokens: usage.outputTokens ?? 0,
          ...(usage.cachedTokens !== undefined ? { cachedTokens: usage.cachedTokens } : {}),
          ...(usage.cacheCreationTokens !== undefined ? { cacheCreationTokens: usage.cacheCreationTokens } : {}),
          ...(usage.cacheReadTokens !== undefined ? { cacheReadTokens: usage.cacheReadTokens } : {}),
          ...(usage.estimatedCostUsd !== undefined ? { estimatedCostUsd: usage.estimatedCostUsd } : {}),
        },
      },
    });
  }

  // --- 终态 ---

  /**
   * 任务结束时，把所有还在 streaming 的事件标记为 cancelled（保留可查看）。
   * 避免半截状态卡在 UI 上。
   */
  finalize(): void {
    for (const evt of this.events) {
      if (evt.status === "streaming") {
        evt.status = "cancelled";
        evt.completedAt = Date.now();
        if (evt.startedAt && !evt.durationMs) { evt.durationMs = evt.completedAt - evt.startedAt; }
      }
    }
    this.activeThinkingId = null;
    this.activeContentId = null;
  }

  /** 调试用：当前事件数量 */
  size(): number {
    return this.events.length;
  }

  /**
   * v0.9.4+: 获取「最终回答」文本。
   * 规则：最后一个 type=content 的事件（且非 cancelled）。
   * 用于覆盖旧逻辑中合并所有 turn text 的问题——只保留最终 turn 的回答。
   * 如果没有 content 事件，返回空字符串（调用方应降级到旧 m.content）。
   */
  getFinalAnswerText(): string {
    for (let i = this.events.length - 1; i >= 0; i--) {
      const e = this.events[i];
      if (e.type === "content" && e.status !== "cancelled" && e.text) {
        return e.text;
      }
    }
    return "";
  }

  /**
   * v0.9.4+: 判断某个 content 事件是否是「最终回答」。
   * 规则：它是最后一个非 cancelled 的 content 事件。
   */
  isFinalAnswer(eventId: string): boolean {
    for (let i = this.events.length - 1; i >= 0; i--) {
      const e = this.events[i];
      if (e.type === "content" && e.status !== "cancelled") {
        return e.id === eventId;
      }
    }
    return false;
  }
}

// =============================================================================
// 派生工具：从 events[] 计算等价的旧字段（content / thinkingContent / toolCalls）
// =============================================================================


/**
 * 从时间线事件派生等价的旧字段，便于向后兼容（旧组件读取 content/thinkingContent）。
 * 当 events 非空时调用此函数生成派生字段；events 为空时返回空值。
 */
export function deriveLegacyFields(events: ChatTimelineEvent[] | undefined): {
  content: string;
  thinkingContent: string;
  toolCalls: ToolCallInfo[];
} {
  if (!events || events.length === 0) {
    return { content: "", thinkingContent: "", toolCalls: [] };
  }
  let content = "";
  let thinkingContent = "";
  const toolCalls: ToolCallInfo[] = [];
  for (const evt of events) {
    if (evt.type === "content" && evt.status !== "cancelled") {
      content += evt.text;
    } else if (evt.type === "thinking" && evt.status !== "cancelled") {
      thinkingContent += evt.text;
    } else if (evt.type === "tool_call") {
      toolCalls.push({
        id: evt.meta?.toolCallId || evt.id,
        toolName: evt.meta?.toolName || "(unknown)",
        input: (evt.meta?.toolArgs as Record<string, unknown>) || {},
        status: evt.status === "unavailable" ? "unavailable" : evt.status === "complete" ? "completed" : evt.status === "error" ? "error" : "running",
        startedAt: evt.startedAt ? new Date(evt.startedAt).toISOString() : undefined,
        completedAt: evt.completedAt ? new Date(evt.completedAt).toISOString() : undefined,
      });
    }
  }
  return { content, thinkingContent, toolCalls };
}

/**
 * 把一个旧版 MessageInfo（无 events）转换为带 events 的版本。
 * 用于从服务端拉取的历史消息兼容新 UI。
 */
export function legacyMessageToEvents(message: MessageInfo): ChatTimelineEvent[] {
  const events: ChatTimelineEvent[] = [];
  let seq = 0;
  const nextId = () => `legacy-evt-${message.id}-${++seq}`;

  if (message.thinkingContent) {
    events.push({
      id: nextId(),
      type: "thinking",
      text: message.thinkingContent,
      status: "complete",
      startedAt: new Date(message.createdAt).getTime(),
    });
  }
  if (message.toolCalls && message.toolCalls.length > 0) {
    for (const tc of message.toolCalls) {
      events.push({
        id: nextId(),
        type: "tool_call",
        text: "",
        status: tc.status === "unavailable" ? "unavailable" : tc.status === "running" ? "streaming" : tc.status === "error" ? "error" : "complete",
        startedAt: tc.startedAt ? new Date(tc.startedAt).getTime() : undefined,
        completedAt: tc.completedAt ? new Date(tc.completedAt).getTime() : undefined,
        meta: { toolName: tc.toolName, toolCallId: tc.id, toolArgs: tc.input, errorMessage: undefined },
      });
      if (tc.output) {
        events.push({
          id: nextId(),
          type: "tool_result",
          text: tc.output,
          status: "complete",
          startedAt: tc.completedAt ? new Date(tc.completedAt).getTime() : undefined,
          meta: { toolCallId: tc.id },
        });
      }
    }
  }
  if (message.pushedContents && message.pushedContents.length > 0) {
    for (const pc of message.pushedContents) {
      events.push({
        id: nextId(),
        type: "pushed",
        text: pc.data || "",
        status: "complete",
        startedAt: pc.timestamp ? new Date(pc.timestamp).getTime() : undefined,
        meta: {
          pushType: pc.type,
          title: pc.title,
          contentType: pc.type === "code" ? "text" : pc.type === "table" ? "text" : "markdown",
          metadata: {
            fileName: pc.fileName,
            fileSize: pc.fileSize,
            mimeType: pc.mimeType,
            downloadUrl: pc.downloadUrl,
            format: pc.format,
            timestamp: pc.timestamp,
          },
        },
      });
    }
  }
  if (message.content) {
    events.push({
      id: nextId(),
      type: "content",
      text: message.content,
      status: "complete",
      startedAt: new Date(message.createdAt).getTime(),
    });
  }
  return events;
}

/**
 * 兼容辅助：确保 message.events 存在。若不存在但有旧字段，则从旧字段派生。
 * 用于 MessageItem 渲染前确保数据结构一致。
 */
export function ensureEvents(message: MessageInfo): ChatTimelineEvent[] {
  if (message.events && message.events.length > 0) { return message.events; }
  return legacyMessageToEvents(message);
}
