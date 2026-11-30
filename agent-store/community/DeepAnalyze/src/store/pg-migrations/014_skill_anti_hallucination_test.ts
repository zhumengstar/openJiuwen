// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import type { PGMigration } from '../pg';

export const migration: PGMigration = {
  version: 14,
  name: 'skill_anti_hallucination_test',

  sql: `
    ALTER TABLE agent_skills ADD COLUMN IF NOT EXISTS anti_hallucination_level TEXT DEFAULT NULL;
    ALTER TABLE agent_skills ADD COLUMN IF NOT EXISTS test_scenarios JSONB DEFAULT NULL;
  `,
};
