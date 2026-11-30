import { describe, expect, it, vi } from 'vitest';
import { zipSync } from 'fflate';
import { RemotePluginControlPlane } from '../src/services/agent/engine/remote-plugin-control-plane.js';
import type { JavaPluginState } from '../src/services/agent/engine/agent-engine-client.js';

function javaPlugin(overrides: Partial<JavaPluginState> = {}): JavaPluginState {
  return {
    pluginId: 'judicial-analysis',
    name: 'judicial-analysis',
    version: '1.0.0',
    desiredEnabled: false,
    enabled: false,
    active: false,
    loaded: false,
    activationStatus: 'inactive',
    generation: 3,
    toolNames: [],
    updatedAt: '2026-11-17T01:00:00Z',
    ...overrides,
  };
}

function pluginZip(name: string, version: string): Uint8Array {
  return zipSync({
    'plugin.json': new TextEncoder().encode(JSON.stringify({ name, version })),
  });
}

function fixture(plugin: JavaPluginState | null = javaPlugin()) {
  const repo = {
    list: vi.fn(), get: vi.fn(), upsert: vi.fn(), updateConfig: vi.fn(), updateEnabled: vi.fn(), delete: vi.fn(),
  };
  const client = {
    listPlugins: vi.fn(), getPlugin: vi.fn().mockResolvedValue(plugin),
    installPluginPackage: vi.fn().mockResolvedValue(plugin), setPluginEnabled: vi.fn(), deletePlugin: vi.fn(),
  };
  return { repo, client, controlPlane: new RemotePluginControlPlane(repo as any, client) };
}

describe('RemotePluginControlPlane configuration metadata', () => {
  it('persists configuration as TS metadata without claiming Java runtime application', async () => {
    const { repo, controlPlane } = fixture();

    await expect(controlPlane.updateConfig('judicial-analysis', { threshold: 5 }))
      .resolves.toEqual({
        pluginId: 'judicial-analysis',
        configUpdated: true,
        config: { threshold: 5 },
        configPersistence: 'ts_metadata',
        runtimeApplied: false,
      });
    expect(repo.updateConfig).not.toHaveBeenCalled();
    expect(repo.upsert).toHaveBeenCalledWith({
      id: 'judicial-analysis',
      name: 'judicial-analysis',
      version: '1.0.0',
      enabled: false,
      config: { threshold: 5 },
    });
  });

  it('rejects configuration for a plugin absent from Java', async () => {
    const { repo, controlPlane } = fixture(null);

    await expect(controlPlane.updateConfig('db-only', { threshold: 5 }))
      .rejects.toMatchObject({ httpStatus: 404 });
    expect(repo.upsert).not.toHaveBeenCalled();
  });

  it('preserves saved configuration when reinstalling a plugin', async () => {
    const plugin = javaPlugin({
      pluginId: 'demo', name: 'Demo', version: '1.1.0', desiredEnabled: true,
      enabled: true, active: true, loaded: true, activationStatus: 'active',
      generation: 2, toolNames: ['demo_tool'],
    });
    const { repo, client, controlPlane } = fixture(plugin);
    repo.get.mockResolvedValue({
      id: 'demo', name: 'Demo', version: '1.0.0', enabled: true,
      config: { threshold: 5 },
    });

    await controlPlane.installZip(pluginZip('demo', '1.1.0'));

    expect(client.installPluginPackage).toHaveBeenCalledOnce();
    expect(repo.upsert).toHaveBeenCalledWith({
      id: 'demo', name: 'Demo', version: '1.1.0', enabled: true,
      config: { threshold: 5 },
    });
  });

  it('leaves new plugin configuration unset so manifest defaults apply', async () => {
    const plugin = javaPlugin({
      pluginId: 'demo', name: 'Demo', desiredEnabled: true,
      enabled: true, active: true, loaded: true, activationStatus: 'active',
      generation: 1, toolNames: ['demo_tool'],
    });
    const { repo, controlPlane } = fixture(plugin);
    repo.get.mockResolvedValue(undefined);

    await controlPlane.installZip(pluginZip('demo', '1.0.0'));

    expect(repo.upsert).not.toHaveBeenCalled();
  });
});
