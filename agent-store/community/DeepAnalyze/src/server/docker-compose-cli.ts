// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 编码规范：为单语句分支补充花括号

/**
 * Docker compose CLI adapter — prefers `docker compose` plugin, falls back
 * to standalone `docker-compose` binary. Some envs only ship the standalone
 * binary (no cli-plugins dir), so we probe once at first use and cache.
 *
 * Usage:
 *   import { composeCli } from './docker-compose-cli.js';
 *   const cli = await composeCli();
 *   await execFileAsync(cli.binary, [...cli.args, '-f', composeFile, 'up', '-d', service]);
 */

import { execFile } from 'node:child_process';
import { promisify } from 'node:util';

const execFileAsync = promisify(execFile);

export type DockerComposeCli = { binary: 'docker' | 'docker-compose'; args: string[] };

let _cli: DockerComposeCli | null = null;

/** Resolve the docker compose CLI variant, probing once and caching. */
export async function composeCli(): Promise<DockerComposeCli> {
  if (_cli) { return _cli; }
  try {
    await execFileAsync('docker', ['compose', 'version'], { timeout: 5000 });
    _cli = { binary: 'docker', args: ['compose'] };
  } catch {
    _cli = { binary: 'docker-compose', args: [] };
  }
  return _cli;
}

/** Reset the cached probe. Test-only. */
export function _resetComposeCliCache(): void {
  _cli = null;
}
