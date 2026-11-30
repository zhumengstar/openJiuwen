// Copyright 2025-2026 钟河东 <zhonghedong@qq.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

export const DEFAULT_AGENT_MAX_CONCURRENT_RUNS = 32;
export const DEFAULT_AGENT_MAX_CONCURRENT_PER_SESSION = 3;
export const DEFAULT_REMOTE_AGENT_MAX_CONCURRENT_PER_SESSION = 1;

export type AgentRunQueueReason = "global_limit" | "session_limit" | "session_busy";

export interface AgentRunQueueUpdate {
  reason: AgentRunQueueReason;
  ahead: number;
  running: number;
  limit: number;
}

export interface AgentRunSlotTicket {
  release: () => void;
}

interface AgentRunSlotAcquireOptions {
  canAdmit?: () => boolean;
  onQueueUpdate?: (update: AgentRunQueueUpdate) => void;
}

interface AgentRunQueueEntry {
  sessionId: string;
  canAdmit?: () => boolean;
  onQueueUpdate?: (update: AgentRunQueueUpdate) => void;
  resolve: (ticket: AgentRunSlotTicket) => void;
}

function parsePositiveInteger(value: string | undefined, fallback: number): number {
  const parsed = Number(value ?? "");
  return Number.isInteger(parsed) && parsed > 0 ? parsed : fallback;
}

export function resolveAgentRunSlotLimits(
  env: Record<string, string | undefined> = process.env,
): { maxConcurrentRuns: number; maxConcurrentPerSession: number } {
  const defaultPerSession = DEFAULT_REMOTE_AGENT_MAX_CONCURRENT_PER_SESSION;
  return {
    maxConcurrentRuns: parsePositiveInteger(
      env.AGENT_MAX_CONCURRENT_RUNS,
      DEFAULT_AGENT_MAX_CONCURRENT_RUNS,
    ),
    maxConcurrentPerSession: parsePositiveInteger(
      env.AGENT_MAX_CONCURRENT_PER_SESSION,
      defaultPerSession,
    ),
  };
}

export class AgentRunSlotManager {
  private activeRuns = 0;
  private readonly activePerSession = new Map<string, number>();
  private readonly queue: AgentRunQueueEntry[] = [];

  constructor(
    private readonly maxConcurrentRuns: number,
    private readonly maxConcurrentPerSession: number,
  ) {
    if (!Number.isInteger(maxConcurrentRuns) || maxConcurrentRuns <= 0) {
      throw new Error("maxConcurrentRuns must be a positive integer");
    }
    if (!Number.isInteger(maxConcurrentPerSession) || maxConcurrentPerSession <= 0) {
      throw new Error("maxConcurrentPerSession must be a positive integer");
    }
  }

  get running(): number {
    return this.activeRuns;
  }

  get queued(): number {
    return this.queue.length;
  }

  acquire(
    sessionId: string,
    options: AgentRunSlotAcquireOptions = {},
  ): Promise<AgentRunSlotTicket> {
    return new Promise((resolve) => {
      const entry: AgentRunQueueEntry = { sessionId, ...options, resolve };
      this.queue.push(entry);
      this.dispatch();
      this.notifyQueue();
    });
  }

  private canAdmitEntry(entry: AgentRunQueueEntry): boolean {
    if ((this.activePerSession.get(entry.sessionId) ?? 0) >= this.maxConcurrentPerSession) {
      return false;
    }
    if (!entry.canAdmit) { return true; }
    try {
      return entry.canAdmit();
    } catch {
      return false;
    }
  }

  private dispatch(): void {
    while (this.activeRuns < this.maxConcurrentRuns) {
      const index = this.queue.findIndex((entry) => this.canAdmitEntry(entry));
      if (index === -1) { break; }
      const [entry] = this.queue.splice(index, 1);
      this.activeRuns++;
      this.activePerSession.set(entry.sessionId, (this.activePerSession.get(entry.sessionId) ?? 0) + 1);
      let released = false;
      entry.resolve({
        release: () => {
          if (released) { return; }
          released = true;
          this.releaseSession(entry.sessionId);
        },
      });
    }
  }

  private releaseSession(sessionId: string): void {
    if (this.activeRuns === 0) { return; }
    this.activeRuns--;
    const count = (this.activePerSession.get(sessionId) ?? 1) - 1;
    if (count > 0) {
      this.activePerSession.set(sessionId, count);
    } else {
      this.activePerSession.delete(sessionId);
    }
    this.dispatch();
    this.notifyQueue();
  }

  private notifyQueue(): void {
    if (this.queue.length === 0) { return; }
    this.queue.forEach((entry, index) => {
      if (!entry.onQueueUpdate) { return; }
      const sessionCount = this.activePerSession.get(entry.sessionId) ?? 0;
      let reason: AgentRunQueueReason;
      let limit: number;
      if (this.activeRuns >= this.maxConcurrentRuns) {
        reason = "global_limit";
        limit = this.maxConcurrentRuns;
      } else if (sessionCount >= this.maxConcurrentPerSession) {
        reason = "session_limit";
        limit = this.maxConcurrentPerSession;
      } else {
        reason = "session_busy";
        limit = 1;
      }
      entry.onQueueUpdate({
        reason,
        ahead: index,
        running: this.activeRuns,
        limit,
      });
    });
  }
}

const agentRunSlotLimits = resolveAgentRunSlotLimits();
export const agentRunSlots = new AgentRunSlotManager(
  agentRunSlotLimits.maxConcurrentRuns,
  agentRunSlotLimits.maxConcurrentPerSession,
);
