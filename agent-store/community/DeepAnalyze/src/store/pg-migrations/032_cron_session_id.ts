// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import type { PGMigration } from '../pg';

export const migration: PGMigration = {
  version: 32,
  name: 'cron_session_id',
  sql: `
-- Add session_id column to cron_jobs for session continuation (#213)
ALTER TABLE cron_jobs ADD COLUMN IF NOT EXISTS session_id TEXT;
`,
};
