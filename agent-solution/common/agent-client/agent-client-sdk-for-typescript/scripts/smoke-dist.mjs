/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

// 构建产物冒烟：CJS require 与 ESM import 都能加载并完成一次调用；模拟 Node 18 无全局 crypto。
import { createRequire } from 'node:module';

const require = createRequire(import.meta.url);

function stubFetch() {
    return async (_url, init) => {
        const request = JSON.parse(init.body);
        const body = JSON.stringify({ jsonrpc: '2.0', id: request.id, result: { task: { id: 't-1',
            contextId: 'conv-1', status: { state: 'TASK_STATE_COMPLETED' },
            artifacts: [{ artifactId: 'a', parts: [{ text: 'ok' }] }] } } });
        return new Response(body, { status: 200, headers: { 'content-type': 'application/json' } });
    };
}

async function run(label, api) {
    const client = api.createAgentClient({ endpoint: { kind: 'RUNTIME', url: 'http://localhost:9' },
        conversationId: 'conv-1', fetch: stubFetch() });
    client.tools().register({ toolId: 'echo', kind: 'OBSERVATION' }, args => ({ result: args }));
    client.exposeInConversation(client.conversationId, { type: 'all' });
    const call = client.invoke({ mode: 'BLOCKING', input: 'hi' });
    const handle = await call.accepted();
    const result = await call.completion();
    if (handle.invocationRef !== call.invocationRef || handle.diagnosticTaskRef !== 't-1'
        || (await call.result).taskState !== result.taskState) {
        throw new Error(`${label}: incompatible semantic entry points`);
    }
    if ('COMPLETED' !== result.taskState || 'ok' !== result.finalText || !/^inv-/.test(result.invocationRef)) {
        throw new Error(`${label}: unexpected result ${JSON.stringify(result)}`);
    }
    client.close();
    const streamClient = api.createAgentClient({ endpoint: { kind: 'RUNTIME', url: 'http://localhost:9' },
        conversationId: 'conv-1', fetch: stubFetch() });
    const events = [];
    await api.createAgUiAdapter(streamClient).invoke({ input: 'hi' }, event => events.push(event)).completion();
    if (events[0]?.type !== 'RUN_STARTED' || events.at(-1)?.type !== 'RUN_FINISHED'
        || events.filter(e => e.type === 'TEXT_MESSAGE_CONTENT').map(e => e.delta).join('') !== 'ok') {
        throw new Error(`${label}: AG-UI event projection failed`);
    }
    streamClient.close();
    process.stdout.write(`${label}: ok\n`);
}

const cjs = require('../dist/cjs/index.js');
await run('cjs require', cjs);
const esm = await import('../dist/esm/index.js');
await run('esm import', esm);
const agUiCjs = require('@openjiuwen/agent-client/ag-ui');
const agUiEsm = await import('@openjiuwen/agent-client/ag-ui');
if (typeof agUiCjs.createAgUiAdapter !== 'function' || typeof agUiEsm.createAgUiAdapter !== 'function') {
    throw new Error('AG-UI package subpath is not exported');
}

const descriptor = Object.getOwnPropertyDescriptor(globalThis, 'crypto');
delete globalThis.crypto;
try {
    await run('esm without global crypto (Node 18.0 profile)', esm);
} finally {
    if (undefined !== descriptor) {
        Object.defineProperty(globalThis, 'crypto', descriptor);
    }
}
