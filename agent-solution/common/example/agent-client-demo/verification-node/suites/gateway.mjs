/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

// TS agent-client × mock-gateway 端到端验收。
// 一个 client 绑定一个 conversationId。断言按 TS SDK 语义，不照搬 Java verification-app：
//   - 401 是 AUTH_FAILED / observation=INTERRUPTED，不是 Task FAILED
//   - 未知句柄抛 INVOCATION_NOT_FOUND；终态续接抛 INVALID_CONTINUATION
//   - mock-gateway 对 SubscribeToTask 返回 VALIDATION_METHOD。SDK 把它列入对账码：
//     S8 用一次 GetTask 收回已完成的任务（输出完整度保持 PARTIAL）；
//     S9 服务端仍是 WORKING，默认最多 6 次已知任务恢复后 RECOVERY_EXHAUSTED
//
import { createAgentClient, isAgentClientError } from '../../../../agent-client/agent-client-sdk-for-typescript/dist/esm/index.js';
import { createSuite } from '../harness.mjs';

const gatewayUrl = (process.env.AGENT_GATEWAY_URL ?? 'http://127.0.0.1:8080').replace(/\/+$/, '');
const agentId = 'demo-a2a-agent-a';

function clientFor(conversationId, options = {}) {
    return createAgentClient({
        endpoint: { kind: 'GATEWAY', url: gatewayUrl },
        conversationId,
        credentials: options.credentials === null ? undefined : () => 'mock-token',
        governance: options.governance,
        retry: options.retry,
        fetch: options.fetch,
    });
}

function registerTools(client, counts) {
    client.registerTool({
        toolId: 'readPage', kind: 'OBSERVATION', description: 'Read current page', required: ['pageId'],
        inputSchema: { type: 'object', properties: { pageId: { type: 'string' } }, required: ['pageId'] },
    }, (args) => {
        counts.readPage += 1;
        return { result: { title: 'Mock Page', pageId: args.pageId } };
    });
    client.registerTool({
        toolId: 'submitOrder', kind: 'ACTION', description: 'Submit an order', required: ['orderId'],
        inputSchema: { type: 'object', properties: { orderId: { type: 'string' } }, required: ['orderId'] },
    }, (args) => {
        counts.submit += 1;
        return { result: { status: 'submitted', orderId: args.orderId } };
    });
    client.registerTool({
        toolId: 'ping', kind: 'OBSERVATION', description: 'Ping',
        inputSchema: { type: 'object' },
    }, () => {
        counts.ping += 1;
        return { result: { pong: true } };
    });
}

async function scenarioTools(id) {
    const counts = { readPage: 0, submit: 0, ping: 0, approval: 0 };
    const client = clientFor('conv-stream-1', { governance: { approvalProvider: async () => {
        counts.approval += 1;
        return { approved: true };
    } } });
    try {
        registerTools(client, counts);
        const snapshot = await client.invoke({
            mode: 'STREAMING', input: 'please read the page then submit the order', agentId,
            toolExposure: { type: 'allow', toolIds: ['readPage', 'submitOrder'] },
        }).completion();
        check(id, 'COMPLETED' === snapshot.taskState, `streaming tools completed, state=${snapshot.taskState}`);
        check(id, snapshot.finalText?.includes('2 client tool'), `final text counts two rounds: ${snapshot.finalText}`);
        check(id, 1 === counts.readPage, `readPage executed once, actual=${counts.readPage}`);
        check(id, 1 === counts.submit, `submitOrder executed once, actual=${counts.submit}`);
        check(id, 1 === counts.approval, `ACTION approval once, actual=${counts.approval}`);
    } finally {
        client.close();
    }
}

async function scenarioModes(id) {
    const counts = { readPage: 0, submit: 0, ping: 0 };
    const seen = [];
    const client = clientFor('conv-mode-1', { fetch: async (url, init) => {
        seen.push(JSON.parse(String(init?.body)).method);
        return fetch(url, init);
    } });
    try {
        registerTools(client, counts);
        const blocking = await client.invoke({
            mode: 'BLOCKING', input: 'blocking hello', agentId, toolExposure: { type: 'none' },
        }).completion();
        check(id, 'COMPLETED' === blocking.taskState, `BLOCKING completed without events, state=${blocking.taskState}`);
        check(id, undefined !== blocking.finalText && '' !== blocking.finalText, 'BLOCKING snapshot carries final text');
        check(id, blocking.finalText.includes('[agent=demo-a2a-agent-a]'), 'BLOCKING output echoes agentId');
        const streaming = await client.invoke({
            mode: 'STREAMING', input: 'run ping', agentId, toolExposure: { type: 'allow', toolIds: ['ping'] },
        }).completion();
        check(id, 'COMPLETED' === streaming.taskState, `streaming ping completed, state=${streaming.taskState}`);
        check(id, 1 === counts.ping, `ping executed once, actual=${counts.ping}`);
        check(id, seen.includes('SendMessage') && seen.includes('SendStreamingMessage'),
            `methods=${seen.join(',')}`);
    } finally {
        client.close();
    }
}

async function scenarioContinue(id) {
    const client = clientFor('conv-ui-1');
    try {
        const call = client.invoke({
            mode: 'STREAMING', input: 'Please calculate 1+1 through Agent B.', agentId,
            toolExposure: { type: 'none' },
        });
        const waiting = await call.completion();
        check(id, 'user_input' === waiting.pending?.kind, `waiting for user input, pending=${waiting.pending?.kind}`);
        const next = client.continueInput({ relatedInvocationRef: call.invocationRef, input: 'ok' });
        const done = await next.completion();
        check(id, 'COMPLETED' === done.taskState, `continuation completed, state=${done.taskState}`);
        check(id, done.relatedInvocationRef === call.invocationRef, 'continuation points at the waiting invocation');
        check(id, done.finalText?.includes('user-provided input') ?? false, `final text: ${done.finalText}`);
    } finally {
        client.close();
    }
}

async function scenarioMultiTurn(id) {
    const client = clientFor('conv-plain-1');
    try {
        const first = await client.invoke({
            mode: 'STREAMING', input: 'turn one', agentId, toolExposure: { type: 'none' },
        }).completion();
        const second = await client.invoke({
            mode: 'STREAMING', input: 'turn two', agentId, toolExposure: { type: 'none' },
        }).completion();
        check(id, 'COMPLETED' === first.taskState && 'COMPLETED' === second.taskState, 'both turns completed');
        check(id, undefined !== first.taskId && first.taskId !== second.taskId,
            `distinct tasks ${first.taskId} / ${second.taskId}`);
        check(id, first.conversationId === second.conversationId, 'same conversationId, new Task each turn');
    } finally {
        client.close();
    }
}

async function scenarioNoExposure(id) {
    const counts = { readPage: 0, submit: 0, ping: 0 };
    const bodies = [];
    const client = clientFor('conv-noexp-1', { fetch: async (url, init) => {
        bodies.push(JSON.parse(String(init?.body)));
        return fetch(url, init);
    } });
    try {
        registerTools(client, counts);
        const snapshot = await client.invoke({
            mode: 'STREAMING', input: 'please read the page and submit the order', agentId,
        }).completion();
        check(id, 'COMPLETED' === snapshot.taskState, `completed without tools, state=${snapshot.taskState}`);
        check(id, 0 === counts.readPage + counts.submit + counts.ping, 'registered tools were not executed');
        check(id, undefined === bodies[0]?.params?.metadata?.clientTools, 'create request omits clientTools');
    } finally {
        client.close();
    }
}

async function scenarioAuth(id) {
    const client = clientFor('conv-noauth-1', { credentials: null });
    try {
        const call = client.invoke({ mode: 'STREAMING', input: 'should be rejected by gateway', agentId });
        let rejected = false;
        try {
            await call.completion();
        } catch (error) {
            rejected = isAgentClientError(error) && 'AUTH_FAILED' === error.code;
            check(id, rejected, `completion rejects AUTH_FAILED, actual=${isAgentClientError(error) ? error.code : error}`);
        }
        const snapshot = call.snapshot();
        check(id, 'INTERRUPTED' === snapshot.observation, `observation=${snapshot.observation}`);
        check(id, 'COMPLETED' !== snapshot.taskState && 'FAILED' !== snapshot.taskState,
            `401 is not projected as a terminal task, state=${snapshot.taskState}`);
        check(id, 'AUTH_FAILED' === snapshot.error?.code, `snapshot error=${snapshot.error?.code}`);
    } finally {
        client.close();
    }
}

async function scenarioAsync(id) {
    const bodies = [];
    const client = clientFor('conv-async-1', { fetch: async (url, init) => {
        bodies.push(JSON.parse(String(init?.body)));
        return fetch(url, init);
    } });
    try {
        const call = client.invoke({
            mode: 'ASYNC', input: 'async hello', agentId, toolExposure: { type: 'none' },
        });
        const accepted = await call.result;
        check(id, 'ACCEPTED' === accepted.acceptance, `accepted, acceptance=${accepted.acceptance}`);
        check(id, true === bodies[0]?.params?.configuration?.returnImmediately, 'create sets returnImmediately=true');
        check(id, 'COMPLETED' === accepted.taskState,
            `mock returns the terminal task in the create response, state=${accepted.taskState}`);
        const queried = await client.getInvocation(call.invocationRef);
        check(id, queried.taskId === accepted.taskId && 'COMPLETED' === queried.taskState, 'getInvocation reads the settled snapshot');
        check(id, 1 === bodies.length, `no hidden poll after a terminal ASYNC create, requests=${bodies.length}`);
    } finally {
        client.close();
    }
}

async function scenarioDropRecoverableByHost(id) {
    const methods = [];
    const client = clientFor('conv-drop-recover', { fetch: async (url, init) => {
        methods.push(JSON.parse(String(init?.body)).method);
        return fetch(url, init);
    } });
    try {
        const call = client.invoke({
            mode: 'STREAMING', input: 'stream hello', agentId, toolExposure: { type: 'none' },
        });
        const snapshot = await call.completion();
        check(id, 'COMPLETED' === snapshot.taskState,
            `VALIDATION_METHOD is reconciled by GetTask, state=${snapshot.taskState}`);
        check(id, snapshot.finalText?.includes('recovered after mid-stream drop') ?? false,
            `reconciled text=${snapshot.finalText}`);
        check(id, 'PARTIAL' === snapshot.outputCompleteness,
            `a dropped stream stays partial after reconcile, completeness=${snapshot.outputCompleteness}`);
        check(id, 'SendStreamingMessage,SubscribeToTask,GetTask' === methods.join(','),
            `methods=${methods.join(',')}`);
    } finally {
        client.close();
    }
}

async function scenarioDropStaysWorking(id) {
    const methods = [];
    const client = clientFor('conv-drop-uncertain', {
        retry: { initialDelayMs: 20, maxDelayMs: 20, maxKnownTaskRecoveryAttempts: 6 },
        fetch: async (url, init) => {
            methods.push(JSON.parse(String(init?.body)).method);
            return fetch(url, init);
        },
    });
    try {
        const call = client.invoke({
            mode: 'STREAMING', input: 'stream hello again', agentId, toolExposure: { type: 'none' },
        });
        let code = '';
        try {
            await call.completion();
        } catch (error) {
            code = isAgentClientError(error) ? error.code : String(error);
        }
        const ended = call.snapshot();
        check(id, 'RECOVERY_EXHAUSTED' === code, `staying WORKING exhausts known-task recovery, code=${code}`);
        check(id, 'ENDED' === ended.observation, `observation=${ended.observation}`);
        check(id, 'WORKING' === ended.taskState, `task stays WORKING, state=${ended.taskState}`);
        const refreshed = await client.getInvocation(call.invocationRef);
        check(id, 'WORKING' === refreshed.taskState, `host query still sees WORKING, state=${refreshed.taskState}`);
        const subscribes = methods.filter((method) => 'SubscribeToTask' === method).length;
        const queries = methods.filter((method) => 'GetTask' === method).length;
        check(id, 6 === subscribes && 7 === queries,
            `six recovery subscriptions plus the host query, methods=${methods.join(',')}`);
        call.close();
    } finally {
        client.close();
    }
}

async function scenarioNotResumable(id) {
    const client = clientFor('conv-not-resumable');
    try {
        const done = client.invoke({
            mode: 'STREAMING', input: 'plain hello', agentId, toolExposure: { type: 'none' },
        });
        await done.completion();
        let terminalCode = '';
        try {
            client.continueInput({ relatedInvocationRef: done.invocationRef, input: 'too late' });
        } catch (error) {
            terminalCode = isAgentClientError(error) ? error.code : String(error);
        }
        check(id, 'INVALID_CONTINUATION' === terminalCode, `terminal continuation code=${terminalCode}`);
        let missingCode = '';
        try {
            client.continueInput({ relatedInvocationRef: 'inv-never-existed', input: 'hello' });
        } catch (error) {
            missingCode = isAgentClientError(error) ? error.code : String(error);
        }
        check(id, 'INVOCATION_NOT_FOUND' === missingCode, `unknown ref code=${missingCode}`);
    } finally {
        client.close();
    }
}

async function scenarioAttributes(id) {
    const traceId = `trace-${Date.now()}`;
    const client = clientFor('conv-attributes');
    try {
        const snapshot = await client.invoke({
            mode: 'STREAMING', input: 'carry my trace', agentId, traceId,
            attributes: { tenant: 'kept-by-ts' }, toolExposure: { type: 'none' },
        }).completion();
        check(id, 'COMPLETED' === snapshot.taskState, `completed, state=${snapshot.taskState}`);
        check(id, snapshot.finalText?.includes(`[trace=${traceId}]`) ?? false,
            `output carries traceId: ${snapshot.finalText}`);
    } finally {
        client.close();
    }
}

async function scenarioExpiredExposure(id) {
    const counts = { readPage: 0, submit: 0, ping: 0 };
    const bodies = [];
    const client = clientFor('conv-expired-1', { fetch: async (url, init) => {
        bodies.push(JSON.parse(String(init?.body)));
        return fetch(url, init);
    } });
    try {
        registerTools(client, counts);
        const snapshot = await client.invoke({
            mode: 'STREAMING', input: 'do not call tools', agentId,
            toolExposure: { type: 'all', expiresAt: Date.now() - 1000 },
        }).completion();
        check(id, 'COMPLETED' === snapshot.taskState, `expired exposure completed, state=${snapshot.taskState}`);
        check(id, 0 === counts.readPage, 'expired exposure executed no tool');
        check(id, undefined === bodies[0]?.params?.metadata?.clientTools, 'expired exposure sends no clientTools');
    } finally {
        client.close();
    }
}

async function scenarioAgentId(id) {
    const bodies = [];
    const client = clientFor('conv-agentid', { fetch: async (url, init) => {
        bodies.push(JSON.parse(String(init?.body)));
        return fetch(url, init);
    } });
    try {
        const snapshot = await client.invoke({
            mode: 'STREAMING', input: 'route me to a specific agent', agentId, toolExposure: { type: 'none' },
        }).completion();
        check(id, snapshot.finalText?.includes(`[agent=${agentId}]`) ?? false, `output: ${snapshot.finalText}`);
        let blankCode = '';
        try {
            client.invoke({ mode: 'BLOCKING', input: 'nope', agentId: '   ' });
        } catch (error) {
            blankCode = isAgentClientError(error) ? error.code : String(error);
        }
        check(id, 'INVALID_ARGUMENT' === blankCode, `blank agentId rejected locally, code=${blankCode}`);
        check(id, 1 === bodies.length, `blank agentId sent no request, requests=${bodies.length}`);
    } finally {
        client.close();
    }
}

async function gatewayUp() {
    const response = await fetch(`${gatewayUrl}/a2a`, { method: 'POST', body: '{}', signal: AbortSignal.timeout(5000) });
    if (401 !== response.status) {
        throw new Error(`expected mock-gateway 401 without a token, got ${response.status} from ${gatewayUrl}`);
    }
}

export const catalog = [
    { id: 's1', category: 'STREAMING', title: 'S1 客户端工具', summary: 'readPage 与 submitOrder 各一次，ACTION 审批一次', run: scenarioTools },
    { id: 's2', category: '模式', title: 'S2 BLOCKING 与 STREAMING', summary: 'BLOCKING 不带工具，再以 STREAMING 调 ping', run: scenarioModes },
    { id: 's3', category: '续接', title: 'S3 用户输入', summary: '等到 user_input 后用 input 续接', run: scenarioContinue },
    { id: 's4', category: '多轮', title: 'S4 同一会话两轮', summary: '同一个 client 上两个 taskId', run: scenarioMultiTurn },
    { id: 's5', category: '暴露', title: 'S5 未暴露工具', summary: '工具已注册但不暴露，请求里没有 clientTools', run: scenarioNoExposure },
    { id: 's6', category: '鉴权', title: 'S6 缺少凭证', summary: '401 为 AUTH_FAILED，任务态不是 FAILED', run: scenarioAuth },
    { id: 's7', category: 'ASYNC', title: 'S7 立即返回', summary: '创建响应已是终态，不再隐藏轮询', run: scenarioAsync },
    { id: 's8', category: '恢复', title: 'S8 断流后已完成', summary: 'Subscribe 被拒后 GetTask 对上 COMPLETED', run: scenarioDropRecoverableByHost },
    { id: 's9', category: '恢复', title: 'S9 断流后仍在跑', summary: '六次已知任务恢复后 RECOVERY_EXHAUSTED', run: scenarioDropStaysWorking },
    { id: 's10', category: '续接', title: 'S10 不可续接', summary: '终态续接与未知句柄分别报错', run: scenarioNotResumable },
    { id: 's11', category: '透传', title: 'S11 traceId', summary: '输出回显 traceId', run: scenarioAttributes },
    { id: 's12', category: '暴露', title: 'S12 过期暴露', summary: 'expiresAt 已过期时不带 clientTools', run: scenarioExpiredExposure },
    { id: 's13', category: '路由', title: 'S13 agentId', summary: '输出回显 agentId，空白值在本地拒绝', run: scenarioAgentId },
];

const suite = createSuite({ mode: 'GATEWAY', endpoint: gatewayUrl, catalog, prepare: gatewayUp });
const { check } = suite;
export default suite;
