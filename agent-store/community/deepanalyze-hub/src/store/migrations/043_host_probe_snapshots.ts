// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import type { QueryResultRow } from "pg";

type QueryFn = <T extends QueryResultRow = QueryResultRow>(
  text: string,
  params?: unknown[],
) => Promise<import("pg").QueryResult<T>>;

export async function up(query: QueryFn): Promise<void> {
  await query(`
    CREATE TABLE IF NOT EXISTS host_probe_snapshots (
      id           BIGSERIAL PRIMARY KEY,
      host_id      TEXT NOT NULL REFERENCES host_servers(id) ON DELETE CASCADE,
      probed_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
      ok           BOOLEAN NOT NULL,
      payload      JSONB NOT NULL,
      cpu_cores    INT,
      mem_total_mb INT,
      mem_used_mb  INT,
      disk_total_gb INT,
      disk_used_gb INT
    );
    CREATE INDEX IF NOT EXISTS idx_host_probe_snapshots_host_time
      ON host_probe_snapshots(host_id, probed_at DESC);
  `);
}
