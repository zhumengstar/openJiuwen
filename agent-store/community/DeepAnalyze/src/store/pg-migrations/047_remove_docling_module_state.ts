// Copyright 2025-2026 钟河东 <zhonghedong@qq.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import type { PGMigration } from '../pg';

/**
 * 047_remove_docling_module_state
 *
 * The Docling parsing module is retired. Existing deployments may still contain
 * the historical module_states row, so remove it to keep module listings and
 * lifecycle checks aligned with the remaining module set.
 */
export const migration: PGMigration = {
  version: 47,
  name: 'remove_docling_module_state',
  sql: `
DELETE FROM module_states WHERE module_id = 'docling';
`,
};
