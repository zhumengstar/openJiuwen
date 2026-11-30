// Copyright 2025-2026 钟河东 <zhonghedong@qq.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { describe, expect, it } from "vitest";
import {
  AgentRunSlotManager,
  DEFAULT_AGENT_MAX_CONCURRENT_PER_SESSION,
  DEFAULT_AGENT_MAX_CONCURRENT_RUNS,
  DEFAULT_REMOTE_AGENT_MAX_CONCURRENT_PER_SESSION,
  resolveAgentRunSlotLimits,
} from "../agent-run-slots.js";

describe("AgentRunSlotManager", () => {
  it("uses configurable positive integer limits and falls back on invalid values", () => {
    expect(resolveAgentRunSlotLimits({
      AGENT_MAX_CONCURRENT_RUNS: "12",
      AGENT_MAX_CONCURRENT_PER_SESSION: "4",
    })).toEqual({ maxConcurrentRuns: 12, maxConcurrentPerSession: 4 });

    expect(resolveAgentRunSlotLimits({
      AGENT_MAX_CONCURRENT_RUNS: "12x",
      AGENT_MAX_CONCURRENT_PER_SESSION: "0",
    })).toEqual({
      maxConcurrentRuns: DEFAULT_AGENT_MAX_CONCURRENT_RUNS,
      maxConcurrentPerSession: DEFAULT_REMOTE_AGENT_MAX_CONCURRENT_PER_SESSION,
    });
  });

  it("admits queued requests in FIFO order", async () => {
    const manager = new AgentRunSlotManager(1, 10);
    const first = await manager.acquire("session-a");
    const updates: unknown[] = [];
    const secondPromise = manager.acquire("session-b", {
      onQueueUpdate: (update) => updates.push(update),
    });

    expect(manager.running).toBe(1);
    expect(manager.queued).toBe(1);
    expect(updates).toEqual([{ reason: "global_limit", ahead: 0, running: 1, limit: 1 }]);

    first.release();
    const second = await secondPromise;
    expect(manager.running).toBe(1);
    expect(manager.queued).toBe(0);
    second.release();
    expect(manager.running).toBe(0);
  });

  it("serializes remote sessions by default without a local execution selector", () => {
    expect(resolveAgentRunSlotLimits({})).toEqual({
      maxConcurrentRuns: DEFAULT_AGENT_MAX_CONCURRENT_RUNS,
      maxConcurrentPerSession: DEFAULT_REMOTE_AGENT_MAX_CONCURRENT_PER_SESSION,
    });
  });

  it("keeps per-session order without blocking another session", async () => {
    const manager = new AgentRunSlotManager(2, 1);
    const firstA = await manager.acquire("session-a");
    const firstB = await manager.acquire("session-b");
    const secondAPromise = manager.acquire("session-a");
    const secondBPromise = manager.acquire("session-b");

    firstA.release();
    const secondA = await secondAPromise;
    expect(manager.running).toBe(2);

    firstB.release();
    const secondB = await secondBPromise;
    secondA.release();
    secondB.release();
    expect(manager.running).toBe(0);
  });

  it("skips a cron-busy session without blocking a runnable session", async () => {
    const manager = new AgentRunSlotManager(3, 3);
    const first = await manager.acquire("session-a");
    let sessionBusy = true;
    const busySessionPromise = manager.acquire("session-busy", { canAdmit: () => !sessionBusy });
    const runnablePromise = manager.acquire("session-runnable");

    const runnable = await runnablePromise;
    expect(manager.running).toBe(2);
    expect(manager.queued).toBe(1);

    first.release();
    runnable.release();
    expect(manager.queued).toBe(1);
    expect(manager.running).toBe(0);

    sessionBusy = false;
    const triggerPromise = manager.acquire("session-trigger");
    const busyTicket = await busySessionPromise;
    const triggerTicket = await triggerPromise;
    busyTicket.release();
    triggerTicket.release();
    expect(manager.running).toBe(0);
    expect(manager.queued).toBe(0);
  });

  it("ignores a repeated release", async () => {
    const manager = new AgentRunSlotManager(1, 1);
    const ticket = await manager.acquire("session-a");
    ticket.release();
    ticket.release();
    expect(manager.running).toBe(0);
  });
});
