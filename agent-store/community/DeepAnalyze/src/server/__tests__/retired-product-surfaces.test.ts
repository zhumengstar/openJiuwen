import { describe, expect, it, vi } from 'vitest';

vi.mock('../middleware/auth.js', () => ({
  getAuthMode: () => 'none',
  authMiddleware: async (_c: unknown, next: () => Promise<void>) => next(),
}));

import { createApp } from '../app.js';

describe('retired product surfaces match deep-analyze', () => {
  it('returns 410 for exact and nested team management routes for every method', async () => {
    const app = await createApp();
    for (const method of ['GET', 'POST', 'PUT', 'DELETE']) {
      for (const route of ['/api/agent-teams', '/api/agent-teams/templates', '/api/agent-teams/a/execute']) {
        const response = await app.request(route, { method });
        expect(response.status, `${method} ${route}`).toBe(410);
        expect(await response.json()).toEqual({ error: 'Agent teams API has been removed' });
      }
    }
  });

  it('does not expose Docling or OCR sidecar settings', async () => {
    const app = await createApp();
    for (const route of ['/api/settings/docling-config', '/api/settings/docling-models', '/api/settings/vlm-containers']) {
      expect((await app.request(route)).status, route).toBe(404);
    }
  });
});
