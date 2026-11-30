import { readdir, readFile } from 'node:fs/promises';
import { join, resolve } from 'node:path';
import type {
  AgentPluginState,
  PluginConfigResult,
  PluginDeleteResult,
  PluginDiscoverResult,
  PluginInstallResult,
  PluginManifest,
  PluginReloadResult,
} from './agent-engine.js';
import {
  AGENT_ENGINE_ERROR_CODES,
  AgentEngineError,
} from './agent-engine-errors.js';
import type {
  JavaPluginDeleteResult,
  JavaPluginState,
} from './agent-engine-client.js';
import { inspectPluginZip } from './plugin-package-installer.js';
import type { PluginZipSkill } from './plugin-package-installer.js';
import type { AgentSkillRepo, Plugin, PluginRepo } from '../../../store/repos/interfaces.js';

export interface RemotePluginClient {
  listPlugins(): Promise<JavaPluginState[]>;
  getPlugin(pluginId: string): Promise<JavaPluginState | null>;
  installPluginPackage(zip: Uint8Array): Promise<JavaPluginState>;
  setPluginEnabled(pluginId: string, enabled: boolean): Promise<JavaPluginState>;
  deletePlugin(pluginId: string): Promise<JavaPluginDeleteResult>;
}

export type RemotePluginState = AgentPluginState & JavaPluginState;

export type RemotePluginReloadResult = PluginReloadResult & JavaPluginState;

export type RemotePluginInstallResult = PluginInstallResult & JavaPluginState;

export interface RemotePluginConfigResult extends PluginConfigResult {
  config: Record<string, unknown>;
  configPersistence: 'ts_metadata';
  runtimeApplied: false;
}

export interface RemotePluginControlPlaneDeps {
  skillRepo: AgentSkillRepo;
  reconcileSkills: (tenantId: string, names: string[]) => Promise<unknown>;
}

interface DiscoveredManifest {
  id: string;
  manifest: Record<string, unknown>;
}

function directAgentTypes(manifest: Record<string, unknown>): string[] {
  return Array.isArray(manifest.agents)
    ? manifest.agents.map((agent) => typeof agent === 'string' ? agent
      : (agent as Record<string, unknown> | undefined)?.agentType)
      .filter((type): type is string => typeof type === 'string')
    : [];
}

function manifestAuthor(manifest: Record<string, unknown>): string | undefined {
  if (typeof manifest.author === 'string') { return manifest.author; }
  const author = manifest.author as Record<string, unknown> | undefined;
  return typeof author?.name === 'string' ? author.name : undefined;
}

function unsupportedLocalInstall(): AgentEngineError {
  return new AgentEngineError(
    undefined,
    'Remote plugin installation requires a multipart ZIP upload; local directories and manifest-only registration are not installed on the Java host.',
    { httpStatusOverride: 400 },
  );
}

/** Java owns packages and runtime state; TS only supplements display and config metadata. */
export class RemotePluginControlPlane {
  constructor(
    private readonly repo: PluginRepo,
    private readonly client: RemotePluginClient,
    private readonly deps?: RemotePluginControlPlaneDeps,
  ) {}

  private async readManifests(searchPaths?: string[]): Promise<DiscoveredManifest[]> {
    const roots = searchPaths?.map((path) => resolve(path))
      ?? [resolve(process.env.DEEPANALYZE_PLUGIN_ROOT ?? 'plugins')];
    const discovered: DiscoveredManifest[] = [];
    const seen = new Set<string>();
    for (const root of roots) {
      let entries;
      try {
        entries = await readdir(root, { withFileTypes: true });
      } catch {
        continue;
      }
      for (const entry of entries) {
        if (!entry.isDirectory()) { continue; }
        try {
          const manifest = JSON.parse(
            await readFile(join(root, entry.name, 'plugin.json'), 'utf8'),
          ) as Record<string, unknown>;
          const id = typeof manifest.name === 'string' ? manifest.name : '';
          if (!id || seen.has(id)) { continue; }
          seen.add(id);
          discovered.push({ id, manifest });
        } catch {
          // Discovery is read-only; malformed local candidates are skipped.
        }
      }
    }
    return discovered;
  }

  private state(
    java: JavaPluginState,
    row?: Plugin,
    manifest?: Record<string, unknown>,
  ): RemotePluginState {
    return {
      ...java,
      id: java.pluginId,
      name: java.name || java.pluginId,
      version: java.version,
      description: typeof manifest?.description === 'string' ? manifest.description : '',
      author: manifest ? manifestAuthor(manifest) : undefined,
      enabled: java.enabled,
      loaded: java.loaded,
      config: row?.config
        ?? (manifest?.defaultConfig as Record<string, unknown> | undefined)
        ?? {},
      toolNames: java.toolNames,
      agentTypes: manifest ? directAgentTypes(manifest) : [],
      loadedAt: java.loaded ? java.updatedAt : '',
      error: null,
    };
  }

  async list(): Promise<RemotePluginState[]> {
    const [plugins, rows, manifests] = await Promise.all([
      this.client.listPlugins(),
      this.repo.list(),
      this.readManifests(),
    ]);
    const rowsById = new Map(rows.map((row) => [row.id, row]));
    const manifestsById = new Map(manifests.map((item) => [item.id, item.manifest]));
    return plugins.map((plugin) => this.state(
      plugin,
      rowsById.get(plugin.pluginId),
      manifestsById.get(plugin.pluginId),
    ));
  }

  async get(pluginId: string): Promise<RemotePluginState | null> {
    const plugin = await this.client.getPlugin(pluginId);
    if (!plugin) { return null; }
    const [row, manifests] = await Promise.all([
      this.repo.get(pluginId),
      this.readManifests(),
    ]);
    return this.state(
      plugin,
      row,
      manifests.find((item) => item.id === pluginId)?.manifest,
    );
  }

  async register(_manifest: PluginManifest): Promise<AgentPluginState> {
    throw unsupportedLocalInstall();
  }

  async setEnabled(
    pluginId: string,
    enabled: boolean,
    options: { tenantId?: string } = {},
  ): Promise<RemotePluginReloadResult> {
    let plugin = await this.client.setPluginEnabled(pluginId, enabled);
    // Java persists desired state after rebuilding its generation. Replaying the
    // same idempotent request lets that generation see the just-persisted state.
    if (plugin.active !== enabled) {
      plugin = await this.client.setPluginEnabled(pluginId, enabled);
    }
    if (plugin.active !== enabled) {
      throw new AgentEngineError(
        AGENT_ENGINE_ERROR_CODES.internal,
        `Java plugin "${pluginId}" did not converge to the ${enabled ? "enabled" : "disabled"} state.`,
      );
    }
    const skillNames = await this.setPluginSkillsActive(pluginId, enabled);
    await this.reconcilePluginSkills(skillNames, options.tenantId ?? 'default-user');
    return { ...plugin, success: true };
  }

  private async pluginSkillNames(pluginId: string): Promise<string[]> {
    if (!this.deps) { return []; }
    return (await this.deps.skillRepo.listBySource('plugin'))
      .filter((skill) => skill.pluginId === pluginId)
      .map((skill) => skill.name);
  }

  private async reconcilePluginSkills(names: string[], tenantId: string): Promise<void> {
    if (!this.deps || names.length === 0) { return; }
    await this.deps.reconcileSkills(tenantId, names);
  }

  private async setPluginSkillsActive(pluginId: string, active: boolean): Promise<string[]> {
    const names = await this.pluginSkillNames(pluginId);
    if (names.length === 0) { return names; }
    const skills = await this.deps?.skillRepo.listBySource('plugin');
    for (const skill of skills ?? []) {
      if (skill.pluginId === pluginId && skill.isActive !== active) {
        await this.deps?.skillRepo.update(skill.id, { isActive: active });
      }
    }
    return names;
  }

  async unregister(
    pluginId: string,
    options: { tenantId?: string } = {},
  ): Promise<PluginDeleteResult & JavaPluginDeleteResult> {
    const result = await this.client.deletePlugin(pluginId);
    const names = await this.pluginSkillNames(pluginId);
    if (names.length > 0 && this.deps) {
      const skills = await this.deps.skillRepo.listBySource('plugin');
      for (const skill of skills) {
        if (skill.pluginId === pluginId) {
          await this.deps.skillRepo.delete(skill.id);
        }
      }
    }
    await this.reconcilePluginSkills(names, options.tenantId ?? 'default-user');
    return result;
  }

  async updateConfig(
    pluginId: string,
    config: Record<string, unknown>,
  ): Promise<RemotePluginConfigResult> {
    if (config === null || Array.isArray(config)) {
      throw new AgentEngineError(undefined, 'Plugin config must be a JSON object.', {
        httpStatusOverride: 400,
      });
    }
    const plugin = await this.client.getPlugin(pluginId);
    if (!plugin) {
      throw new AgentEngineError(undefined, `Plugin "${pluginId}" not found.`, {
        httpStatusOverride: 404,
      });
    }
    await this.repo.upsert({
      id: pluginId,
      name: plugin.name,
      version: plugin.version,
      enabled: plugin.enabled,
      config,
    });
    return {
      pluginId,
      configUpdated: true,
      config,
      configPersistence: 'ts_metadata',
      runtimeApplied: false,
    };
  }

  private async registerPluginSkills(
    pluginId: string,
    skills: PluginZipSkill[],
    tenantId: string,
  ): Promise<string[]> {
    if (!this.deps || skills.length === 0) { return []; }
    const names: string[] = [];
    for (const skill of skills) {
      const existing = await this.deps.skillRepo.getByNameAndSource(skill.name, 'plugin');
      if (existing && existing.pluginId !== null && existing.pluginId !== pluginId) {
        throw new AgentEngineError(
          AGENT_ENGINE_ERROR_CODES.validation,
          `技能名称 "${skill.name}" 已被插件 "${existing.pluginId}" 占用。`,
          { httpStatusOverride: 409 },
        );
      }
      const values = {
        name: skill.name,
        description: skill.description,
        prompt: skill.prompt,
        tools: ['*'],
        source: 'plugin' as const,
        pluginId,
        isActive: true,
      };
      if (existing) {
        await this.deps.skillRepo.update(existing.id, values);
      } else {
        await this.deps.skillRepo.create({ ...values, tenantId });
      }
      names.push(skill.name);
    }
    return names;
  }

  async installZip(
    zip: Uint8Array,
    options: { tenantId?: string } = {},
  ): Promise<RemotePluginInstallResult> {
    const manifest = inspectPluginZip(zip);
    const plugin = await this.client.installPluginPackage(zip);
    const existing = await this.repo.get(plugin.pluginId);
    if (existing) {
      await this.repo.upsert({
        id: plugin.pluginId,
        name: plugin.name,
        version: plugin.version,
        enabled: plugin.enabled,
        config: existing.config,
      });
    }
    const skillNames = await this.registerPluginSkills(
      plugin.pluginId,
      manifest.skills,
      options.tenantId ?? 'default-user',
    );
    await this.reconcilePluginSkills(skillNames, options.tenantId ?? 'default-user');
    return { ...plugin, installed: true };
  }

  async install(_packagePath: string): Promise<PluginInstallResult> {
    throw unsupportedLocalInstall();
  }

  async discover(searchPaths?: string[]): Promise<PluginDiscoverResult[]> {
    return (await this.readManifests(searchPaths)).map(({ id, manifest }) => ({
      id,
      name: typeof manifest.name === 'string' ? manifest.name : id,
      version: typeof manifest.version === 'string' ? manifest.version : '0.0.1',
    }));
  }
}
