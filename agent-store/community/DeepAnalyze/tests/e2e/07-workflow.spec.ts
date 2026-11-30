// Copyright 2025-2026 leotangcw (Tang Chengwen) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0

import { test, expect } from '@playwright/test';

test.describe('07 - Retired Team Workflow API', () => {
  test('team list API is retired', async ({ request }) => {
    const response = await request.get('/api/agent-teams');
    expect(response.status()).toBe(410);
  });

  test('team templates API is retired', async ({ request }) => {
    const response = await request.get('/api/agent-teams/templates');
    expect(response.status()).toBe(410);
  });

  test('team workflow API is retired', async ({ request }) => {
    const response = await request.post('/api/agent-teams/team-id/execute', {
      data: { goal: 'retired feature check' },
    });
    expect(response.status()).toBe(410);
  });
});
