import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';

const root = fileURLToPath(new URL('../../', import.meta.url));
const dockerfile = readFileSync(`${root}Dockerfile.prod`, 'utf8').replaceAll('\r\n', '\n');
const buildScript = readFileSync(`${root}build.ts`, 'utf8');

test('frontend builder keeps cross-directory logger imports resolvable', () => {
  const frontendStage = dockerfile.split('AS frontend-builder')[1].split('# --- Stage 2:')[0];
  const copyFrontend = frontendStage.indexOf('COPY frontend/ ./');
  const copyBackendSrc = frontendStage.indexOf('COPY src/ /src/');
  const buildFrontend = frontendStage.indexOf('RUN bun run build');
  assert(copyFrontend >= 0 && copyBackendSrc > copyFrontend && buildFrontend > copyBackendSrc);
});

test('backend bundle leaves pg-cloudflare to its runtime conditional require', () => {
  const externals = buildScript.match(/const externals = \[([\s\S]*?)\];/)?.[1] ?? '';
  assert.match(externals, /["']pg-cloudflare["']/);
});

test('runtime dependency install retains sharp optional native binaries', () => {
  const runtimeInstall = dockerfile
    .split('# Production dependencies.')[1]
    .split('# === COMPILED BACKEND')[0];
  assert.doesNotMatch(runtimeInstall, /--no-optional/);
  assert.match(runtimeInstall, /bun install --production --no-frozen-lockfile/);
  assert.match(runtimeInstall, /bun install --production\n/);
});

test('Dockerfile uses valid Bun lockfile flags', () => {
  assert.doesNotMatch(dockerfile, /--frozen-lockfile=false/);
});
