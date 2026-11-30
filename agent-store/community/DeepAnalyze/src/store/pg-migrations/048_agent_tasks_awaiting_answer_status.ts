// Copyright 2025-2026 zhonghedong <zhonghedong@qq.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 - see LICENSE for details.

// =============================================================================
// DeepAnalyze - PG Migration 048: Allow "awaiting_answer" status on agent_tasks
// =============================================================================
// Java remote agent runs can pause for ask_user and return the non-terminal
// status "awaiting_answer". Persisting that state must not violate the
// agent_tasks status CHECK constraint introduced in migration 001 and widened
// in migration 027.
// =============================================================================

import type { PGMigration } from '../pg';

export const migration: PGMigration = {
  version: 48,
  name: 'agent_tasks_awaiting_answer_status',
  sql: `
ALTER TABLE agent_tasks DROP CONSTRAINT IF EXISTS agent_tasks_status_check;
ALTER TABLE agent_tasks ADD CONSTRAINT agent_tasks_status_check
  CHECK (status IN ('pending', 'running', 'awaiting_answer', 'completed', 'failed', 'cancelled'));
`,
};
