import type { PlatformCronResult } from "./platform-pull.js";

export const CRON_RESULT_MAX_CHARS = 1_000_000;

const CRON_RESULT_TRUNCATION_SUFFIX = `...[truncated at ${CRON_RESULT_MAX_CHARS} chars]`;

export function boundPlatformCronResult(result: PlatformCronResult): PlatformCronResult {
  const boundText = (value: string): string => {
    if (value.length <= CRON_RESULT_MAX_CHARS) { return value; }
    return value.slice(0, CRON_RESULT_MAX_CHARS - CRON_RESULT_TRUNCATION_SUFFIX.length)
      + CRON_RESULT_TRUNCATION_SUFFIX;
  };
  switch (result.state) {
    case "succeeded": { return { state: "succeeded", output: boundText(result.output) }; }
    case "failed": { return { state: "failed", error: boundText(result.error) }; }
    case "pending": { return { state: "pending", reason: boundText(result.reason) }; }
  }
}
