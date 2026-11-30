// Copyright 2025-2026 leotangcw (leotangcw <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 - see LICENSE for details.

// =============================================================================
// DeepAnalyze - PG Migration 045: Allow "awaiting_answer" on agent_tasks
// =============================================================================

import type { PGMigration } from '../pg';

export const migration: PGMigration = {
  version: 45,
  name: 'agent_tasks_awaiting_answer_status',
  sql: `
ALTER TABLE agent_tasks DROP CONSTRAINT IF EXISTS agent_tasks_status_check;
ALTER TABLE agent_tasks ADD CONSTRAINT agent_tasks_status_check
  CHECK (status IN ('pending', 'running', 'awaiting_answer', 'completed', 'failed', 'cancelled'));
`,
};
