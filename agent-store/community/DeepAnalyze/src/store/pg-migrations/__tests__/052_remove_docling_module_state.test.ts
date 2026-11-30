// Copyright 2025-2026 钟河东 <zhonghedong@qq.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { describe, expect, it } from 'vitest';
import { migration } from '../052_remove_docling_module_state.js';

describe('052_remove_docling_module_state', () => {
  it('removes only the retired Docling module state', () => {
    expect(migration.version).toBe(52);
    expect(migration.name).toBe('remove_docling_module_state');
    expect(migration.sql).toContain("DELETE FROM module_states WHERE module_id = 'docling'");
    expect(migration.sql).not.toContain('embedding');
    expect(migration.sql).not.toContain('asr');
    expect(migration.sql).not.toContain('mineru');
  });
});
