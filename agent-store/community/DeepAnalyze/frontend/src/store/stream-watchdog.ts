/**
 * Guards long-running chat streams against two opposite failure modes:
 * silently resetting a healthy stream, and leaving the UI busy forever when
 * the stream is genuinely dead.
 *
 * The watchdog is activity based: every SSE/workflow event calls `touch()`.
 * It only reports a stall when no event arrived for `thresholdMs`, so a task
 * that keeps producing thinking/content deltas may run for hours.
 */
export interface StreamWatchdogOptions {
  /** Called once per stalled window. May reconnect or finalize the stream. */
  onStall: () => void;
  /** Whether a stream is currently expected. When false the timer stops. */
  isActive: () => boolean;
  /** Inactivity window before a stall is reported. */
  thresholdMs?: number;
  /** How often activity is checked. */
  intervalMs?: number;
}

export const DEFAULT_STREAM_STALL_THRESHOLD_MS = 5 * 60 * 1000;
const DEFAULT_STREAM_WATCHDOG_INTERVAL_MS = 30_000;

export class StreamWatchdog {
  private readonly onStall: () => void;
  private readonly isActive: () => boolean;
  private readonly thresholdMs: number;
  private readonly intervalMs: number;
  private lastActivityAt: number | null = null;
  private timer: ReturnType<typeof setInterval> | null = null;

  constructor(options: StreamWatchdogOptions) {
    this.onStall = options.onStall;
    this.isActive = options.isActive;
    this.thresholdMs = options.thresholdMs ?? DEFAULT_STREAM_STALL_THRESHOLD_MS;
    this.intervalMs = options.intervalMs ?? DEFAULT_STREAM_WATCHDOG_INTERVAL_MS;
  }

  /** Record stream activity and start the timer when it is not running yet. */
  touch(): void {
    this.lastActivityAt = Date.now();
    if (this.timer) { return; }
    this.timer = setInterval(() => this.check(), this.intervalMs);
  }

  /** Stop watching; used when the store is disposed or explicitly reset. */
  stop(): void {
    if (this.timer) {
      clearInterval(this.timer);
      this.timer = null;
    }
    this.lastActivityAt = null;
  }

  /** Test hook: activity timestamp of the current window. */
  lastActivityForTest(): number | null {
    return this.lastActivityAt;
  }

  private check(): void {
    if (!this.isActive()) {
      this.stop();
      return;
    }
    if (this.lastActivityAt === null) { return; }
    if (Date.now() - this.lastActivityAt <= this.thresholdMs) { return; }
    // Reset before calling out so a stalled handler that does not reconnect
    // cannot trigger the same window on every tick.
    this.lastActivityAt = Date.now();
    this.onStall();
  }
}
