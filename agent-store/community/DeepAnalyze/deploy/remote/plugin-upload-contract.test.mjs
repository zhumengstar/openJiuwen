import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = fileURLToPath(new URL('.', import.meta.url));

test('TS and Java share the uploaded plugin directory', () => {
  const source = readFileSync(resolve(root, 'docker-compose.yml'), 'utf8');
  assert.match(source, /DEEPANALYZE_PLUGIN_ROOT: \/app\/data\/plugins/);
  assert.match(source, /DEEPANALYZE_PLUGINS_ROOT: \/app\/data\/plugins/);
  const volumes = source.match(/deepanalyze-data:\/app\/data/g) ?? [];
  assert(volumes.length >= 2, 'both TS and Java must mount the shared data volume');
});
