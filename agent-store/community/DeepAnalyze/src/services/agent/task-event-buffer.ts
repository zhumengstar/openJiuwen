// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 编码规范：为单语句分支补充花括号

// =============================================================================
// DeepAnalyze - Task Event Buffer
// =============================================================================
// In-memory per-task event buffer that decouples agent execution from SSE
// connections. Allows clients to disconnect and reconnect without losing
// events, enabling persistent agent tasks across page refreshes.
//
// v0.9.4+ 扩展：
// - 每个事件带单调递增 ID（`{taskId}-{seq}` 格式），便于客户端 Last-Event-ID 重连
// - 提供 getEventsSince(taskId, lastEventId) 用于断线重放
// - 兼容旧的 getEvents() / subscribe() 接口，老代码无需改动
// =============================================================================

/** Maximum events retained per task before evicting old content_deltas. */
const MAX_EVENTS_PER_TASK = 5000;

/** Events that should never be evicted (important for result integrity). */
const PROTECTED_EVENTS = new Set([
  "push_content",
  "push_content_chunk",
  // ask_user (and its answered marker) are required to rebuild permission /
  // question dialogs on replay. Evicting them loses the only channel that
  // resumes an awaiting_answer task — the dialog can never be re-presented.
  "ask_user",
  "ask_user_answered",
  "complete",
  "done",
  "error",
  "cancelled",
  "workflow_complete",
  "workflow_event",
  "workflow_start",
  "subagent_start",
  "subagent_end",
  "message_queued",
  "message_accepted",
]);

/** How long (ms) to keep a completed task's buffer before garbage-collecting. */
const COMPLETED_TTL_MS = 30 * 60 * 1000; // 30 minutes (long tasks need more replay time)

/** A buffered SSE event with its type, serialized data, and unique id. */
export interface BufferedEvent {
  /** 全局唯一的 SSE 事件 ID，格式 `{taskId}-{seq}` */
  id: string;
  /** Java resume cursor, independent of the internal ordering id. */
  externalId: string | null;
  event: string;
  data: unknown;
  timestamp: number;
  /** 本 task 内的单调递增序号（从 1 开始）*/
  seq: number;
}

type Subscriber = (event: string, data: unknown, id: string, externalId: string | null) => void;

interface TaskBuffer {
  events: BufferedEvent[];
  /** 下一个事件的 seq（从 1 开始递增）*/
  nextSeq: number;
  completed: boolean;
  completedAt: number;
  subscribers: Set<Subscriber>;
  proxyOnly?: boolean;
}

/**
 * Singleton event buffer for decoupling agent execution from HTTP connections.
 * Agent onEvent callbacks push events here; SSE streams subscribe to receive them.
 */
class TaskEventBuffer {
  private buffers = new Map<string, TaskBuffer>();
  private gcTimer: ReturnType<typeof setInterval> | null = null;

  constructor() {
    // Periodically garbage-collect completed buffers older than COMPLETED_TTL_MS
    this.gcTimer = setInterval(() => this.gc(), 60_000);
    // Don't prevent process shutdown
    if (this.gcTimer.unref) { this.gcTimer.unref(); }
  }

  /**
   * Push an event for a task. All current subscribers are notified immediately.
   * Returns the generated event ID.
   */
  push(taskId: string, event: string, data: unknown, remoteEventId?: string): string {
    let buf = this.buffers.get(taskId);
    if (!buf) {
      buf = { events: [], nextSeq: 1, completed: false, completedAt: 0, subscribers: new Set() };
      this.buffers.set(taskId, buf);
    }

    const seq = buf.nextSeq++;
    const id = `${taskId}-${seq}`;
    const hasRemoteId = remoteEventId !== undefined || buf.events.some((item) => item.externalId !== null);
    const externalId = remoteEventId ?? (hasRemoteId ? null : id);
    const entry: BufferedEvent = { id, externalId, event, data, timestamp: Date.now(), seq };
    buf.events.push(entry);

    // Enforce cap: evict oldest content_delta events first, protect important events
    if (buf.events.length > MAX_EVENTS_PER_TASK) {
      // Strategy 1: Remove oldest content_delta (most common, least valuable for replay)
      const deltaIdx = buf.events.findIndex(
        (e) =>
          (e.event === "content_delta" ||
            e.event === "thinking_delta" ||
            e.event === "tool_result_delta") &&
          !PROTECTED_EVENTS.has(e.event)
      );
      if (deltaIdx >= 0) {
        buf.events.splice(deltaIdx, 1);
      } else {
        // Strategy 2: Remove oldest non-protected event
        const nonProtectedIdx = buf.events.findIndex((e) => !PROTECTED_EVENTS.has(e.event));
        if (nonProtectedIdx >= 0) {
          buf.events.splice(nonProtectedIdx, 1);
        } else {
          // All events are protected — shouldn't happen, but drop oldest as last resort
          buf.events.shift();
        }
      }
    }

    // Notify all subscribers (include id for SSE layer to emit `id:` field)
    for (const cb of buf.subscribers) {
      try {
        cb(event, data, id, externalId);
      } catch {
        // Subscriber errors shouldn't crash the buffer
      }
    }

    return id;
  }

  /**
   * Subscribe to live events for a task. Returns an unsubscribe function.
   * Callback signature: (event, data, id)
   */
  subscribe(taskId: string, callback: Subscriber): () => void {
    let buf = this.buffers.get(taskId);
    if (!buf) {
      buf = { events: [], nextSeq: 1, completed: false, completedAt: 0, subscribers: new Set() };
      this.buffers.set(taskId, buf);
    }
    buf.subscribers.add(callback);
    return () => {
      buf!.subscribers.delete(callback);
    };
  }

  /**
   * Get all buffered events for a task (for replay on reconnect).
   */
  getEvents(taskId: string): BufferedEvent[] {
    const buf = this.buffers.get(taskId);
    return buf ? [...buf.events] : [];
  }

  /** First externally visible SSE id usable as a full-replay detection marker. */
  getFirstEventId(taskId: string): string | null {
    const buf = this.buffers.get(taskId);
    return buf?.events.find((event) => event.externalId !== null)?.externalId ?? null;
  }

  /** Latest externally visible SSE id safe to persist as a resume cursor. */
  getLastEventId(taskId: string): string | null {
    const events = this.getEvents(taskId);
    for (let i = events.length - 1; i >= 0; i--) {
      if (events[i].externalId !== null) {
        return events[i].externalId;
      }
    }
    return null;
  }

  /**
   * Get events after the given lastEventId (exclusive).
   * Used for Last-Event-ID resume on reconnect.
   * If lastEventId is unknown or belongs to a different task, returns all events.
   */
  getEventsSince(taskId: string, lastEventId: string | null | undefined): BufferedEvent[] {
    const buf = this.buffers.get(taskId);
    if (!buf) { return []; }
    if (!lastEventId) { return [...buf.events]; }
    const hasRemoteId = buf.events.some((e) => e.externalId !== null);
    const idx = buf.events.findIndex((e) =>
      e.externalId !== null
        ? e.externalId === lastEventId
        : !hasRemoteId && e.id === lastEventId,
    );
    if (idx === -1) {
      // ID not found (e.g., evicted or server restarted) — return all events
      // so client gets a consistent (possibly duplicate-tolerant) replay.
      return [...buf.events];
    }
    return buf.events.slice(idx + 1);
  }

  /**
   * Check whether a task buffer exists.
   */
  has(taskId: string): boolean {
    const buffer = this.buffers.get(taskId);
    return !!buffer && !buffer.proxyOnly;
  }

  /** Answering a paused Java task starts a new remote stream segment. */
  clearCompleted(taskId: string): void {
    const buffer = this.buffers.get(taskId);
    // An answer may arrive before the initial POST writes its awaiting done.
    // Keep that segment for its existing subscriber, but route every new
    // connection to Java instead of replaying the obsolete paused segment.
    if (buffer) { buffer.proxyOnly = true; }
  }

  /**
   * Check whether a task has completed.
   */
  isCompleted(taskId: string): boolean {
    const buf = this.buffers.get(taskId);
    return buf?.completed ?? false;
  }

  /**
   * Mark a task as completed. The buffer is retained for COMPLETED_TTL_MS
   * to allow late reconnections.
   */
  markCompleted(taskId: string): void {
    const buf = this.buffers.get(taskId);
    if (buf) {
      buf.completed = true;
      buf.completedAt = Date.now();
    }
  }

  /** Garbage-collect expired completed buffers. */
  private gc(): void {
    const now = Date.now();
    for (const [id, buf] of this.buffers) {
      if (buf.completed && now - buf.completedAt > COMPLETED_TTL_MS) {
        this.buffers.delete(id);
      }
    }
  }

  /** Cleanup for tests or graceful shutdown. */
  destroy(): void {
    if (this.gcTimer) {
      clearInterval(this.gcTimer);
      this.gcTimer = null;
    }
    this.buffers.clear();
  }
}

/** Global singleton instance. */
export const taskEventBuffer = new TaskEventBuffer();
