// Copyright 2025-2026 钟河东 <zhonghedong@qq.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

/** Remove exact credential values without modifying the outbound request data. */
export function redactCredentials(text: string, secrets: unknown[]): string {
  let redacted = text;
  const values = Array.from(new Set(secrets
    .filter((value): value is string => typeof value === "string" && value.length > 0)))
    .sort((a, b) => b.length - a.length);
  for (const value of values) {
    redacted = redacted.split(value).join("[redacted]");
  }
  return redacted;
}
