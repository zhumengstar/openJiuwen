import { readFileSync } from 'node:fs';
import ts from 'typescript';
import { describe, expect, it, vi } from 'vitest';

// Importing main starts the server and migrations. Execute only the actual
// isolated startup function/guard, substituting its I/O dependencies.
const source = readFileSync(new URL('../../main.ts', import.meta.url), 'utf8');
const file = ts.createSourceFile('main.ts', source, ts.ScriptTarget.Latest, true);
const transpile = (text: string) => ts.transpileModule(text, {
  compilerOptions: { target: ts.ScriptTarget.ES2022, module: ts.ModuleKind.ESNext },
}).outputText;

function embeddingStartup(settings: any, sharedHost?: string) {
  const node = file.statements.find((n): n is ts.FunctionDeclaration =>
    ts.isFunctionDeclaration(n) && n.name?.text === 'autoConfigureEmbedding');
  if (!node) { throw new Error('Embedding startup function missing'); }
  const body = transpile(node.getText(file)).replace(/\bimport\(/g, 'loadModule(');
  const save = vi.fn(async () => {});
  const fetch = vi.fn(async (_url: string, _options?: unknown) => ({ ok: true }));
  const modules: Record<string, unknown> = {
    './store/repos/index.ts': { getRepos: async () => ({ settings: {
      getProviderSettings: async () => settings, saveProviderSettings: save,
    } }) },
    './store/pg.ts': { getPool: async () => ({ synthetic: true }) },
    './store/repos/module-states.ts': { PgModuleStatesRepo: class {
      async get() { return { mode: 'local' }; }
    } },
  };
  const loadModule = async (name: string) => {
    if (!(name in modules)) { throw new Error(`Unexpected startup I/O: ${name}`); }
    return modules[name];
  };
  const run = new Function('process', 'loadModule', 'fetch', 'logInfo', 'logWarn', 'errorMessage',
    `${body};return autoConfigureEmbedding;`)(
    { env: { EMBEDDING_HOST: '127.0.0.1', EMBEDDING_PORT: '11435', EMBEDDING_SHARED_HOST: sharedHost } },
    loadModule, fetch, () => {}, () => {}, String,
  ) as () => Promise<void>;
  return { run, save, fetch };
}

describe('source nonlocal startup contracts', () => {
  it('never schedules local document execution or recovery at startup', () => {
    // F06 transfers ownership for every deployment, including an unset URL.
    // Inspect executable calls rather than a log or an obsolete URL guard.
    const forbidden = /^(restoreProcessingConcurrency|recoverAndWatchStuckDocuments|processDocument|resumeProcessingQueue)$/;
    const calls: string[] = [];
    const visit = (node: ts.Node) => {
      if (ts.isCallExpression(node)) {
        const target = ts.isPropertyAccessExpression(node.expression) ? node.expression.name.text : node.expression.getText(file);
        if (forbidden.test(target)) calls.push(target);
      }
      ts.forEachChild(node, visit);
    };
    visit(file);
    expect(calls).toEqual([]);
    expect(source).not.toMatch(/import\(["'][^"']*(?:processing-queue|document-queue|document-recovery)["']\)/);
  });

  it('updates a provider using shared host while probing loopback', async () => {
    const settings = { providers: [{ id: 'local-bge-m3', endpoint: 'http://old:11435/v1', enabled: true }], defaults: { embedding: 'local-bge-m3' } };
    const io = embeddingStartup(settings, 'host.docker.internal');
    await io.run();
    expect(io.fetch.mock.calls[0]?.[0]).toBe('http://127.0.0.1:11435/health');
    expect(settings.providers[0].endpoint).toBe('http://host.docker.internal:11435/v1');
    expect(io.save).toHaveBeenCalledWith(settings);
  });

  it.each(['host.docker.internal', undefined])('registers a new provider with the shared host or probe fallback (%s)', async (sharedHost) => {
    const settings: any = { providers: [], defaults: { embedding: '' } };
    const io = embeddingStartup(settings, sharedHost);
    await io.run();
    expect(io.fetch.mock.calls[0]?.[0]).toBe('http://127.0.0.1:11435/health');
    expect(settings.providers[0].endpoint).toBe(`http://${sharedHost ?? '127.0.0.1'}:11435/v1`);
    expect(settings.defaults.embedding).toBe('local-bge-m3');
    expect(io.save).toHaveBeenCalledWith(settings);
  });
});
