import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { StreamWatchdog } from './stream-watchdog.js';

describe('StreamWatchdog', () => {
  beforeEach(() => {
    vi.useFakeTimers();
    vi.setSystemTime(new Date(0));
  });

  afterEach(() => {
    vi.useRealTimers();
  });

  it('does not stall while stream events keep refreshing the activity window', () => {
    const onStall = vi.fn();
    let active = true;
    const watchdog = new StreamWatchdog({
      onStall,
      isActive: () => active,
      thresholdMs: 1000,
      intervalMs: 100,
    });

    watchdog.touch();
    for (let index = 0; index < 10; index += 1) {
      vi.advanceTimersByTime(900);
      watchdog.touch();
    }

    expect(onStall).not.toHaveBeenCalled();
    active = false;
    vi.advanceTimersByTime(100);
    watchdog.stop();
  });

  it('reports a stall only after the inactivity window expires', () => {
    const onStall = vi.fn();
    const watchdog = new StreamWatchdog({
      onStall,
      isActive: () => true,
      thresholdMs: 1000,
      intervalMs: 100,
    });

    watchdog.touch();
    vi.advanceTimersByTime(999);
    expect(onStall).not.toHaveBeenCalled();

    vi.advanceTimersByTime(101);
    expect(onStall).toHaveBeenCalledTimes(1);
    watchdog.stop();
  });

  it('stops watching when no stream is active', () => {
    const onStall = vi.fn();
    let active = true;
    const watchdog = new StreamWatchdog({
      onStall,
      isActive: () => active,
      thresholdMs: 1000,
      intervalMs: 100,
    });

    watchdog.touch();
    active = false;
    vi.advanceTimersByTime(5000);

    expect(onStall).not.toHaveBeenCalled();
    expect(watchdog.lastActivityForTest()).toBeNull();
  });
});
