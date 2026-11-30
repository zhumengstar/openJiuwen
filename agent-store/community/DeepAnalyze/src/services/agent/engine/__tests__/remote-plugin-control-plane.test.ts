import { mkdtemp, mkdir, rm, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { zipSync } from 'fflate';
import type { PluginRepo } from '../../../../store/repos/interfaces.js';
import type { AgentSkillRepo } from '../../../../store/repos/interfaces.js';
import {
  RemotePluginControlPlane,
  type RemotePluginClient,
} from '../remote-plugin-control-plane.js';
import type { JavaPluginState } from '../agent-engine-client.js';
import { MAX_PLUGIN_ZIP_BYTES } from '../plugin-package-installer.js';

function javaPlugin(overrides: Partial<JavaPluginState> = {}): JavaPluginState {
  return {
    pluginId: 'demo',
    name: 'demo',
    version: '1.2.0',
    desiredEnabled: true,
    enabled: true,
    active: true,
    loaded: true,
    activationStatus: 'active',
    generation: 7,
    toolNames: ['demo_tool'],
    updatedAt: '2026-11-17T01:00:00Z',
    ...overrides,
  };
}

function repoFixture(): PluginRepo {
  return {
    upsert: vi.fn(async () => undefined),
    get: vi.fn(async () => undefined),
    list: vi.fn(async () => []),
    updateEnabled: vi.fn(async () => undefined),
    updateConfig: vi.fn(async () => undefined),
    delete: vi.fn(async () => true),
  };
}

function clientFixture(overrides: Partial<RemotePluginClient> = {}): RemotePluginClient {
  return {
    listPlugins: vi.fn(async () => [javaPlugin()]),
    getPlugin: vi.fn(async () => javaPlugin()),
    installPluginPackage: vi.fn(async () => javaPlugin()),
    setPluginEnabled: vi.fn(async (_id, enabled) => javaPlugin({
      desiredEnabled: enabled,
      enabled,
      active: enabled,
      loaded: enabled,
      activationStatus: enabled ? 'active' : 'inactive',
      toolNames: enabled ? ['demo_tool'] : [],
    })),
    deletePlugin: vi.fn(async () => ({
      pluginId: 'demo', deleted: true as const, activationStatus: 'not_installed', active: false,
    })),
    ...overrides,
  };
}

type SkillRepoFixture = AgentSkillRepo & Record<
  'create' | 'update' | 'delete' | 'getByNameAndSource' | 'listBySource',
  ReturnType<typeof vi.fn>
>;

function skillRepoFixture(): SkillRepoFixture {
  return {
    create: vi.fn(async (data: Record<string, unknown>) => ({ id: 'skill-new', isActive: true, ...data })),
    get: vi.fn(),
    getByName: vi.fn(),
    getByNameAndSource: vi.fn(async () => undefined),
    listBySource: vi.fn(async () => []),
    listByName: vi.fn(),
    list: vi.fn(),
    listActive: vi.fn(),
    update: vi.fn(async (id: string, data: Record<string, unknown>) => ({ id, ...data })),
    delete: vi.fn(async () => true),
  } as unknown as SkillRepoFixture;
}

function skillControlPlane(repo = repoFixture(), client = clientFixture()) {
  const skillRepo = skillRepoFixture();
  const reconcileSkills = vi.fn(async () => ({ rebuilt: 1, removed: 0 }));
  return {
    repo,
    client,
    skillRepo,
    reconcileSkills,
    controlPlane: new RemotePluginControlPlane(repo, client, { skillRepo, reconcileSkills }),
  };
}

function pluginZip(files: Record<string, string>): Uint8Array {
  return zipSync(Object.fromEntries(Object.entries(files).map(([path, text]) => [
    path, new TextEncoder().encode(text),
  ])));
}

let root = '';

beforeEach(async () => {
  root = await mkdtemp(join(tmpdir(), 'da-plugin-control-plane-'));
  await mkdir(join(root, 'demo'));
  await writeFile(join(root, 'demo', 'plugin.json'), JSON.stringify({
    name: 'demo',
    version: '1.2.0',
    description: 'Manifest description',
    author: { name: 'Demo Author' },
    defaultConfig: { threshold: 1 },
    tools: [{ name: 'manifest_tool' }],
    agents: [{ agentType: 'manifest-agent' }],
  }));
  await mkdir(join(root, 'local-only'));
  await writeFile(join(root, 'local-only', 'plugin.json'), JSON.stringify({
    name: 'local-only', version: '1.0.0', description: 'Not installed in Java',
  }));
  process.env.DEEPANALYZE_PLUGIN_ROOT = root;
});

afterEach(async () => {
  delete process.env.DEEPANALYZE_PLUGIN_ROOT;
  await rm(root, { recursive: true, force: true });
});

describe('RemotePluginControlPlane Java contract', () => {
  it('lists only Java plugins and uses manifests solely for display metadata', async () => {
    const repo = repoFixture();
    vi.mocked(repo.list).mockResolvedValue([
      {
        id: 'demo', name: 'stale-name', version: '0.0.1', enabled: false,
        config: { threshold: 5 }, createdAt: '2026-01-01T00:00:00Z',
      },
      {
        id: 'db-only', name: 'db-only', version: '1.0.0', enabled: true,
        config: {}, createdAt: '2026-01-01T00:00:00Z',
      },
    ]);
    const controlPlane = new RemotePluginControlPlane(repo, clientFixture());

    await expect(controlPlane.list()).resolves.toEqual([expect.objectContaining({
      id: 'demo',
      pluginId: 'demo',
      name: 'demo',
      version: '1.2.0',
      description: 'Manifest description',
      author: 'Demo Author',
      desiredEnabled: true,
      enabled: true,
      active: true,
      loaded: true,
      activationStatus: 'active',
      generation: 7,
      toolNames: ['demo_tool'],
      agentTypes: ['manifest-agent'],
      config: { threshold: 5 },
      loadedAt: '2026-11-17T01:00:00Z',
      error: null,
    })]);
  });

  it('does not resurrect a database-only plugin in detail responses', async () => {
    const repo = repoFixture();
    const client = clientFixture({ getPlugin: vi.fn(async () => null) });
    const controlPlane = new RemotePluginControlPlane(repo, client);

    await expect(controlPlane.get('db-only')).resolves.toBeNull();
    expect(repo.get).not.toHaveBeenCalled();
  });

  it('returns the complete Java enablement state without TS writes or reconciliation', async () => {
    const repo = repoFixture();
    const client = clientFixture();
    const controlPlane = new RemotePluginControlPlane(repo, client);

    await expect(controlPlane.setEnabled('demo', false)).resolves.toEqual(expect.objectContaining({
      pluginId: 'demo',
      success: true,
      desiredEnabled: false,
      enabled: false,
      active: false,
      loaded: false,
      activationStatus: 'inactive',
      generation: 7,
    }));
    expect(client.setPluginEnabled).toHaveBeenCalledWith('demo', false);
    expect(repo.upsert).not.toHaveBeenCalled();
    expect(repo.updateEnabled).not.toHaveBeenCalled();
  });

  it('replays one idempotent enablement request when Java reports a stale generation', async () => {
    const client = clientFixture();
    let calls = 0;
    client.setPluginEnabled = vi.fn(async (_id, enabled) => {
      calls += 1;
      return javaPlugin({
        desiredEnabled: enabled,
        enabled,
        active: calls === 1 ? !enabled : enabled,
        loaded: enabled,
        activationStatus: enabled ? 'active' : 'inactive',
        generation: 7 + calls,
        toolNames: enabled ? ['demo_tool'] : [],
      });
    });
    const controlPlane = new RemotePluginControlPlane(repoFixture(), client);

    await expect(controlPlane.setEnabled('demo', false)).resolves.toMatchObject({
      pluginId: 'demo',
      desiredEnabled: false,
      enabled: false,
      active: false,
      activationStatus: 'inactive',
      generation: 9,
    });
    expect(client.setPluginEnabled).toHaveBeenCalledTimes(2);
    expect(client.setPluginEnabled).toHaveBeenNthCalledWith(1, 'demo', false);
    expect(client.setPluginEnabled).toHaveBeenNthCalledWith(2, 'demo', false);
  });

  it('fails when Java remains on a stale generation after the confirmation replay', async () => {
    const client = clientFixture({
      setPluginEnabled: vi.fn(async () => javaPlugin({
        desiredEnabled: false,
        enabled: false,
        active: true,
        activationStatus: 'active',
      })),
    });
    const controlPlane = new RemotePluginControlPlane(repoFixture(), client);

    await expect(controlPlane.setEnabled('demo', false))
      .rejects.toMatchObject({ code: 'ENGINE_INTERNAL', httpStatus: 500 });
    expect(client.setPluginEnabled).toHaveBeenCalledTimes(2);
  });

  it('delegates deletion to Java without deleting TS files or metadata', async () => {
    const repo = repoFixture();
    const client = clientFixture();
    const controlPlane = new RemotePluginControlPlane(repo, client);

    await expect(controlPlane.unregister('demo')).resolves.toEqual({
      pluginId: 'demo', deleted: true, activationStatus: 'not_installed', active: false,
    });
    expect(client.deletePlugin).toHaveBeenCalledWith('demo');
    expect(repo.delete).not.toHaveBeenCalled();
  });

  it('forwards the original validated ZIP bytes and preserves saved config', async () => {
    const repo = repoFixture();
    vi.mocked(repo.get).mockResolvedValue({
      id: 'demo', name: 'demo', version: '1.1.0', enabled: true,
      config: { threshold: 5 }, createdAt: '2026-01-01T00:00:00Z',
    });
    const client = clientFixture();
    const controlPlane = new RemotePluginControlPlane(repo, client);
    const zip = pluginZip({ 'plugin.json': JSON.stringify({ name: 'demo', version: '1.2.0' }) });

    await expect(controlPlane.installZip(zip)).resolves.toEqual(expect.objectContaining({
      pluginId: 'demo', installed: true, active: true, activationStatus: 'active', generation: 7,
    }));
    expect(client.installPluginPackage).toHaveBeenCalledWith(zip);
    expect(repo.upsert).toHaveBeenCalledWith({
      id: 'demo', name: 'demo', version: '1.2.0', enabled: true,
      config: { threshold: 5 },
    });
  });

  it('registers ZIP skills after Java install succeeds and reconciles those names', async () => {
    const fixture = skillControlPlane();
    fixture.skillRepo.getByNameAndSource.mockResolvedValue(undefined);
    const zip = pluginZip({
      'plugin.json': JSON.stringify({ name: 'demo', version: '1.2.0' }),
      'skills/word-count/SKILL.md': [
        '---',
        'name: word-count',
        'description: Count words',
        '---',
        '',
        'Return the deterministic marker.',
      ].join('\n'),
    });

    await expect(fixture.controlPlane.installZip(zip, { tenantId: 'tenant-a' }))
      .resolves.toMatchObject({ pluginId: 'demo', installed: true });
    expect(fixture.skillRepo.create).toHaveBeenCalledWith(expect.objectContaining({
      name: 'word-count',
      description: 'Count words',
      prompt: expect.stringContaining('Return the deterministic marker.'),
      source: 'plugin',
      pluginId: 'demo',
      tenantId: 'tenant-a',
      isActive: true,
    }));
    expect(fixture.reconcileSkills).toHaveBeenCalledWith('tenant-a', ['word-count']);
  });

  it('updates an existing plugin skill with the same plugin and preserves the id', async () => {
    const fixture = skillControlPlane();
    fixture.skillRepo.getByNameAndSource.mockResolvedValue({
      id: 'skill-existing', name: 'word-count', description: 'stale', prompt: 'stale',
      source: 'plugin', pluginId: 'demo', isActive: false, tenantId: 'tenant-a',
    });
    const zip = pluginZip({
      'plugin.json': JSON.stringify({ name: 'demo', version: '1.2.0' }),
      'skills/word-count/SKILL.md': [
        '---', 'name: word-count', 'description: Count words', '---', 'New prompt.',
      ].join('\n'),
    });

    await fixture.controlPlane.installZip(zip, { tenantId: 'tenant-a' });
    expect(fixture.skillRepo.update).toHaveBeenCalledWith('skill-existing', expect.objectContaining({
      name: 'word-count', prompt: 'New prompt.', isActive: true, pluginId: 'demo',
    }));
    expect(fixture.skillRepo.create).not.toHaveBeenCalled();
  });

  it('rejects skill-name takeover from another plugin', async () => {
    const fixture = skillControlPlane();
    fixture.skillRepo.getByNameAndSource.mockResolvedValue({
      id: 'other', name: 'word-count', description: '', prompt: 'x',
      source: 'plugin', pluginId: 'other-plugin', isActive: true,
    });
    const zip = pluginZip({
      'plugin.json': JSON.stringify({ name: 'demo', version: '1.2.0' }),
      'skills/word-count/SKILL.md': ['---', 'name: word-count', '---', 'Body.'].join('\n'),
    });

    await expect(fixture.controlPlane.installZip(zip, { tenantId: 'tenant-a' }))
      .rejects.toMatchObject({ code: 'ENGINE_VALIDATION', httpStatus: 409 });
  });

  it('deactivates plugin skills on disable and removes them on delete', async () => {
    const disabled = skillControlPlane();
    disabled.skillRepo.listBySource.mockResolvedValue([
      { id: 'skill-1', name: 'word-count', source: 'plugin', pluginId: 'demo', isActive: true },
    ]);
    await disabled.controlPlane.setEnabled('demo', false, { tenantId: 'tenant-a' });
    expect(disabled.skillRepo.update).toHaveBeenCalledWith('skill-1', { isActive: false });
    expect(disabled.reconcileSkills).toHaveBeenCalledWith('tenant-a', ['word-count']);

    const deleted = skillControlPlane();
    deleted.skillRepo.listBySource.mockResolvedValue([
      { id: 'skill-1', name: 'word-count', source: 'plugin', pluginId: 'demo', isActive: true },
    ]);
    await deleted.controlPlane.unregister('demo', { tenantId: 'tenant-a' });
    expect(deleted.skillRepo.delete).toHaveBeenCalledWith('skill-1');
    expect(deleted.reconcileSkills).toHaveBeenCalledWith('tenant-a', ['word-count']);
  });

  it('rejects unsafe and oversized packages before any Java request', async () => {
    const client = clientFixture();
    const controlPlane = new RemotePluginControlPlane(repoFixture(), client);

    await expect(controlPlane.installZip(pluginZip({
      '../escape/plugin.json': JSON.stringify({ name: 'escape' }),
    }))).rejects.toThrow('路径穿越');
    await expect(controlPlane.installZip(new Uint8Array(MAX_PLUGIN_ZIP_BYTES + 1)))
      .rejects.toMatchObject({ httpStatus: 413 });
    expect(client.installPluginPackage).not.toHaveBeenCalled();
  });

  it('rejects manifest-only and shared-directory installation explicitly', async () => {
    const client = clientFixture();
    const controlPlane = new RemotePluginControlPlane(repoFixture(), client);

    await expect(controlPlane.register({ id: 'demo', name: 'demo', version: '1.0.0' }))
      .rejects.toMatchObject({ httpStatus: 400 });
    await expect(controlPlane.install('/shared/plugins/demo'))
      .rejects.toMatchObject({ httpStatus: 400 });
    expect(client.installPluginPackage).not.toHaveBeenCalled();
  });
});
