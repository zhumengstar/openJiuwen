// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import type { PGMigration } from '../pg';

export const migration: PGMigration = {
  version: 15,
  name: 'search_index_column',

  sql: `
    ALTER TABLE session_memory ADD COLUMN IF NOT EXISTS search_index_json JSONB DEFAULT NULL;
  `,
};
