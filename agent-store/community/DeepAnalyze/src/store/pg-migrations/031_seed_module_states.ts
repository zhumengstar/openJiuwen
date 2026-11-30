// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import type { PGMigration } from '../pg';

export const migration: PGMigration = {
  version: 31,
  name: 'seed_module_states',
  sql: `
-- Seed default rows for all modules so fresh deployments have detectable state.
-- Without these rows, start.py and model-supervisor skip all local services.
INSERT INTO module_states (module_id, status, mode, process_type) VALUES
  ('embedding', 'not_installed', 'disabled', 'subprocess'),
  ('asr',       'not_installed', 'disabled', 'subprocess'),
  ('docling',   'not_installed', 'disabled', 'subprocess'),
  ('mineru',    'not_installed', 'disabled', 'docker')
ON CONFLICT (module_id) DO NOTHING;
`,
};
