import { describe, expect, it, vi } from 'vitest';
import { AgentEngineClient } from '../src/services/agent/engine/agent-engine-client.js';

vi.mock('../src/store/repos/index.js', () => ({
  getRepos: vi.fn(async () => ({
    agentSkill: { get: vi.fn().mockResolvedValue({
      id: 'disabled-skill', name: 'disabled-skill', prompt: 'do not execute', isActive: false,
    }) },
    forTenant: () => ({ agentSkill: { get: vi.fn().mockResolvedValue({
      id: 'disabled-skill', name: 'disabled-skill', prompt: 'do not execute', isActive: false,
    }) } }),
  })),
}));

describe('agent skill activation at execution boundary', () => {
  it('rejects a disabled agent skill before preparing a Java run', async () => {
    await expect(new AgentEngineClient('http://engine', 1000, 'secret').prepareSkillRun({
      skillId: 'disabled-skill', input: 'run anyway', useAgentSkills: true,
    })).rejects.toMatchObject({ httpStatus: 404 });

    await expect(new AgentEngineClient('http://engine', 1000, 'secret').prepareSkillRun({
      skillId: 'disabled-skill', input: 'run anyway', useAgentSkills: true,
    })).rejects.toThrow('not found or inactive');
  });
});
