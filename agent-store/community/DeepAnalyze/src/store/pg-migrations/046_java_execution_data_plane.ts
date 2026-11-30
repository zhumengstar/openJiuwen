// Copyright 2025-2026 钟河东 <zhonghedong@qq.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import type { PGMigration } from '../pg';

/**
 * 046_java_execution_data_plane
 *
 * Java API v2 / FEAT-069 data-plane baseline. `agent_todos` and
 * `workflows.a2a_task_id` are added for Java-owned execution state, while
 * `session_memory` and `reports` no longer cascade from `sessions`.
 * Session deletion is performed explicitly in one tenant-scoped transaction.
 */
export const migration: PGMigration = {
  version: 46,
  name: 'java_execution_data_plane',
  sql: `
CREATE TABLE IF NOT EXISTS agent_todos (
  k TEXT PRIMARY KEY,
  v TEXT NOT NULL
);

ALTER TABLE workflows ADD COLUMN IF NOT EXISTS a2a_task_id TEXT;
CREATE INDEX IF NOT EXISTS idx_workflows_a2a_task_id ON workflows(a2a_task_id);

ALTER TABLE session_memory DROP CONSTRAINT IF EXISTS session_memory_session_id_fkey;
ALTER TABLE reports DROP CONSTRAINT IF EXISTS reports_session_id_fkey;

CREATE INDEX IF NOT EXISTS idx_workflows_session_id ON workflows(session_id);
CREATE INDEX IF NOT EXISTS idx_workflow_logs_workflow_id ON workflow_logs(workflow_id);
CREATE INDEX IF NOT EXISTS idx_reports_session_id_tenant ON reports(session_id, tenant_id);
CREATE INDEX IF NOT EXISTS idx_agent_tasks_session_id_tenant ON agent_tasks(session_id, tenant_id);
`,
};
