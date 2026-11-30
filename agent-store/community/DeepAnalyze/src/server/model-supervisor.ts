// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 编码规范：为单语句分支补充花括号、合并重复导入；编码规范：日志输出统一收口到 logger；移除 Docling 启动占位配置

// =============================================================================
// DeepAnalyze - Module Supervisor
// Manages lifecycle of local module processes (subprocess + Docker).
// Reads/writes module_states table as single source of truth.
// =============================================================================

import { spawn, execFile } from 'node:child_process';
import { promisify } from 'node:util';
import path from 'node:path';
import { PROJECT_ROOT } from '../core/paths.js';
import type { PgModuleStatesRepo, ModuleId, ModuleState } from '../store/repos/module-states.ts';
import { composeCli as detectComposeCli, _resetComposeCliCache } from './docker-compose-cli.ts';
import { logInfo } from '../utils/logger.js';


const execFileAsync = promisify(execFile);

// Re-export for backward compatibility with existing tests that import
// _resetComposeCliCache from model-supervisor.
export { _resetComposeCliCache };

export type ServiceStatus =
  | { status: 'running'; pid?: number; port?: number }
  | { status: 'stopped' }
  | { status: 'error'; error: string }
  | { status: 'disabled'; reason?: string };

interface RunningService {
  pid?: number;
  port: number;
  process?: any; // ChildProcess
  startedAt: Date;
  repo?: PgModuleStatesRepo;
}

// Module-specific launch configuration
interface LaunchSpec {
  scriptPath?: string;       // for python3 subprocess
  cliCommand?: string;       // for CLI subprocess (e.g., 'mineru-api')
  cliArgs?: (port: number, state: ModuleState) => string[];  // args for cliCommand
  portEnv?: string;          // env var name for port
  defaultPort: number;
  dockerService?: string;    // docker compose service name
  dockerProfile?: string;    // compose profile
  healthUrl: (port: number) => string;
  args?: (weightsPath: string, gpuRequired: boolean) => string[];
  envExtras?: (state: ModuleState) => Record<string, string>;
}

const LAUNCH_SPECS: Partial<Record<ModuleId, LaunchSpec>> = {
  embedding: {
    scriptPath: path.join(PROJECT_ROOT, 'embedding_server.py'),
    portEnv: 'EMBEDDING_PORT',
    defaultPort: 11435,
    healthUrl: (p) => `http://127.0.0.1:${p}/health`,
    args: (weightsPath) => ['--host', '127.0.0.1', '--port', '', '--model-path', weightsPath],
    envExtras: (state) => ({
      EMBEDDING_DEVICE: process.env.EMBEDDING_DEVICE ?? (state.gpuRequired ? 'cuda' : 'cpu'),
      EMBEDDING_DEVICE_ID: process.env.EMBEDDING_DEVICE_ID ?? '0',
    }),
  },
  asr: {
    scriptPath: path.join(PROJECT_ROOT, 'whisper-service', 'main.py'),
    portEnv: 'WHISPER_HTTP_PORT',
    defaultPort: 9877,
    healthUrl: (p) => `http://127.0.0.1:${p}/health`,
    args: () => ['--http', '--host', '127.0.0.1', '--port', ''],
    envExtras: (state) => ({
      WHISPER_DEVICE: process.env.WHISPER_DEVICE ?? (state.gpuRequired ? 'cuda' : 'cpu'),
      WHISPER_DEVICE_ID: process.env.WHISPER_DEVICE_ID ?? '0',
      WHISPER_BACKEND: process.env.WHISPER_BACKEND ?? 'openai-whisper',
      WHISPER_MODEL_SIZE: process.env.WHISPER_MODEL_SIZE ?? 'base',
    }),
  },
};

class ModelSupervisor {
  private running = new Map<ModuleId, RunningService>();

  async startService(repo: PgModuleStatesRepo, moduleId: ModuleId): Promise<ServiceStatus> {
    if (moduleId === 'mineru') {
      return { status: 'error', error: 'MinerU is managed by mineru-local-manager' };
    }
    const state = await repo.get(moduleId);
    if (!state) { return { status: 'disabled', reason: 'module not configured' }; }
    if (state.status === 'not_installed') {
      return { status: 'error', error: 'module not installed' };
    }
    if (state.mode !== 'local') {
      return { status: 'disabled', reason: `module mode is ${state.mode}` };
    }

    const spec = LAUNCH_SPECS[moduleId];
    if (!spec) {
      return { status: 'error', error: `no launch specification for ${moduleId}` };
    }
    const port = parseInt(process.env[spec.portEnv ?? ''] || '', 10) || spec.defaultPort;

    try {
      if (state.processType === 'docker' && spec.dockerService) {
        try {
          return await this.startDocker(repo, moduleId, spec, port);
        } catch (dockerErr) {
          // Docker failed — try subprocess fallback if available (#138)
          if (spec.cliCommand || spec.scriptPath) {
            logInfo(`[supervisor] ${moduleId} Docker start failed (${dockerErr instanceof Error ? dockerErr.message : String(dockerErr)}), trying subprocess...`);
            return await this.startSubprocess(repo, moduleId, spec, port, state);
          }
          throw dockerErr;
        }
      } else if (spec.cliCommand || spec.scriptPath) {
        return await this.startSubprocess(repo, moduleId, spec, port, state);
      }
      return { status: 'error', error: 'no launch method configured' };
    } catch (err: any) {
      await repo.upsert({
        moduleId,
        status: 'error',
        lastError: err?.message ?? String(err),
      });
      return { status: 'error', error: err?.message ?? String(err) };
    }
  }

  private async startSubprocess(
    repo: PgModuleStatesRepo,
    moduleId: ModuleId,
    spec: LaunchSpec,
    port: number,
    state: ModuleState,
  ): Promise<ServiceStatus> {
    let cmd: string;
    let cmdArgs: string[];

    if (spec.cliCommand) {
      // CLI subprocess mode (e.g., 'mineru-api --host 0.0.0.0 --port 8001')
      cmd = spec.cliCommand;
      cmdArgs = spec.cliArgs?.(port, state) ?? [];
    } else if (spec.scriptPath) {
      // Python script mode (e.g., 'python3 embedding_server.py --port ...')
      cmd = 'python3';
      const args = (spec.args?.(state.weightsPath ?? '', state.gpuRequired) ?? [])
        .map((a) => (a === '' ? String(port) : a));
      cmdArgs = [spec.scriptPath, ...args];
    } else {
      throw new Error('no scriptPath or cliCommand configured');
    }

    const child = spawn(cmd, cmdArgs, {
      env: {
        ...process.env,
        ...(spec.portEnv ? { [spec.portEnv]: String(port) } : {}),
        HF_ENDPOINT: process.env.HF_ENDPOINT || 'https://hf-mirror.com',
        // Restore proxy env for subprocesses. DA's main.ts clears HTTP_PROXY/HTTPS_PROXY
        // from process.env at startup (to prevent Bun's fetch from routing through proxy),
        // but saves the original value to DEEPANALYZE_WEB_PROXY. Subprocesses like
        // Python model services use Python's requests library which reads
        // these env vars for model downloads. Without this, proxy environments can't
        // download models. See issues #190 and #191.
        ...(process.env.DEEPANALYZE_WEB_PROXY ? {
          HTTPS_PROXY: process.env.DEEPANALYZE_WEB_PROXY,
          HTTP_PROXY: process.env.DEEPANALYZE_WEB_PROXY,
          https_proxy: process.env.DEEPANALYZE_WEB_PROXY,
          http_proxy: process.env.DEEPANALYZE_WEB_PROXY,
        } : {}),
        ...(spec.envExtras?.(state) ?? {}),
      },
      stdio: ['ignore', 'pipe', 'pipe'],
    });

    const service: RunningService = { pid: child.pid, port, process: child, startedAt: new Date(), repo };
    this.running.set(moduleId, service);

    child.on('exit', (code) => {
      this.running.delete(moduleId);
      logInfo(`[supervisor] ${moduleId} exited with code ${code}`);
    });

    await repo.upsert({
      moduleId,
      status: 'running',
      startedAt: new Date(),
      lastError: null,
    });

    return { status: 'running', pid: child.pid, port };
  }

  private async startDocker(
    repo: PgModuleStatesRepo,
    moduleId: ModuleId,
    spec: LaunchSpec,
    port: number,
  ): Promise<ServiceStatus> {
    if (!spec.dockerService) { throw new Error('missing dockerService'); }
    const composeFile = path.join(PROJECT_ROOT, 'docker-compose.dev.yml');

    // For modules with DEVICE build arg (e.g., MinerU), set MINERU_DEVICE
    // based on the module's gpuRequired state so docker compose picks the
    // correct torch variant (cpu vs cuda) at build time.
    const state = await repo.get(moduleId);
    const dockerEnv = { ...process.env };
    if (moduleId === 'mineru' && state?.gpuRequired) {
      dockerEnv.MINERU_DEVICE = 'cuda';
    }

    const composeCli = await detectComposeCli();
    await execFileAsync(
      composeCli.binary,
      [
        ...composeCli.args,
        '-f', composeFile,
        '--profile', spec.dockerProfile ?? spec.dockerService,
        'up', '-d', spec.dockerService,
      ],
      { timeout: 300000, env: dockerEnv },
    );

    this.running.set(moduleId, { port, startedAt: new Date(), repo });
    await repo.upsert({
      moduleId,
      status: 'running',
      startedAt: new Date(),
      lastError: null,
    });
    return { status: 'running', port };
  }

  async stopService(moduleId: ModuleId): Promise<ServiceStatus> {
    const service = this.running.get(moduleId);
    if (!service) { return { status: 'stopped' }; }

    if (service.process) {
      try { service.process.kill('SIGTERM'); } catch { /* ignore */ }
    } else {
      // Docker container
      const spec = LAUNCH_SPECS[moduleId];
      if (spec.dockerService) {
        const composeFile = path.join(PROJECT_ROOT, 'docker-compose.dev.yml');
        try {
          const composeCli = await detectComposeCli();
          await execFileAsync(composeCli.binary, [...composeCli.args, '-f', composeFile, 'stop', spec.dockerService], { timeout: 30000 });
        } catch { /* ignore */ }
      }
    }
    this.running.delete(moduleId);
    // Write stopped state back to module_states (status reverts to 'installed')
    if (service.repo) {
      await service.repo.upsert({ moduleId, status: 'installed', startedAt: null, lastError: null });
    }
    return { status: 'stopped' };
  }

  getStatus(): Record<string, ServiceStatus> {
    const result: Record<string, ServiceStatus> = {};
    for (const [id, svc] of this.running.entries()) {
      result[id] = { status: 'running', pid: svc.pid, port: svc.port };
    }
    return result;
  }

  async stopAll(): Promise<void> {
    const ids = Array.from(this.running.keys());
    await Promise.all(ids.map((id) => this.stopService(id)));
  }
}

let instance: ModelSupervisor | null = null;

export function getModelSupervisor(): ModelSupervisor {
  if (!instance) { instance = new ModelSupervisor(); }
  return instance;
}

export function _resetSupervisor(): void {
  instance = null;
}
