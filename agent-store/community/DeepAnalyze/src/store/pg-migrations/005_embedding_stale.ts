// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import type { PGMigration } from '../pg';

export const migration: PGMigration = {
  version: 5,
  name: 'embedding_stale',

  sql: `
ALTER TABLE embeddings ADD COLUMN IF NOT EXISTS stale BOOLEAN DEFAULT false;
CREATE INDEX IF NOT EXISTS idx_embeddings_stale ON embeddings(stale) WHERE stale = true;
`,
};
