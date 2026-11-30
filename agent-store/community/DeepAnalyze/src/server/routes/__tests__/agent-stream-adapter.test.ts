// Copyright 2025-2026 钟河东 <zhonghedong@qq.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { Hono } from "hono";
import { mkdtempSync, readFileSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { proxyRemoteStream, remoteAskUserEventData } from "../agent-stream-adapter.js";
import { clearAgentEngineTaskIds, setAgentEngineTaskId } from '../../../services/agent/engine/agent-task-id-mapper.js';
import { DEEPANALYZE_CONFIG } from '../../../core/config.js';
import { getSessionOutputDir } from '../../../services/session/session-paths.js';
import type { ReplayFrame } from '../replay-metadata.js';

const proxyStreamMock = vi.hoisted(() => vi.fn());
const reposMock = vi.hoisted(() => ({
  agentTask: { get: vi.fn(), updateStatus: vi.fn() },
  message: { list: vi.fn(), updateContent: vi.fn() },
}));
vi.mock('../../../store/repos/index.js', () => ({ getRepos: async () => ({ ...reposMock, forTenant: () => reposMock }) }));
vi.mock('../../../services/agent/engine/agent-task-id-mapper.js', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../../../services/agent/engine/agent-task-id-mapper.js')>();
  return { ...actual, resolveAgentEngineTaskMapping: async (taskId: string) => {
    const engineTaskId = actual.getAgentEngineTaskId(taskId);
    return engineTaskId ? { engineTaskId, sessionId: actual.getAgentEngineTaskSessionId(taskId) } : undefined;
  } };
});

vi.mock("../../../services/agent/engine/agent-engine-client.js", async (importOriginal) => ({
  ...await importOriginal<typeof import("../../../services/agent/engine/agent-engine-client.js")>(),
  AgentEngineClient: class {
    proxyStream = proxyStreamMock;
  },
}));

function createStreamApp() {
  const app = new Hono();
  app.get("/stream/:taskId", (c) =>
    proxyRemoteStream(
      c,
      c.req.param("taskId"),
      c.req.header("Last-Event-ID"),
      c.req.query("sessionId"),
      c.req.query("tenantId"),
    ),
  );
  return app;
}

function emittedEventData(body: string, eventName: string): any[] {
  return body.split(/\r?\n\r?\n/).flatMap(frame => {
    const event = /^event: ([^\r\n]+)$/m.exec(frame)?.[1];
    const data = /^data: (.*)$/m.exec(frame)?.[1];
    return event === eventName && data ? [JSON.parse(data)] : [];
  });
}

describe("Agent stream adapter error contract", () => {
  let testRoot: string;

  beforeEach(() => {
    vi.clearAllMocks();
    clearAgentEngineTaskIds();
    testRoot = mkdtempSync(join(tmpdir(), 'da-agent-stream-adapter-'));
    vi.spyOn(DEEPANALYZE_CONFIG, 'dataDir', 'get').mockReturnValue(testRoot);
  });

  afterEach(() => {
    vi.restoreAllMocks();
    rmSync(testRoot, { recursive: true, force: true });
  });

  it('returns validation 404 when the TS task has no Java mapping', async () => {
    const response = await createStreamApp().request('/stream/task-ts');

    expect(response.status).toBe(404);
    await expect(response.json()).resolves.toEqual({
      error: 'Task not found or engine task mapping expired',
      code: 'ENGINE_VALIDATION',
    });
  });

  it("preserves ask_user metadata while mapping the task ID", () => {
    const options = [
      { label: "Allow", description: "Allow write access" },
      "Deny",
    ];
    const questions = [
      { title: "Permission", question: "Allow write access?", options },
    ];

    expect(remoteAskUserEventData("task-ts", {
      type: "ask_user",
      taskId: "task-java",
      question: "Allow write access?",
      options,
      toolCallId: "call-1",
      kind: "permission",
      toolName: "write_file",
      questions,
      commandSummary: "rm -rf /tmp/x",
      matchedRules: ["tools.write_file"],
      fileGuardHits: ["/etc/passwd"],
      riskHint: "high",
      decision: "ask",
      actions: ["allow", "reject", "cancel"],
    })).toEqual({
      taskId: "task-ts",
      question: "Allow write access?",
      options,
      toolCallId: "call-1",
      kind: "permission",
      toolName: "write_file",
      questions,
      commandSummary: "rm -rf /tmp/x",
      matchedRules: ["tools.write_file"],
      fileGuardHits: ["/etc/passwd"],
      riskHint: "high",
      decision: "ask",
      actions: ["allow", "reject", "cancel"],
    });
  });

  it('proxies with the mapped Java task ID and resume context', async () => {
    setAgentEngineTaskId('task-ts', 'task-java', 'session-1');
    proxyStreamMock.mockResolvedValue(
      new Response('event: content_delta\ndata: {}\n\n', {
        status: 200,
        headers: { 'Content-Type': 'text/event-stream' },
      }),
    );

    const response = await createStreamApp().request(
      '/stream/task-ts?sessionId=session-1&tenantId=tenant-1',
      { headers: { 'Last-Event-ID': 'event-42' } },
    );

    expect(response.status).toBe(200);
    expect(proxyStreamMock).toHaveBeenCalledWith(
      'task-java',
      'event-42',
      'session-1',
      'tenant-1',
      expect.any(AbortSignal),
    );
  });

  it('rewrites replay payload identity while preserving the Java resume cursor', async () => {
    setAgentEngineTaskId('task-ts', 'task-java', 'session-1');
    proxyStreamMock.mockResolvedValue(new Response('id: java-event-3\r\nevent: content_delta\r\ndata: {"taskId":"task-java","delta":"hello"}\r\n\r\n'));
    const response = await createStreamApp().request('/stream/task-ts');
    const body = await response.text();
    expect(body).toContain('id: java-event-3');
    expect(body).toContain('"taskId":"task-ts"');
    expect(body).not.toContain('"taskId":"task-java"');
  });

  it('persists the resumed terminal answer so a browser refresh retains it', async () => {
    setAgentEngineTaskId('task-ts', 'task-java', 'session-1');
    reposMock.agentTask.get.mockResolvedValue({ id: 'task-ts', sessionId: 'session-1' });
    reposMock.message.list.mockResolvedValue([{ id: 'assistant-1', role: 'assistant', metadata: JSON.stringify({ taskId: 'task-ts', events: [] }) }]);
    proxyStreamMock.mockResolvedValue(new Response('event: done\ndata: {"taskId":"task-java","status":"completed","output":"resumed answer"}\n\n'));
    const response = await createStreamApp().request('/stream/task-ts');
    await response.text();
    expect(reposMock.agentTask.updateStatus).toHaveBeenCalledWith('task-ts', 'completed', 'resumed answer', undefined);
    expect(reposMock.message.updateContent).toHaveBeenCalledWith('assistant-1', 'resumed answer', expect.objectContaining({ taskId: 'task-ts', draft: false, events: [] }));
  });

  it('keeps a persisted cancellation authoritative in browser and replay terminal frames', async () => {
    setAgentEngineTaskId('task-ts', 'task-java', 'session-1');
    reposMock.agentTask.get
      .mockResolvedValueOnce({ id: 'task-ts', sessionId: 'session-1', status: 'running' })
      .mockResolvedValueOnce({ id: 'task-ts', sessionId: 'session-1', status: 'cancelled', output: 'cancelled by user' });
    reposMock.message.list.mockResolvedValue([{
      id: 'assistant-1',
      role: 'assistant',
      content: 'partial answer',
      metadata: { taskId: 'task-ts' },
    }]);
    proxyStreamMock.mockResolvedValue(new Response(
      'event: done\ndata: {"taskId":"task-java","status":"completed","output":"late remote completion"}\n\n',
    ));

    const response = await createStreamApp().request('/stream/task-ts');
    const body = await response.text();

    expect(reposMock.agentTask.updateStatus).toHaveBeenCalledWith(
      'task-ts', 'completed', 'late remote completion', undefined,
    );
    expect(emittedEventData(body, 'done')).toEqual([
      expect.objectContaining({ taskId: 'task-ts', status: 'cancelled', output: 'cancelled by user' }),
    ]);
    const persisted = reposMock.message.updateContent.mock.calls.at(-1)![2];
    expect(reposMock.message.updateContent).toHaveBeenCalledWith(
      'assistant-1',
      'cancelled by user',
      expect.objectContaining({ taskId: 'task-ts' }),
    );
    expect(persisted.remoteReplayFrames.at(-1)).toEqual(expect.objectContaining({
      event: 'done',
      data: expect.objectContaining({ status: 'cancelled', output: 'cancelled by user' }),
    }));
  });

  it('persists resumed tools, push cards and timeline so terminal DB reload retains them', async () => {
    setAgentEngineTaskId('task-ts', 'task-java', 'session-1');
    reposMock.agentTask.get.mockResolvedValue({ id: 'task-ts', sessionId: 'session-1' });
    reposMock.message.list.mockResolvedValue([{ id: 'assistant-1', role: 'assistant', metadata: JSON.stringify({ taskId: 'task-ts', toolCalls: [{ id: 'original-call', toolName: 'ask_user', status: 'completed' }] }) }]);
    const events = [
      ['tool_call', { taskId: 'task-java', toolCallId: 'continued-call', toolName: 'search', input: { query: 'synthetic' } }],
      ['tool_result', { taskId: 'task-java', toolCallId: 'continued-call', toolName: 'search', result: 'found result' }],
      ['push_content', { type: 'markdown', title: 'Synthetic card', data: 'retained report' }],
      ['done', { taskId: 'task-java', status: 'completed', output: 'resumed answer' }],
    ];
    proxyStreamMock.mockResolvedValue(new Response(events.map(([event, data], index) => `id: cursor-${index}\nevent: ${event}\ndata: ${JSON.stringify(data)}\n\n`).join('')));
    const response = await createStreamApp().request('/stream/task-ts', { headers: { 'Last-Event-ID': 'cursor-before-answer' } });
    await response.text();
    const persisted = reposMock.message.updateContent.mock.calls.at(-1)![2];
    expect(persisted.toolCalls).toEqual(expect.arrayContaining([
      expect.objectContaining({ id: 'original-call' }),
      expect.objectContaining({ id: 'continued-call', status: 'completed', outputSummary: 'found result' }),
    ]));
    expect(persisted.pushedContents).toEqual([expect.objectContaining({ title: 'Synthetic card', data: 'retained report' })]);
    expect(persisted.events).toEqual(expect.arrayContaining([expect.objectContaining({ type: 'tool_call', meta: expect.objectContaining({ toolCallId: 'continued-call' }) }), expect.objectContaining({ type: 'tool_result', text: 'found result' }), expect.objectContaining({ type: 'pushed', text: 'retained report' })]));
  });

  it('materializes remote push metadata into the TS session before persisting its download card', async () => {
    setAgentEngineTaskId('task-ts', 'task-java', 'session-1');
    reposMock.agentTask.get.mockResolvedValue({ id: 'task-ts', sessionId: 'session-1' });
    reposMock.message.list.mockResolvedValue([{ id: 'assistant-1', role: 'assistant', metadata: JSON.stringify({ taskId: 'task-ts' }) }]);
    const events = [
      ['push_content', {
        taskId: 'task-java',
        type: 'push_content',
        push: {
          pushType: 'file',
          itemId: 'item-file-1',
          title: '案件主犯资料报告',
          content: '# 报告',
          metadata: {
            fileName: '案件主犯资料报告.md',
            fileSize: 10832,
            mimeType: 'text/markdown',
            downloadUrl: '/api/sessions/0db6f03e/output/%E6%8A%A5%E5%91%8A.md',
          },
        },
      }],
      ['done', { taskId: 'task-java', status: 'completed', output: 'report pushed' }],
    ];
    proxyStreamMock.mockResolvedValue(new Response(events.map(([event, data], index) => `id: cursor-${index}\nevent: ${event}\ndata: ${JSON.stringify(data)}\n\n`).join('')));
    const response = await createStreamApp().request('/stream/task-ts');
    const body = await response.text();
    // Object.assign merges the card over the payload, so the forwarded
    // push_content frame carries card fields (type "file", downloadUrl ...).
    const pushLine = body.split('\n').filter(line => line.startsWith('data: ')).map(line => JSON.parse(line.slice(6))).find(data => data.downloadUrl);
    const downloadUrl = `/api/sessions/session-1/output/${encodeURIComponent('案件主犯资料报告.md')}`;
    expect(pushLine).toMatchObject({
      title: '案件主犯资料报告',
      downloadUrl,
      fileName: '案件主犯资料报告.md',
      fileSize: 8,
    });
    expect(readFileSync(join(getSessionOutputDir(testRoot, 'session-1'), '案件主犯资料报告.md'), 'utf8')).toBe('# 报告');
    const persisted = reposMock.message.updateContent.mock.calls.at(-1)![2];
    expect(persisted.pushedContents).toEqual([expect.objectContaining({
      title: '案件主犯资料报告',
      downloadUrl,
    })]);
  });

  it.each([['object', false], ['string', true]])('keeps the materialized TS URL when an %s tool_result is rebuilt during replay persistence', async (_kind, stringifyResult) => {
    setAgentEngineTaskId('task-ts', 'task-java', 'session-1');
    reposMock.agentTask.get.mockResolvedValue({ id: 'task-ts', sessionId: 'session-1' });
    reposMock.message.list.mockResolvedValue([{ id: 'assistant-1', role: 'assistant', metadata: JSON.stringify({ taskId: 'task-ts' }) }]);
    const data = '# replay 报告';
    const result = {
      pushed: true,
      type: 'markdown',
      title: 'Replay report',
      data,
      dataLength: data.length,
      fileName: 'replay-报告.md',
      fileSize: 999,
      mimeType: 'text/markdown',
      downloadUrl: '/api/sessions/java-session/output/replay.md',
    };
    const events = [
      ['tool_result', { taskId: 'task-java', toolCallId: 'push-call', toolName: 'push_content', result: stringifyResult ? JSON.stringify(result) : result }],
      ['done', { taskId: 'task-java', status: 'completed', output: 'report pushed' }],
    ];
    proxyStreamMock.mockResolvedValue(new Response(events.map(([event, frame], index) => `id: replay-${index}\nevent: ${event}\ndata: ${JSON.stringify(frame)}\n\n`).join('')));

    const response = await createStreamApp().request('/stream/task-ts');
    await response.text();

    const downloadUrl = `/api/sessions/session-1/output/${encodeURIComponent('replay-报告.md')}`;
    const persisted = reposMock.message.updateContent.mock.calls.at(-1)![2];
    expect(persisted.pushedContents).toEqual([expect.objectContaining({
      title: 'Replay report',
      data,
      fileSize: Buffer.byteLength(data),
      downloadUrl,
    })]);
    const replayResult = typeof persisted.remoteReplayFrames[0].data.result === 'string'
      ? JSON.parse(persisted.remoteReplayFrames[0].data.result)
      : persisted.remoteReplayFrames[0].data.result;
    expect(replayResult).toMatchObject({ downloadUrl, fileSize: Buffer.byteLength(data) });
    expect(JSON.stringify(persisted)).not.toContain('/api/sessions/java-session/output/replay.md');
  });

  it.each(['tool-first', 'native-first'])('pairs identical tool and native cards one-to-one in %s order', async order => {
    setAgentEngineTaskId('task-ts', 'task-java', 'session-1');
    reposMock.agentTask.get.mockResolvedValue({ id: 'task-ts', sessionId: 'session-1' });
    reposMock.message.list.mockResolvedValue([{ id: 'assistant-1', role: 'assistant', metadata: JSON.stringify({ taskId: 'task-ts' }) }]);
    const data = '# identical report';
    const frames: Array<[string, Record<string, unknown>]> = [0, 1].flatMap(index => {
      const tool: [string, Record<string, unknown>] = ['tool_result', {
        taskId: 'task-java', toolCallId: `push-${index}`, toolName: 'push_content',
        result: { pushed: true, type: 'markdown', title: 'Repeated report', data, fileName: 'repeated.md', mimeType: 'text/markdown', downloadUrl: '/java/repeated.md' },
      }];
      const native: [string, Record<string, unknown>] = ['push_content', {
        taskId: 'task-java', type: 'push_content',
        push: { pushType: 'markdown', itemId: `item-${index}`, title: 'Repeated report', content: data, metadata: { fileName: 'repeated.md', mimeType: 'text/markdown', downloadUrl: '/java/repeated.md' } },
      }];
      return order === 'tool-first' ? [tool, native] : [native, tool];
    });
    frames.push(['done', { taskId: 'task-java', status: 'completed', output: 'done' }]);
    proxyStreamMock.mockResolvedValue(new Response(frames.map(([event, frame], index) => `id: paired-${index}\nevent: ${event}\ndata: ${JSON.stringify(frame)}\n\n`).join('')));

    const response = await createStreamApp().request('/stream/task-ts');
    const body = await response.text();

    expect(emittedEventData(body, 'push_content')).toHaveLength(2);
    const persisted = reposMock.message.updateContent.mock.calls.at(-1)![2];
    expect(persisted.pushedContents).toHaveLength(2);
    expect(persisted.events.filter((event: any) => event.type === 'pushed')).toHaveLength(2);
    expect(persisted.remoteReplayFrames.filter((frame: ReplayFrame) => ['tool_result', 'push_content'].includes(frame.event))).toHaveLength(4);
  });

  it('does not pair independent identical cards across an intervening event', async () => {
    setAgentEngineTaskId('task-ts', 'task-java', 'session-1');
    reposMock.agentTask.get.mockResolvedValue({ id: 'task-ts', sessionId: 'session-1' });
    reposMock.message.list.mockResolvedValue([{ id: 'assistant-1', role: 'assistant', metadata: JSON.stringify({ taskId: 'task-ts' }) }]);
    const data = '# independent reports';
    const frames: Array<[string, Record<string, unknown>]> = [
      ['push_content', { taskId: 'task-java', type: 'markdown', title: 'Independent', data }],
      ['content_delta', { taskId: 'task-java', delta: 'between two pushes' }],
      ['tool_result', { taskId: 'task-java', toolCallId: 'independent-push', toolName: 'push_content', result: { pushed: true, type: 'markdown', title: 'Independent', data } }],
      ['done', { taskId: 'task-java', status: 'completed', output: 'done' }],
    ];
    proxyStreamMock.mockResolvedValue(new Response(frames.map(([event, frame], index) => `id: independent-${index}\nevent: ${event}\ndata: ${JSON.stringify(frame)}\n\n`).join('')));

    const response = await createStreamApp().request('/stream/task-ts');
    const body = await response.text();

    expect(emittedEventData(body, 'push_content')).toHaveLength(2);
    const persisted = reposMock.message.updateContent.mock.calls.at(-1)![2];
    expect(persisted.pushedContents).toHaveLength(2);
    expect(persisted.events.filter((event: any) => event.type === 'pushed')).toHaveLength(2);
  });

  it.each(['tool_result', 'push_content'])('retains two independent identical %s-only cards', async channel => {
    setAgentEngineTaskId('task-ts', 'task-java', 'session-1');
    reposMock.agentTask.get.mockResolvedValue({ id: 'task-ts', sessionId: 'session-1' });
    reposMock.message.list.mockResolvedValue([{ id: 'assistant-1', role: 'assistant', metadata: JSON.stringify({ taskId: 'task-ts' }) }]);
    const data = '# single-channel report';
    const frames: Array<[string, Record<string, unknown>]> = [0, 1].map(index => channel === 'tool_result'
      ? ['tool_result', { taskId: 'task-java', toolCallId: `single-${index}`, toolName: 'push_content', result: { pushed: true, type: 'markdown', title: 'Single channel', data } }]
      : ['push_content', { taskId: 'task-java', type: 'push_content', push: { pushType: 'markdown', itemId: `single-${index}`, title: 'Single channel', content: data, metadata: {} } }]);
    frames.push(['done', { taskId: 'task-java', status: 'completed', output: 'done' }]);
    proxyStreamMock.mockResolvedValue(new Response(frames.map(([event, frame], index) => `id: single-${index}\nevent: ${event}\ndata: ${JSON.stringify(frame)}\n\n`).join('')));

    const response = await createStreamApp().request('/stream/task-ts');
    const body = await response.text();

    expect(emittedEventData(body, 'push_content')).toHaveLength(2);
    const persisted = reposMock.message.updateContent.mock.calls.at(-1)![2];
    expect(persisted.pushedContents).toHaveLength(2);
    expect(persisted.events.filter((event: any) => event.type === 'pushed')).toHaveLength(2);
  });

  it('assigns distinct stable replay and fallback IDs to identical tool frames without SSE IDs', async () => {
    setAgentEngineTaskId('task-ts', 'task-java', 'session-1');
    reposMock.agentTask.get.mockResolvedValue({ id: 'task-ts', sessionId: 'session-1' });
    reposMock.message.list.mockResolvedValue([{ id: 'assistant-1', role: 'assistant', metadata: JSON.stringify({ taskId: 'task-ts' }) }]);
    const toolCall = { taskId: 'task-java', toolName: 'write_file', input: { path: 'same.txt', content: 'same' } };
    const frames = [
      ['tool_call', toolCall],
      ['tool_call', toolCall],
      ['done', { taskId: 'task-java', status: 'completed', output: 'done' }],
    ];
    proxyStreamMock.mockResolvedValue(new Response(frames.map(([event, frame]) => `event: ${event}\ndata: ${JSON.stringify(frame)}\n\n`).join('')));

    const response = await createStreamApp().request('/stream/task-ts');
    const body = await response.text();

    const emittedCalls = emittedEventData(body, 'tool_call');
    expect(emittedCalls).toHaveLength(2);
    expect(new Set(emittedCalls.map(call => call.id)).size).toBe(2);
    const persisted = reposMock.message.updateContent.mock.calls.at(-1)![2];
    const replayedCalls = persisted.remoteReplayFrames.filter((frame: ReplayFrame) => frame.event === 'tool_call');
    expect(replayedCalls).toHaveLength(2);
    expect(new Set(replayedCalls.map((frame: ReplayFrame) => frame.id)).size).toBe(2);
    for (const frame of replayedCalls) {
      expect(frame.data.id).toBe(`replay-tool-${frame.id}`);
    }
  });

  it("emits taskId, error, and code when Java returns no stream body", async () => {
    setAgentEngineTaskId("task-1", "task-java-1");
    proxyStreamMock.mockResolvedValue({
      ok: true,
      status: 200,
      body: null,
    } as Response);

    const response = await createStreamApp().request("/stream/task-1");
    const text = await response.text();
    const dataLine = text
      .split("\n")
      .find((line) => line.startsWith("data: "));

    expect(dataLine).toBeDefined();
    expect(JSON.parse(dataLine!.slice("data: ".length))).toEqual({
      taskId: "task-1",
      error: "No response body from Java service",
      code: "ENGINE_INTERNAL",
    });
  });

  it.each(['awaiting_answer', 'failed'])('preserves nested agent_result %s status and mapped identity', async status => {
    setAgentEngineTaskId('task-ts', 'task-java', 'session-1');
    reposMock.agentTask.get.mockResolvedValue({id:'task-ts',sessionId:'session-1'});
    reposMock.message.list.mockResolvedValue([{id:'assistant-1',role:'assistant',content:'',metadata:{taskId:'task-ts'}}]);
    proxyStreamMock.mockResolvedValue(new Response(`id: java-terminal\nevent: agent_result\ndata: ${JSON.stringify({result:{taskId:'task-java',status,output:'synthetic pause or failure',usage:{inputTokens:2,outputTokens:3}}})}\n\n`));
    const response=await createStreamApp().request('/stream/task-ts');const body=await response.text();
    expect(body).toContain('id: java-terminal');expect(body).toContain('"taskId":"task-ts"');expect(body).not.toContain('"taskId":"task-java"');
    expect(body).toContain(`"status":"${status}"`);
    expect(reposMock.agentTask.updateStatus).toHaveBeenCalledWith('task-ts',status,'synthetic pause or failure',undefined);
    expect(reposMock.message.updateContent.mock.calls.at(-1)![2].usage).toEqual({inputTokens:2,outputTokens:3});
  });

  it('merges complete output and usage into status-only done and applies final tool failures', async () => {
    setAgentEngineTaskId('task-ts','task-java','session-1');
    reposMock.agentTask.get.mockResolvedValue({id:'task-ts',sessionId:'session-1'});
    reposMock.message.list.mockResolvedValue([{id:'assistant-1',role:'assistant',content:'',metadata:{taskId:'task-ts'}}]);
    const frames=[['tool_call',{id:'call',taskId:'task-java',toolName:'plugin',input:{}}],['tool_result',{id:'call',taskId:'task-java',toolName:'plugin',output:'Tool execution error: validate data with schema failed'}],['complete',{taskId:'task-java',output:'final synthetic output',usage:{inputTokens:4,outputTokens:5},toolCalls:[{id:'call',toolName:'plugin',input:{},status:'failed',output:'Tool execution error: validate data with schema failed'}]}],['done',{taskId:'task-java',status:'completed'}]];
    proxyStreamMock.mockResolvedValue(new Response(frames.map(([event,data],i)=>`id: java-${i}\nevent: ${event}\ndata: ${JSON.stringify(data)}\n\n`).join('')));
    const response=await createStreamApp().request('/stream/task-ts');const body=await response.text();
    const done=JSON.parse(body.split('\n').filter(line=>line.startsWith('data: ')).at(-1)!.slice(6));
    expect(done).toMatchObject({taskId:'task-ts',status:'completed',output:'final synthetic output',usage:{inputTokens:4,outputTokens:5}});
    expect(body).toContain('id: java-3');
    const saved=reposMock.message.updateContent.mock.calls.at(-1)![2];
    expect(saved.toolCalls[0].status).toBe('error');expect(saved.events.find((event:any)=>event.type==='tool_call').status).toBe('error');
    expect(reposMock.agentTask.updateStatus).toHaveBeenCalledWith('task-ts','completed','final synthetic output',undefined);
  });

  it("preserves Java error codes from non-2xx stream responses", async () => {
    setAgentEngineTaskId("task-1", "task-java-1");
    proxyStreamMock.mockResolvedValue(
      new Response(
        JSON.stringify({ error: "provider 502", code: "ENGINE_MODEL_ERROR" }),
        { status: 500 },
      ),
    );

    const response = await createStreamApp().request("/stream/task-1");
    const body = await response.json();

    expect(response.status).toBe(500);
    expect(body).toEqual({
      error: "provider 502",
      code: "ENGINE_MODEL_ERROR",
    });
  });
});
