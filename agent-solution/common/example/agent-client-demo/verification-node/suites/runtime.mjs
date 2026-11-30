/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

// TS agent-client × mock-runtime 端到端验收。
// 场景由 mock-runtime 的 POST /admin/scenario 绑定到 conversationId，不经过 Java UI。
// 与 Java verification-app 的 Runtime 套件的差异按 TS SDK 处理：
//   - RUNTIME 不上报 agentId，也不发送 Authorization（未配置 credentials）
//   - attributes 原样上 wire，不剥离 tenant
//   - 一个 client 只有一个 conversationId；多调用在同一 client 上串行
//   - recovery-circuit 的 Subscribe 503 会先 GetTask 对账。这个 mock 的 GetTask
//     会把仍在 WORKING 的任务推进为 COMPLETED，因此观察以 COMPLETED 结束，而不是熔断
//
import { createAgentClient, isAgentClientError } from '../../../../agent-client/agent-client-sdk-for-typescript/dist/esm/index.js';
import { createSuite } from '../harness.mjs';

const runtimeUrl = (process.env.MOCK_RUNTIME_URL ?? 'http://127.0.0.1:19090').replace(/\/+$/, '');

async function bind(conversationId, scenario) {
    const response = await fetch(`${runtimeUrl}/admin/scenario`, {
        method: 'POST',
        headers: { 'content-type': 'application/json' },
        body: JSON.stringify({ contextId: conversationId, scenario }),
    });
    if (!response.ok) {
        throw new Error(`bind ${scenario} failed: ${response.status} ${await response.text()}`);
    }
}

async function wireAfter(sequence) {
    const response = await fetch(`${runtimeUrl}/admin/requests?after=${sequence}`);
    if (!response.ok) {
        throw new Error(`wire log failed: ${response.status}`);
    }
    return response.json();
}

function clientFor(conversationId) {
    return createAgentClient({
        endpoint: { kind: 'RUNTIME', url: runtimeUrl },
        conversationId,
        retry: { initialDelayMs: 30, maxDelayMs: 60, multiplier: 2, maxConsecutiveFailures: 3,
            maxKnownTaskRecoveryAttempts: 6 },
    });
}

function depth(node) {
    const children = node?.children ?? [];
    return 0 === children.length ? 1 : 1 + Math.max(...children.map(depth));
}

async function untilTerminal(client, ref) {
    let snapshot = await client.getInvocation(ref);
    for (let attempt = 0; attempt < 4 && 'COMPLETED' !== snapshot.taskState && 'FAILED' !== snapshot.taskState;
        attempt++) {
        snapshot = await client.getInvocation(ref);
    }
    return snapshot;
}

async function streaming(id, scenario, conversationId, assert) {
    await bind(conversationId, scenario);
    const before = await wireAfter(0);
    const mark = before.at(-1)?.sequence ?? 0;
    const trees = [];
    const client = clientFor(conversationId);
    try {
        const call = client.invoke({
            mode: 'STREAMING', input: scenario, agentId: 'must-not-be-sent', traceId: `${id}-trace`,
            attributes: { tenant: 'visible-to-runtime' },
        });
        call.callTree((tree) => trees.push(tree));
        const snapshot = await call.completion();
        const records = await wireAfter(mark);
        await assert({ snapshot, trees, records, call, client });
    } finally {
        client.close();
    }
}

function assertRuntimeWire(id, records) {
    const creates = records.filter((record) => 'SendStreamingMessage' === record.method
        || 'SendMessage' === record.method);
    const create = creates[0];
    check(id, undefined === create?.authorization || null === create?.authorization,
        'RUNTIME request has no Authorization');
    check(id, undefined === create?.body?.params?.metadata?.agentId, 'agentId is not sent to Runtime');
    check(id, 'visible-to-runtime' === create?.body?.params?.metadata?.attributes?.tenant,
        'TS does not strip tenant from attributes');
    check(id, create?.body?.params?.metadata?.attributes?.traceId?.endsWith('-trace') ?? false, 'traceId is sent');
}

async function scenarioSingle(id) {
    await streaming(id, 'single', 'rt-single', async ({ snapshot, trees, records }) => {
        check(id, 'COMPLETED' === snapshot.taskState, `state=${snapshot.taskState}`);
        check(id, snapshot.finalText?.includes('completed the request') ?? false, `finalText=${snapshot.finalText}`);
        check(id, 'AVAILABLE' === snapshot.callTreeAvailability, `tree=${snapshot.callTreeAvailability}`);
        check(id, trees.length > 0, 'call tree listener received a snapshot');
        assertRuntimeWire(id, records);
    });
}

async function scenarioMulti(id) {
    const client = clientFor('rt-multi');
    try {
        await bind('rt-multi', 'single');
        const first = await client.invoke({ mode: 'STREAMING', input: 'one' }).completion();
        await bind('rt-multi', 'single');
        const second = await client.invoke({ mode: 'STREAMING', input: 'two' }).completion();
        check(id, first.taskId !== second.taskId, `distinct tasks ${first.taskId} / ${second.taskId}`);
        check(id, first.conversationId === second.conversationId, 'one conversation, two invocations');
    } finally {
        client.close();
    }
}

async function scenarioNested(id) {
    await streaming(id, 'nested-5', 'rt-nested', async ({ snapshot, trees }) => {
        const last = trees.at(-1);
        check(id, 'COMPLETED' === snapshot.taskState, `state=${snapshot.taskState}`);
        check(id, snapshot.finalText?.includes('five levels') ?? false, `finalText=${snapshot.finalText}`);
        check(id, 6 === depth(last?.root), `tree depth=${depth(last?.root)} (root + 5)`);
    });
}

async function scenarioParallel(id) {
    await streaming(id, 'parallel-interleave', 'rt-parallel', async ({ snapshot, trees }) => {
        const ids = (trees.at(-1)?.root.children ?? []).map((child) => child.key.taskId);
        check(id, 'COMPLETED' === snapshot.taskState, `state=${snapshot.taskState}`);
        check(id, ids.some((taskId) => taskId.endsWith('-b1')) && ids.some((taskId) => taskId.endsWith('-b2')),
            `children=${ids.join(',')}`);
    });
}

async function scenarioOutputBeforeEdge(id) {
    await streaming(id, 'output-before-edge', 'rt-orphan', async ({ snapshot, trees }) => {
        const child = trees.at(-1)?.root.children?.[0];
        const text = child?.artifacts?.[0]?.parts?.[0]?.text;
        check(id, 'COMPLETED' === snapshot.taskState, `state=${snapshot.taskState}`);
        check(id, 'Output arrived before delegation.' === text, `replayed orphan text=${text}`);
        check(id, 'LIVE' === trees.at(-1)?.completeness, `completeness=${trees.at(-1)?.completeness}`);
    });
}

async function scenarioInput(id) {
    await bind('rt-input', 'input-linear');
    const client = clientFor('rt-input');
    try {
        const call = client.invoke({ mode: 'STREAMING', input: 'need input' });
        const waiting = await call.completion();
        check(id, 'user_input' === waiting.pending?.kind, `pending=${waiting.pending?.kind}`);
        check(id, undefined !== waiting.pending?.items?.[0]?.pendingId, 'interrupt carries a resume target');
        const next = client.continueInput({ relatedInvocationRef: call.invocationRef, input: '8848' });
        const done = await next.completion();
        check(id, 'COMPLETED' === done.taskState, `continuation state=${done.taskState}`);
        check(id, done.finalText?.includes('8848') ?? false, `finalText=${done.finalText}`);
    } finally {
        client.close();
    }
}

async function scenarioInputIncomplete(id) {
    await bind('rt-input-gap', 'input-status-incomplete');
    const client = clientFor('rt-input-gap');
    try {
        const snapshot = await client.invoke({ mode: 'STREAMING', input: 'incomplete' }).completion();
        const item = 'user_input' === snapshot.pending?.kind ? snapshot.pending.items[0] : undefined;
        check(id, 'user_input' === snapshot.pending?.kind, `pending=${snapshot.pending?.kind}`);
        check(id, undefined === item?.pendingId, 'SDK does not invent a toolCallId for an interrupt-less status');
    } finally {
        client.close();
    }
}

async function scenarioClientTool(id) {
    await bind('rt-tool', 'client-tool');
    let runs = 0;
    const client = clientFor('rt-tool');
    try {
        client.registerTool({ toolId: 'local.echo', kind: 'OBSERVATION', description: 'echo' }, (args) => {
            runs += 1;
            return { result: { echo: args.text } };
        });
        client.setToolExposure({ type: 'all' });
        const snapshot = await client.invoke({ mode: 'STREAMING', input: 'use the tool' }).completion();
        check(id, 'COMPLETED' === snapshot.taskState, `state=${snapshot.taskState}`);
        check(id, 1 === runs, `local.echo executed once, actual=${runs}`);
        check(id, snapshot.finalText?.includes('hello from Runtime') ?? false, `finalText=${snapshot.finalText}`);
    } finally {
        client.close();
    }
}

async function scenarioResubscribe(id) {
    await bind('rt-resub', 'streaming-resubscribe');
    const methods = [];
    const client = createAgentClient({
        endpoint: { kind: 'RUNTIME', url: runtimeUrl },
        conversationId: 'rt-resub',
        fetch: async (url, init) => {
            methods.push(JSON.parse(String(init?.body)).method);
            return fetch(url, init);
        },
    });
    try {
        const snapshot = await client.invoke({ mode: 'STREAMING', input: 'drop' }).completion();
        check(id, 'COMPLETED' === snapshot.taskState, `state=${snapshot.taskState}`);
        check(id, 'PARTIAL' === snapshot.outputCompleteness, `completeness=${snapshot.outputCompleteness}`);
        check(id, methods.includes('SubscribeToTask'), `methods=${methods.join(',')}`);
    } finally {
        client.close();
    }
}

async function scenarioBlocking(id) {
    await bind('rt-block', 'blocking-gettask');
    const methods = [];
    const client = createAgentClient({
        endpoint: { kind: 'RUNTIME', url: runtimeUrl },
        conversationId: 'rt-block',
        retry: { initialDelayMs: 20, maxDelayMs: 40 },
        fetch: async (url, init) => {
            methods.push(JSON.parse(String(init?.body)).method);
            return fetch(url, init);
        },
    });
    try {
        const call = client.invoke({ mode: 'BLOCKING', input: 'wait' });
        const trees = [];
        call.callTree((tree) => trees.push(tree));
        const snapshot = await call.completion();
        check(id, 'COMPLETED' === snapshot.taskState, `state=${snapshot.taskState}`);
        check(id, 'UNAVAILABLE_FOR_MODE' === snapshot.callTreeAvailability, 'BLOCKING has no call tree');
        check(id, 0 === trees.length, 'callTree listener stays silent');
        check(id, methods.includes('GetTask'), `methods=${methods.join(',')}`);
        check(id, false === methods.some((method) => 'SendStreamingMessage' === method), 'BLOCKING does not open SSE');
    } finally {
        client.close();
    }
}

async function scenarioAsync(id) {
    await bind('rt-async', 'async-gettask');
    const methods = [];
    const client = createAgentClient({
        endpoint: { kind: 'RUNTIME', url: runtimeUrl },
        conversationId: 'rt-async',
        fetch: async (url, init) => {
            methods.push(JSON.parse(String(init?.body)).method);
            return fetch(url, init);
        },
    });
    try {
        const call = client.invoke({ mode: 'ASYNC', input: 'later' });
        const accepted = await call.result;
        check(id, 'WORKING' === accepted.taskState, `accepted while working, state=${accepted.taskState}`);
        check(id, !methods.includes('GetTask'), 'ASYNC does not poll before the host asks');
        const snapshot = await untilTerminal(client, call.invocationRef);
        check(id, 'COMPLETED' === snapshot.taskState, `host getInvocation reached ${snapshot.taskState}`);
        check(id, methods.filter((method) => 'GetTask' === method).length >= 1, `methods=${methods.join(',')}`);
        await call.completion();
    } finally {
        client.close();
    }
}

async function scenarioCircuit(id) {
    await bind('rt-circuit', 'recovery-circuit');
    const methods = [];
    const client = createAgentClient({
        endpoint: { kind: 'RUNTIME', url: runtimeUrl },
        conversationId: 'rt-circuit',
        fetch: async (url, init) => {
            methods.push(JSON.parse(String(init?.body)).method);
            return fetch(url, init);
        },
    });
    try {
        const snapshot = await client.invoke({ mode: 'STREAMING', input: 'fail subscribe' }).completion();
        check(id, 'COMPLETED' === snapshot.taskState,
            `503 subscription is reconciled by GetTask, state=${snapshot.taskState}`);
        check(id, methods.includes('SubscribeToTask') && methods.includes('GetTask'),
            `methods=${methods.join(',')}`);
    } finally {
        client.close();
    }
}

async function scenarioCreateUnknown(id) {
    await bind('rt-unknown', 'runtime-create-unknown');
    const methods = [];
    const client = createAgentClient({
        endpoint: { kind: 'RUNTIME', url: runtimeUrl },
        conversationId: 'rt-unknown',
        fetch: async (url, init) => {
            methods.push(JSON.parse(String(init?.body)).method);
            return fetch(url, init);
        },
    });
    try {
        const call = client.invoke({ mode: 'STREAMING', input: 'vanish' });
        let code = '';
        try {
            await call.completion();
        } catch (error) {
            code = isAgentClientError(error) ? error.code : String(error);
        }
        check(id, 'ACCEPTANCE_UNKNOWN' === code, `runtime create is not retried, code=${code}`);
        check(id, 'UNKNOWN' === call.snapshot().acceptance, `acceptance=${call.snapshot().acceptance}`);
        check(id, 1 === methods.length, `create sent once, methods=${methods.join(',')}`);
    } finally {
        client.close();
    }
}

async function scenarioRootFilter(id) {
    await streaming(id, 'root-output-filter', 'rt-filter', async ({ snapshot }) => {
        check(id, 'ROOT_ONLY_MARKER' === snapshot.finalText, `finalText=${snapshot.finalText}`);
        check(id, !(snapshot.finalText ?? '').includes('CHILD_ONLY_MARKER'), 'child output stays out of the root text');
    });
}

async function scenarioRootReplace(id) {
    await streaming(id, 'root-output-replace', 'rt-replace', async ({ snapshot }) => {
        check(id, snapshot.finalText?.includes('NEW_ROOT_TEXT') ?? false, `finalText=${snapshot.finalText}`);
        check(id, !(snapshot.finalText ?? '').includes('OLD_ROOT_TEXT'), 'replaced root artifact drops the old text');
    });
}

async function scenarioMalformed(id) {
    await streaming(id, 'malformed-graph', 'rt-bad', async ({ snapshot, trees }) => {
        check(id, 'COMPLETED' === snapshot.taskState, `task still completes, state=${snapshot.taskState}`);
        check(id, 'DEGRADED' === trees.at(-1)?.completeness, `tree completeness=${trees.at(-1)?.completeness}`);
    });
}

async function scenarioMode(id) {
    await bind('rt-unary', 'mode-unavailable');
    const client = clientFor('rt-unary');
    try {
        const snapshot = await client.invoke({ mode: 'BLOCKING', input: 'unary' }).completion();
        check(id, 'COMPLETED' === snapshot.taskState, `state=${snapshot.taskState}`);
        check(id, 'UNAVAILABLE_FOR_MODE' === snapshot.callTreeAvailability,
            `availability=${snapshot.callTreeAvailability}`);
        check(id, snapshot.finalText?.includes('Unary mode') ?? false, `finalText=${snapshot.finalText}`);
    } finally {
        client.close();
    }
}

async function runtimeUp() {
    const response = await fetch(`${runtimeUrl}/admin/health`, { signal: AbortSignal.timeout(5000) });
    if (!response.ok) {
        throw new Error(`health ${response.status}`);
    }
    const reset = await fetch(`${runtimeUrl}/admin/reset`, { method: 'POST', signal: AbortSignal.timeout(5000) });
    if (!reset.ok) { throw new Error(`reset failed: ${reset.status}`); }
}

export const catalog = [
    { id: 'single', category: '基础', title: '单次完成', summary: '终态文本、调用树，且 RUNTIME 不带 Authorization / agentId', run: scenarioSingle },
    { id: 'multi-invocation', category: '基础', title: '同一会话两次调用', summary: '同一个 client 上两个 taskId', run: scenarioMulti },
    { id: 'nested-5', category: '拓扑', title: '五层委派', summary: '调用树深度为 6', run: scenarioNested },
    { id: 'parallel-interleave', category: '拓扑', title: '并行子任务', summary: '两个子任务交错出现', run: scenarioParallel },
    { id: 'output-before-edge', category: '拓扑', title: '边之前的输出', summary: '孤儿产物在补边后仍可见', run: scenarioOutputBeforeEdge },
    { id: 'input-linear', category: '输入', title: '线性用户输入', summary: '带 resume 目标，续接后完成', run: scenarioInput },
    { id: 'input-status-incomplete', category: '输入', title: '无 interrupt 的等待', summary: '不臆造 toolCallId', run: scenarioInputIncomplete },
    { id: 'client-tool', category: '工具', title: 'local.echo', summary: '本地工具执行一次并回到终态', run: scenarioClientTool },
    { id: 'streaming-resubscribe', category: '恢复', title: '断流后重订阅', summary: '补帧完成，输出完整度为 PARTIAL', run: scenarioResubscribe },
    { id: 'blocking-gettask', category: '模式', title: 'BLOCKING 轮询', summary: '无调用树，靠 GetTask 到终态', run: scenarioBlocking },
    { id: 'async-gettask', category: '模式', title: 'ASYNC 由宿主查询', summary: '创建后保持 WORKING，直到 getInvocation', run: scenarioAsync },
    { id: 'recovery-circuit', category: '恢复', title: '订阅 503', summary: 'GetTask 对账后完成', run: scenarioCircuit },
    { id: 'runtime-create-unknown', category: '恢复', title: '创建连接被掐断', summary: 'ACCEPTANCE_UNKNOWN，且只发一次', run: scenarioCreateUnknown },
    { id: 'root-output-filter', category: '输出', title: '根输出过滤', summary: '终态文本只有根标记', run: scenarioRootFilter },
    { id: 'root-output-replace', category: '输出', title: '根产物替换', summary: '同 artifactId 且 append=false 时替换旧文本', run: scenarioRootReplace },
    { id: 'malformed-graph', category: '拓扑', title: '残缺调用图', summary: '任务完成，树完整度为 DEGRADED', run: scenarioMalformed },
    { id: 'mode-unavailable', category: '模式', title: '一元模式无树', summary: 'BLOCKING 的调用树不可用', run: scenarioMode },
];

const suite = createSuite({ mode: 'RUNTIME', endpoint: runtimeUrl, catalog, prepare: runtimeUp });
const { check } = suite;
export default suite;
