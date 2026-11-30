import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import {
  admitNewTask,
  DEGRADE_THRESHOLD,
  getRecentCrashEvents,
  isDegraded,
  PROBE_QUIET_MS,
  RECOVERY_QUIET_MS,
  recordCrashEvent,
  resetDegradedStateForTest,
} from "./degraded-state";

describe("process degraded state", () => {
  beforeEach(() => {
    vi.useFakeTimers();
    resetDegradedStateForTest();
  });

  afterEach(() => {
    vi.useRealTimers();
    resetDegradedStateForTest();
  });

  it("closes the new-task gate after a crash storm", () => {
    for (let i = 0; i < DEGRADE_THRESHOLD; i += 1) {
      recordCrashEvent("uncaughtException", `error ${i}`);
    }

    expect(isDegraded()).toBe(true);
    expect(admitNewTask()).toBe(false);
    expect(getRecentCrashEvents()).toHaveLength(DEGRADE_THRESHOLD);
  });

  it("half-opens after the probe quiet window and self-recovers later", () => {
    for (let i = 0; i < DEGRADE_THRESHOLD; i += 1) {
      recordCrashEvent("unhandledRejection", `reason ${i}`);
    }

    vi.advanceTimersByTime(RECOVERY_QUIET_MS - PROBE_QUIET_MS);
    expect(isDegraded()).toBe(true);
    expect(admitNewTask()).toBe(true);

    vi.advanceTimersByTime(PROBE_QUIET_MS);
    expect(isDegraded()).toBe(false);
    expect(admitNewTask()).toBe(true);
    expect(getRecentCrashEvents()).toHaveLength(0);
  });
});
