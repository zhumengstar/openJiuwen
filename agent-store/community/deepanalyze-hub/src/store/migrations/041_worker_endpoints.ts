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
    CREATE TABLE IF NOT EXISTS worker_endpoints (
      id              TEXT PRIMARY KEY,
      worker_id       TEXT NOT NULL REFERENCES workers(id) ON DELETE CASCADE,
      host_id         TEXT REFERENCES host_servers(id) ON DELETE SET NULL,
      module          TEXT NOT NULL CHECK (module IN ('embedding','asr','ocr','mineru','docling','vlm','other')),
      endpoint_url    TEXT NOT NULL,
      health_url      TEXT,
      is_local_gpu    BOOLEAN NOT NULL DEFAULT false,
      memory_used_mb  INT,
      device_id       INT,
      model_name      TEXT,
      remote_fallback TEXT,
      health_status   TEXT NOT NULL DEFAULT 'unknown'
                      CHECK (health_status IN ('healthy','unhealthy','unknown')),
      last_checked    TIMESTAMPTZ,
      last_heartbeat  TIMESTAMPTZ NOT NULL DEFAULT now(),
      created_at      TIMESTAMPTZ NOT NULL DEFAULT now()
    )
  `);
  await query(`
    CREATE UNIQUE INDEX IF NOT EXISTS idx_worker_endpoints_worker_module
      ON worker_endpoints(worker_id, module)
  `);
  await query(`
    CREATE INDEX IF NOT EXISTS idx_worker_endpoints_module
      ON worker_endpoints(module)
  `);
  await query(`
    CREATE INDEX IF NOT EXISTS idx_worker_endpoints_host
      ON worker_endpoints(host_id) WHERE host_id IS NOT NULL
  `);
}
