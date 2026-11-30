// Copyright 2025-2026 zhonghedong <zhonghedong@qq.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 - see LICENSE for details.

import { describe, expect, it } from 'vitest';
import { migration } from '../045_agent_tasks_awaiting_answer_status.js';

describe('045_agent_tasks_awaiting_answer_status', () => {
  it('allows the Java remote agent awaiting_answer status', () => {
    expect(migration.version).toBe(45);
    expect(migration.name).toBe('agent_tasks_awaiting_answer_status');
    expect(migration.sql).toContain("CHECK (status IN ('pending', 'running', 'awaiting_answer', 'completed', 'failed', 'cancelled'))");
  });
});
