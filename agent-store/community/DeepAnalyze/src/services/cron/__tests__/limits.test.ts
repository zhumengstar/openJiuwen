import { describe, expect, it } from "vitest";
import { boundPlatformCronResult, CRON_RESULT_MAX_CHARS } from "../limits.js";

describe("bounded cron result payload", () => {
  it("keeps results at or below the platform character limit", () => {
    expect(boundPlatformCronResult({ state: "succeeded", output: "正常输出" }))
      .toEqual({ state: "succeeded", output: "正常输出" });
    expect(boundPlatformCronResult({ state: "succeeded", output: "x".repeat(CRON_RESULT_MAX_CHARS) }))
      .toEqual({ state: "succeeded", output: "x".repeat(CRON_RESULT_MAX_CHARS) });
  });

  it("marks and bounds Chinese output, error text, and pending reasons", () => {
    const results = [
      { state: "succeeded" as const, output: "中文输出".repeat(Math.ceil((CRON_RESULT_MAX_CHARS + 10) / 4)) },
      { state: "failed" as const, error: "执行错误".repeat(Math.ceil((CRON_RESULT_MAX_CHARS + 10) / 4)) },
      { state: "pending" as const, reason: "暂缓执行".repeat(Math.ceil((CRON_RESULT_MAX_CHARS + 10) / 4)) },
    ];
    const succeeded = boundPlatformCronResult(results[0]!) as { state: "succeeded"; output: string };
    const failed = boundPlatformCronResult(results[1]!) as { state: "failed"; error: string };
    const pending = boundPlatformCronResult(results[2]!) as { state: "pending"; reason: string };
    expect(succeeded.output.length).toBe(CRON_RESULT_MAX_CHARS);
    expect(failed.error.length).toBe(CRON_RESULT_MAX_CHARS);
    expect(pending.reason.length).toBe(CRON_RESULT_MAX_CHARS);
    for (const text of [succeeded.output, failed.error, pending.reason]) {
      expect(text.endsWith("...[truncated at 1000000 chars]")).toBe(true);
    }
  });

  it("keeps already bounded retry payloads stable", () => {
    const first = boundPlatformCronResult({
      state: "succeeded",
      output: "x".repeat(CRON_RESULT_MAX_CHARS + 1),
    }) as { state: "succeeded"; output: string };
    const second = boundPlatformCronResult(first) as { state: "succeeded"; output: string };
    expect(second).toEqual(first);
    expect(second.output.length).toBe(CRON_RESULT_MAX_CHARS);
  });
});
