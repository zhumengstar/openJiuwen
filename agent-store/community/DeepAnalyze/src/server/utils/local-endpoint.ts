// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 编码规范：为单语句分支补充花括号

// =============================================================================
// DeepAnalyze - Local Endpoint Detection (shared helper)
// =============================================================================
// Unified definition used by settings validation, embedding health check, and
// model-router health check. Replaces 3 divergent inline copies (#242).
//
// An endpoint is "local" (no API key required) if:
//   1. loopback — localhost / 127.0.0.1 / 0.0.0.0 / [::1]
//   2. private IP range — 10.x / 192.168.x / 172.16-31.x (corporate vLLM/triton)
//   3. Docker service name — single-label hostname with no dot (e.g. "embedding",
//      "whisper", "mineru"). These resolve via Docker's internal DNS and are not
//      publicly routable.
// =============================================================================

export function isLocalEndpoint(ep: unknown): boolean {
  if (typeof ep !== "string") { return false; }
  // localhost / loopback / IPv6 loopback
  if (/\/\/(localhost|127\.0\.0\.1|0\.0\.0\.0|\[::1\])/i.test(ep)) { return true; }
  // Private IP ranges (10.x, 192.168.x, 172.16-31.x)
  if (/\/\/(10\.|192\.168\.|172\.(1[6-9]|2[0-9]|3[01])\.)/.test(ep)) { return true; }
  // Docker service hostnames: single-label hostnames (no dot, not all-numeric)
  const host = (ep.match(/\/\/([^/:]+)/) || [])[1];
  if (host && !host.includes(".") && !/^\d+$/.test(host)) { return true; }
  return false;
}
