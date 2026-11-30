// Copyright 2025-2026 钟河东 <zhonghedong@qq.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

/**
 * Returns whether the current execution may write TS-owned execution data.
 *
 * remote-only delegates execution to Java, so TS never writes Java-owned
 * execution tables. The compatibility argument keeps call sites aligned with
 * the upstream branch while preserving the remote-only data-plane boundary.
 */
export function shouldUseLocalExecutionDataPlane(_engineMode?: unknown): boolean {
  return false;
}
