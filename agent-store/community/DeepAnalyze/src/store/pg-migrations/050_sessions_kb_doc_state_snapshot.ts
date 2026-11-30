// Copyright 2025-2026 zhonghedong <zhonghedong@qq.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import type { PGMigration } from '../pg';

/**
 * 050_sessions_kb_doc_state_snapshot
 *
 * Persist the last successful knowledge-base document statistics snapshot for
 * a session. The snapshot is kept separate from kb_scope because it records an
 * execution-time baseline rather than user-selected scope configuration.
 */
export const migration: PGMigration = {
  version: 50,
  name: 'sessions_kb_doc_state_snapshot',
  sql: `
ALTER TABLE sessions ADD COLUMN IF NOT EXISTS kb_doc_state_snapshot JSONB;
`,
};
