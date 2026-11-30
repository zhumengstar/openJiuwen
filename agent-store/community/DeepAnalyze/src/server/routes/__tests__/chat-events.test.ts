// Copyright 2025-2026 钟河东 <zhonghedong@qq.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { Hono } from 'hono';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { chatRoutes } from '../chat.js';

const fixtures = vi.hoisted(() => ({
  session: { get: vi.fn() },
  message: { list: vi.fn(), updateContent: vi.fn() },
}));

vi.mock('../../../store/repos/index.js', () => ({
  getRepos: async () => ({ ...fixtures, forTenant: () => fixtures }),
}));

describe('chat message event persistence', () => {
  beforeEach(() => {
    vi.clearAllMocks();
    fixtures.session.get.mockResolvedValue({ id: 'session-1' });
    fixtures.message.updateContent.mockResolvedValue(undefined);
  });

  const saveEvents = (events: unknown[]) => new Hono()
    .route('/', chatRoutes)
    .request('/messages/events', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        sessionId: 'session-1',
        taskId: 'task-1',
        events,
        firstEventId: 'client-first',
        lastEventId: 'client-last',
      }),
    });

  it('keeps the authoritative remote replay timeline while advancing cursors', async () => {
    const serverEvents = [{ id: 'remote-replay-1', type: 'pushed', text: 'one card' }];
    fixtures.message.list.mockResolvedValue([{
      id: 'assistant-1',
      role: 'assistant',
      content: 'done',
      metadata: JSON.stringify({
        taskId: 'task-1',
        remoteReplayFrames: [{ id: 'java:1', event: 'done', data: {} }],
        events: serverEvents,
      }),
    }]);

    const response = await saveEvents([
      { id: 'client-1', type: 'pushed', text: 'one card' },
      { id: 'client-2', type: 'pushed', text: 'duplicate card' },
    ]);

    expect(response.status).toBe(200);
    expect(await response.json()).toMatchObject({ ok: true, eventsCount: 1 });
    expect(fixtures.message.updateContent).toHaveBeenCalledWith('assistant-1', 'done', expect.objectContaining({
      events: serverEvents,
      firstEventId: 'client-first',
      lastEventId: 'client-last',
    }));
  });

  it('retains frontend-built events for messages without remote replay metadata', async () => {
    const clientEvents = [{ id: 'local-1', type: 'content', text: 'local answer' }];
    fixtures.message.list.mockResolvedValue([{
      id: 'assistant-1',
      role: 'assistant',
      content: 'local answer',
      metadata: { taskId: 'task-1', events: [] },
    }]);

    const response = await saveEvents(clientEvents);

    expect(response.status).toBe(200);
    expect(await response.json()).toMatchObject({ ok: true, eventsCount: 1 });
    expect(fixtures.message.updateContent).toHaveBeenCalledWith('assistant-1', 'local answer', expect.objectContaining({
      events: clientEvents,
    }));
  });
});
