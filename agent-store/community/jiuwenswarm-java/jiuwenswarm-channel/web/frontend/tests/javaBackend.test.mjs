import test from 'node:test';
import assert from 'node:assert/strict';
import { fileURLToPath } from 'node:url';
import { resolveConfig } from 'vite';
import { parseModelConfigurationJson } from '../node_modules/.cache/java-backend/modelConfigImport.mjs';

const root = fileURLToPath(new URL('..', import.meta.url));

test('dev server proxies Gateway routes by default', async () => {
  const config = await resolveConfig({ root }, 'serve');
  assert.equal(config.server.host, '127.0.0.1');
  assert.equal(config.server.port, 5174);
  for (const route of ['/api', '/ws', '/ws/git', '/file-api']) {
    assert.equal(config.server.proxy[route].target, 'http://127.0.0.1:18999');
  }
  assert.equal(config.server.proxy['/ws/git'].ws, true);
  assert.equal(config.define?.['import.meta.env.VITE_JIUWENSWARM_BACKEND'], undefined);
});

test('model import accepts bootstrap and Python models.defaults formats', () => {
  const bootstrap = parseModelConfigurationJson(
    JSON.stringify({
      MODEL_NAME: 'fixture',
      API_BASE: 'http://127.0.0.1',
      API_KEY: 'fixture-only',
      MODEL_PROVIDER: 'OpenAI',
    }),
  );
  assert.equal(bootstrap[0].model_name, 'fixture');
  assert.equal(bootstrap[0].is_default, true);
  const models = parseModelConfigurationJson(
    JSON.stringify({
      models: {
        defaults: [
          {
            model_client_config: { model_name: 'fixture', api_base: 'http://127.0.0.1', client_provider: 'OpenAI' },
          },
        ],
      },
    }),
  );
  assert.equal(models[0].model_provider, 'OpenAI');
  assert.throws(() => parseModelConfigurationJson('{}'), /requires/);
  assert.throws(() => parseModelConfigurationJson('[]'), /does not contain/);
});
