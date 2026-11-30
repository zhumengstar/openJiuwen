import { afterEach, describe, expect, it, vi } from 'vitest';
const state = vi.hoisted(() => ({ health: vi.fn<() => Promise<boolean>>() }));
vi.mock('../remote-agent-engine.js', () => ({ RemoteAgentEngine: class { checkHealth = state.health; } }));
import { getAgentEngine, isAgentEngineReady, resetAgentEngine } from '../agent-engine-factory.js';

afterEach(() => { resetAgentEngine(); vi.clearAllMocks(); });
describe('engine factory required readiness', () => {
  it('never caches an unavailable remote engine and permits recovery', async () => {
    state.health.mockResolvedValueOnce(false).mockResolvedValueOnce(true);
    await expect(getAgentEngine()).rejects.toThrow('not ready');
    expect(isAgentEngineReady()).toBe(false);
    const engine = await getAgentEngine();
    expect(isAgentEngineReady()).toBe(true);
    expect(await getAgentEngine()).toBe(engine);
    expect(state.health).toHaveBeenCalledTimes(2);
  });
});
