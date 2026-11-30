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
    CREATE TABLE IF NOT EXISTS host_gpu_status (
      host_id           TEXT NOT NULL REFERENCES host_servers(id) ON DELETE CASCADE,
      device_id         INT NOT NULL,
      gpu_uuid          TEXT,
      model             TEXT,
      total_memory_mb   INT,
      used_memory_mb    INT,
      classified_as     TEXT NOT NULL CHECK (classified_as IN ('free','da','external')),
      da_worker_id      TEXT REFERENCES workers(id) ON DELETE SET NULL,
      da_module         TEXT,
      processes         JSONB NOT NULL DEFAULT '[]'::jsonb,
      last_seen         TIMESTAMPTZ NOT NULL DEFAULT now(),
      PRIMARY KEY (host_id, device_id)
    );
    CREATE INDEX IF NOT EXISTS idx_host_gpu_status_classified ON host_gpu_status(classified_as);
  `);
}
