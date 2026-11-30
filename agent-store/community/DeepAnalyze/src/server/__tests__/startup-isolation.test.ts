import { readFileSync } from 'node:fs';
import { describe, expect, it } from 'vitest';

describe('remote startup isolation', () => {
  it('starts HTTP without gating on Java capability probes', () => {
    const main = readFileSync(new URL('../../main.ts', import.meta.url), 'utf8');
    expect(main).toContain('await verifyRemoteSchema()');
    expect(main).toContain('await startHttpServer()');
    expect(main).not.toContain('checkRemoteReadiness');
  });
});
