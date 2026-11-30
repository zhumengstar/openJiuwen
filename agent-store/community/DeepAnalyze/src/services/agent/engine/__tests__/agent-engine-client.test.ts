// Copyright 2025-2026 钟河东 <zhonghedong@qq.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — Java API v1.0：验证当前端点与后续 Java 计划接口的调用契约

import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { AgentEngineClient } from '../agent-engine-client.js';
import { AgentEngineError } from '../agent-engine-errors.js';
import type { AgentEvent, AgentResult } from '../../types.js';

function jsonResponse(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'content-type': 'application/json' },
  });
}

function sseResponse(frames: Array<{ event: string; data: unknown }>): Response {
  const body = frames
    .map((frame) => {
      return 'event: ' + frame.event + '\ndata: ' + JSON.stringify(frame.data) + '\n\n';
    })
    .join('');
  return new Response(body, {
    status: 200,
    headers: { 'content-type': 'text/event-stream' },
  });
}

async function collectStream(
  stream: AsyncGenerator<AgentEvent, AgentResult>,
): Promise<{ events: AgentEvent[]; result: AgentResult }> {
  const events: AgentEvent[] = [];
  while (true) {
    const next = await stream.next();
    if (next.done === true) {
      return { events, result: next.value };
    }
    events.push(next.value);
  }
}

const setting = vi.hoisted(() => vi.fn());
vi.mock('../../../../store/repos/index.js', () => ({ getRepos: async () => ({ settings: { get: setting } }) }));

describe('AgentEngineClient', () => {
  const originalFetch = globalThis.fetch;
  const originalStreamStallMs = process.env.AGENT_ENGINE_STREAM_STALL_MS;
  let fetchMock: ReturnType<typeof vi.fn>;
  let client: AgentEngineClient;

  beforeEach(() => {
    setting.mockReset().mockResolvedValue(null);
    fetchMock = vi.fn();
    globalThis.fetch = fetchMock as unknown as typeof fetch;
    client = new AgentEngineClient('http://localhost:8192', 30000, 'secret');
  });

  afterEach(() => {
    vi.useRealTimers();
    if (originalStreamStallMs === undefined) { delete process.env.AGENT_ENGINE_STREAM_STALL_MS; }
    else { process.env.AGENT_ENGINE_STREAM_STALL_MS = originalStreamStallMs; }
    globalThis.fetch = originalFetch;
    vi.restoreAllMocks();
  });

  it('sends only Java v1.0 fields to the synchronous run endpoint', async () => {
    fetchMock.mockResolvedValue(jsonResponse({
      taskId: 'java-1',
      status: 'completed',
      output: 'ok',
    }));

    const result = await client.runSingle({
      taskId: 'ts-1',
      input: 'hello',
      sessionId: 'session-1',
      tenantId: 'tenant-1',
      mediaIds: ['media-1'],
      agentType: 'general',
      maxTurns: 5,
      scopeKbIds: ['kb-1'],
    });

    expect(result.taskId).toBe('java-1');
    expect(fetchMock.mock.calls[0][0]).toBe('http://localhost:8192/api/agents/run');
    expect(JSON.parse(fetchMock.mock.calls[0][1].body)).toEqual({
      sessionId: 'session-1',
      input: 'hello',
      mediaIds: ['media-1'],
      agentType: 'general',
      maxTurns: 5,
      scope: { kbIds: ['kb-1'] },
      runtimeConfig: expect.objectContaining({version: 1, tenantId: 'tenant-1', sessionId: 'session-1', mcpServers: [], hooks: []}),
    });
    expect(JSON.parse(fetchMock.mock.calls[0][1].body).toolsOverride).toBeUndefined();
    expect(fetchMock.mock.calls[0][1].headers['X-Engine-Secret']).toBe('secret');
    expect(fetchMock.mock.calls[0][1].headers['X-Da-Session-Id']).toBe('session-1');
    expect(fetchMock.mock.calls[0][1].headers['X-Da-Tenant-Id']).toBe('tenant-1');
  });

  it('sends saved context settings to both run endpoints', async () => {
    setting.mockImplementation(async key => key === 'agent_settings' ? JSON.stringify({
      contextWindow: 80000,
      compactionBuffer: 5000,
      reservedOutputTokens: 10000,
    }) : null);
    fetchMock.mockResolvedValueOnce(jsonResponse({ taskId: 'java-sync', status: 'completed', output: 'ok' }));
    fetchMock.mockResolvedValueOnce(sseResponse([
      { event: 'done', data: { taskId: 'java-stream', status: 'completed', output: 'ok' } },
    ]));

    await client.runSingle({ input: 'hello' });
    await collectStream(client.runStream({ input: 'hello' }));

    for (const [, init] of fetchMock.mock.calls) {
      expect(JSON.parse(init.body).runtimeConfig.agentSettings).toMatchObject({
        contextWindow: 80000,
        compactionBuffer: 5000,
        reservedOutputTokens: 10000,
      });
    }
  });

  it('normalizes running tasks with a Java resumeState as awaiting_answer', async () => {
    fetchMock.mockResolvedValueOnce(jsonResponse({
      taskId: 'java-run',
      status: 'running',
      resumeState: 'awaiting_answer',
      output: '',
    }));
    fetchMock.mockResolvedValueOnce(jsonResponse({
      id: 'java-status',
      agentType: 'general',
      status: 'running',
      resumeState: 'awaiting_answer',
      input: 'hello',
      output: null,
      error: null,
      parentId: null,
      sessionId: 'session-1',
      createdAt: '2026-01-01T00:00:00.000Z',
      completedAt: null,
      progress: [],
    }));
    fetchMock.mockResolvedValueOnce(jsonResponse([{
      id: 'java-listed',
      agentType: 'general',
      status: 'running',
      resume_state: 'awaiting_answer',
      input: 'hello',
      output: null,
      error: null,
      parentId: null,
      sessionId: 'session-1',
      createdAt: '2026-01-01T00:00:00.000Z',
      completedAt: null,
      progress: [],
    }]));
    fetchMock.mockResolvedValueOnce(jsonResponse({
      taskId: 'java-terminal',
      status: 'completed',
      resumeState: 'awaiting_answer',
      output: 'done',
    }));

    expect(await client.runSingle({ input: 'hello' })).toMatchObject({
      taskId: 'java-run',
      status: 'awaiting_answer',
    });
    expect(await client.getTaskStatus('java-status')).toMatchObject({
      id: 'java-status',
      status: 'awaiting_answer',
    });
    expect(await client.listSessionTasks('session-1')).toMatchObject([
      { id: 'java-listed', status: 'awaiting_answer' },
    ]);
    expect(await client.runSingle({ input: 'hello' })).toMatchObject({
      taskId: 'java-terminal',
      status: 'completed',
    });
  });

  it('preserves task 404 only when recovery explicitly requests it', async () => {
    fetchMock.mockResolvedValueOnce(jsonResponse({ error: 'Task not found' }, 404));
    await expect(client.getTaskStatus('java-missing')).resolves.toBeNull();

    fetchMock.mockResolvedValueOnce(jsonResponse({ error: 'Task not found' }, 404));
    const lookup = client.getTaskStatus('java-missing', 'session-1', 'tenant-1', { onNotFound: 'throw' });
    await expect(lookup).rejects.toMatchObject({
      name: 'AgentEngineError',
      responseStatus: 404,
      httpStatus: 404,
    });
    await lookup.catch((error: unknown) => {
      expect(error).toBeInstanceOf(AgentEngineError);
    });
  });

  it('requires a ready response body rather than just HTTP 200', async () => {
    fetchMock.mockResolvedValueOnce(jsonResponse({ status: 'not_ready' }));
    expect(await client.health()).toBe(false);
    fetchMock.mockResolvedValueOnce(jsonResponse({ status: 'ready', requiredFailures: ['toolServices.knowledge-service'] }));
    expect(await client.health()).toBe(false);
    fetchMock.mockResolvedValueOnce(jsonResponse({ status: 'ready', requiredFailures: [] }));
    expect(await client.health()).toBe(true);
  });

  it('normalizes Java awaiting answers, tool calls, and snake_case usage', async () => {
    fetchMock.mockResolvedValue(jsonResponse({
      taskId: 'java-await',
      status: 'awaiting_answer',
      output: '',
      question: 'Which source should I search?',
      options: ['Knowledge base', 'Web'],
      turnsUsed: 1,
      usage: { input_tokens: 11, output_tokens: 7 },
      toolCalls: [{
        id: 'tc-1',
        toolName: 'kb_search',
        input: { query: 'reaction force' },
        output: 'matched document',
        status: 'completed',
      }],
    }));

    const result = await client.runSingle({ input: 'hello' });

    expect(result).toMatchObject({
      taskId: 'java-await',
      status: 'awaiting_answer',
      output: '',
      question: 'Which source should I search?',
      options: ['Knowledge base', 'Web'],
      turnsUsed: 1,
      usage: { inputTokens: 11, outputTokens: 7 },
      toolCalls: [{
        id: 'tc-1',
        toolName: 'kb_search',
      }],
    });
  });

  it('reads the ask_user payload from a Java replay stream', async () => {
    fetchMock.mockResolvedValue(sseResponse([
      { event: 'start', data: { type: 'start', taskId: 'java-await', agentType: 'general' } },
      {
        event: 'ask_user',
        data: {
          type: 'ask_user',
          taskId: 'java-await',
          question: 'Which source should I search?',
          options: ['Knowledge base', 'Web', 3],
        },
      },
    ]));

    await expect(client.readAskUser(
      'java-await',
      'session-1',
      'tenant-1',
    )).resolves.toEqual({
      question: 'Which source should I search?',
      options: ['Knowledge base', 'Web'],
    });

    expect(fetchMock.mock.calls[0][0]).toBe(
      'http://localhost:8192/api/agents/stream/java-await',
    );
    expect(fetchMock.mock.calls[0][1].headers['X-Da-Session-Id']).toBe('session-1');
    expect(fetchMock.mock.calls[0][1].headers['X-Da-Tenant-Id']).toBe('tenant-1');
    expect(fetchMock.mock.calls[0][1].headers['Last-Event-ID']).toBeUndefined();
  });

  it('normalizes Java SSE and treats done as the task terminal event', async () => {
    fetchMock.mockResolvedValue(sseResponse([
      { event: 'start', data: { type: 'start', taskId: 'java-1', agentType: 'general' } },
      { event: 'content_delta', data: { type: 'content_delta', taskId: 'java-1', delta: 'hello' } },
      { event: 'complete', data: { type: 'complete', taskId: 'java-1' } },
      { event: 'done', data: { type: 'done', taskId: 'java-1', output: 'finished' } },
    ]));

    const { events, result } = await collectStream(client.runStream({
      input: 'hello',
      sessionId: 'session-1',
    }));

    expect(events.map((event) => event.type)).toEqual(['start', 'text_delta', 'complete']);
    expect(result.taskId).toBe('java-1');
    expect(result.output).toBe('finished');
  });

  it('returns awaiting_answer when Java emits ask_user without done', async () => {
    fetchMock.mockResolvedValue(sseResponse([
      { event: 'start', data: { type: 'start', taskId: 'java-wait', agentType: 'general' } },
      {
        event: 'ask_user',
        data: {
          type: 'ask_user',
          taskId: 'java-wait',
          question: 'Which source should I search?',
          options: ['Knowledge base', 'Web'],
          toolCallId: 'ask-1',
          toolName: 'ask_user',
          kind: 'question',
        },
      },
    ]));

    const { events, result } = await collectStream(client.runStream({
      input: 'hello',
      sessionId: 'session-1',
    }));

    expect(events.map((event) => event.type)).toEqual(['start', 'ask_user']);
    expect(result).toMatchObject({
      taskId: 'java-wait',
      status: 'awaiting_answer',
      output: '',
      question: 'Which source should I search?',
      options: ['Knowledge base', 'Web'],
      toolCallId: 'ask-1',
      toolName: 'ask_user',
      kind: 'question',
    });
  });

  it('drains all permission requests before returning an awaiting result', async () => {
    const encoder = new TextEncoder();
    let source!: ReadableStreamDefaultController<Uint8Array>;
    fetchMock.mockResolvedValue(new Response(new ReadableStream({
      start(controller) {
        source = controller;
        for (const payload of [
          { type: 'start', taskId: 'java-multi', agentType: 'general' },
          {
            type: 'ask_user',
            taskId: 'java-multi',
            question: 'Allow write A?',
            options: ['Allow', 'Deny'],
            toolCallId: 'call-a',
            toolName: 'write_file',
            kind: 'permission_confirm',
          },
          {
            type: 'ask_user',
            taskId: 'java-multi',
            question: 'Allow write B?',
            options: ['Allow', 'Deny'],
            toolCallId: 'call-b',
            toolName: 'write_file',
            kind: 'permission_confirm',
          },
        ]) {
          controller.enqueue(encoder.encode(`event: ${payload.type}\ndata: ${JSON.stringify(payload)}\n\n`));
        }
      },
    }), {
      status: 200,
      headers: { 'content-type': 'text/event-stream' },
    }));

    const { events, result } = await collectStream(client.runStream({
      input: 'write both files',
      sessionId: 'session-1',
    }));

    expect(events.filter((event) => event.type === 'ask_user')).toEqual([
      expect.objectContaining({ toolCallId: 'call-a' }),
      expect.objectContaining({ toolCallId: 'call-b' }),
    ]);
    expect(result).toMatchObject({ status: 'awaiting_answer', toolCallId: 'call-a' });
    expect(() => source.enqueue(encoder.encode(': heartbeat\n\n'))).toThrow();
  });

  it('drains a later permission chunk without parsing a partial trailing frame', async () => {
    const encoder = new TextEncoder();
    let source!: ReadableStreamDefaultController<Uint8Array>;
    fetchMock.mockResolvedValue(new Response(new ReadableStream({
      start(controller) {
        source = controller;
        controller.enqueue(encoder.encode([
          'event: ask_user',
          `data: ${JSON.stringify({
            type: 'ask_user',
            taskId: 'java-multi-split',
            question: 'Allow write A?',
            toolCallId: 'call-split-a',
            toolName: 'write_file',
            kind: 'permission_confirm',
          })}`,
          '',
          '',
        ].join('\n')));
        setTimeout(() => {
          controller.enqueue(encoder.encode([
            'event: ask_user',
            `data: ${JSON.stringify({
              type: 'ask_user',
              taskId: 'java-multi-split',
              question: 'Allow write B?',
              toolCallId: 'call-split-b',
              toolName: 'write_file',
              kind: 'permission_confirm',
            })}`,
            '',
            '',
            'event: ask_user',
            'data: {"taskId":"truncated',
          ].join('\n')));
        }, 10);
      },
    }), {
      status: 200,
      headers: { 'content-type': 'text/event-stream' },
    }));

    const { events, result } = await collectStream(client.runStream({
      input: 'write both files',
      sessionId: 'session-1',
    }));

    expect(events.filter((event) => event.type === 'ask_user')).toEqual([
      expect.objectContaining({ toolCallId: 'call-split-a' }),
      expect.objectContaining({ toolCallId: 'call-split-b' }),
    ]);
    expect(result).toMatchObject({ status: 'awaiting_answer', toolCallId: 'call-split-a' });
    expect(() => source.enqueue(encoder.encode(': heartbeat\n\n'))).toThrow();
  });

  it('normalizes task_interaction as an awaiting_answer terminal result', async () => {
    fetchMock.mockResolvedValue(sseResponse([
      { event: 'start', data: { type: 'start', taskId: 'java-interaction', agentType: 'general' } },
      {
        event: 'task_interaction',
        data: {
          type: 'task_interaction',
          taskId: 'java-interaction',
          interaction: {
            question: 'Which option should I use?',
            options: ['Option A', 'Option B'],
            toolCallId: 'ask-2',
          },
        },
      },
    ]));

    const { events, result } = await collectStream(client.runStream({
      input: 'hello',
      sessionId: 'session-1',
    }));

    expect((events[1] as { type: string }).type).toBe('task_interaction');
    expect(result).toMatchObject({
      taskId: 'java-interaction',
      status: 'awaiting_answer',
      question: 'Which option should I use?',
      options: ['Option A', 'Option B'],
      toolCallId: 'ask-2',
    });
  });

  it('rejects Java SSE error frames with the contract error code', async () => {
    fetchMock.mockResolvedValue(sseResponse([
      { event: 'error', data: { type: 'error', code: 'ENGINE_MODEL_ERROR', message: 'model failed' } },
    ]));

    await expect(collectStream(client.runStream({
      input: 'hello',
      sessionId: 'session-1',
    }))).rejects.toThrow('model failed');
  });

  it('preserves resume IDs across CRLF, split chunks and multiline data', async () => {
    const encoder = new TextEncoder();
    fetchMock.mockResolvedValue(new Response(new ReadableStream({ start(controller) {
      for (const part of ['id: java-42\r', '\nevent: content_delta\r\ndata: {"taskId":"j1",\r\n', 'data: "delta":"hello"}\r\n\r', '\nevent: done\r\ndata: {"taskId":"j1","output":"hello"}']) {
        controller.enqueue(encoder.encode(part));
      }
      controller.close();
    } })));
    const { events, result } = await collectStream(client.runStream({ input: 'hello' }));
    expect(events).toEqual([expect.objectContaining({ type: 'text_delta', sseId: 'java-42', delta: 'hello' })]);
    expect(result.output).toBe('hello');
  });

  it('keeps an active stream alive beyond the ordinary request timeout', async () => {
    vi.useFakeTimers();
    client = new AgentEngineClient('http://localhost:8192', 100, 'secret');
    let source!: ReadableStreamDefaultController<Uint8Array>;
    const encoder = new TextEncoder();
    fetchMock.mockImplementation((_url, init) => Promise.resolve(new Response(new ReadableStream({ start(controller) {
      source = controller;
      init.signal.addEventListener('abort', () => controller.error(init.signal.reason), { once: true });
    } }))));
    const run = collectStream(client.runStream({ input: 'hello' }));
    await vi.advanceTimersByTimeAsync(80);
    source.enqueue(encoder.encode(': heartbeat\n\n'));
    await vi.advanceTimersByTimeAsync(80);
    source.enqueue(encoder.encode(': heartbeat\n\n'));
    await vi.advanceTimersByTimeAsync(80);
    source.enqueue(encoder.encode('event: done\ndata: {"taskId":"j1","output":"done"}\n\n'));
    await expect(run).resolves.toEqual(expect.objectContaining({ result: expect.objectContaining({ output: 'done' }) }));
  });

  it('treats heartbeat-only progress after thinking as a recoverable stream stall', async () => {
    vi.useFakeTimers();
    process.env.AGENT_ENGINE_STREAM_STALL_MS = '120';
    client = new AgentEngineClient('http://localhost:8192', 1000, 'secret');
    let source!: ReadableStreamDefaultController<Uint8Array>;
    const encoder = new TextEncoder();
    fetchMock.mockImplementation((_url, init) => Promise.resolve(new Response(new ReadableStream({ start(controller) {
      source = controller;
      init.signal.addEventListener('abort', () => controller.error(init.signal.reason), { once: true });
    } }))));

    const run = collectStream(client.runStream({ input: 'hello' }));
    let settled = false;
    void run.catch(() => {}).finally(() => { settled = true; });
    await vi.advanceTimersByTimeAsync(0);
    source.enqueue(encoder.encode('event: thinking_delta\ndata: {"taskId":"j1","delta":"准备报告"}\n\n'));
    await vi.advanceTimersByTimeAsync(50);
    source.enqueue(encoder.encode(': heartbeat\n\n'));
    await vi.advanceTimersByTimeAsync(50);
    source.enqueue(encoder.encode(': heartbeat\n\n'));
    await vi.advanceTimersByTimeAsync(50);

    expect(settled).toBe(true);
    await expect(run).rejects.toMatchObject({
      code: 'ENGINE_TIMEOUT',
      engineMessage: expect.stringContaining('120ms'),
    });
  });

  it('does not trigger the business stall timeout while agent events keep arriving', async () => {
    vi.useFakeTimers();
    process.env.AGENT_ENGINE_STREAM_STALL_MS = '120';
    client = new AgentEngineClient('http://localhost:8192', 1000, 'secret');
    let source!: ReadableStreamDefaultController<Uint8Array>;
    const encoder = new TextEncoder();
    fetchMock.mockImplementation((_url, init) => Promise.resolve(new Response(new ReadableStream({ start(controller) {
      source = controller;
      init.signal.addEventListener('abort', () => controller.error(init.signal.reason), { once: true });
    } }))));

    const run = collectStream(client.runStream({ input: 'hello' }));
    await vi.advanceTimersByTimeAsync(0);
    for (const delta of ['分析材料', '调用工具', '整理结论']) {
      source.enqueue(encoder.encode(`event: thinking_delta\ndata: ${JSON.stringify({ taskId: 'j1', delta })}\n\n`));
      await vi.advanceTimersByTimeAsync(80);
      source.enqueue(encoder.encode(': heartbeat\n\n'));
    }
    source.enqueue(encoder.encode('event: done\ndata: {"taskId":"j1","status":"completed","output":"done"}\n\n'));

    await expect(run).resolves.toEqual(expect.objectContaining({
      events: expect.arrayContaining([expect.objectContaining({ type: 'thinking_delta', delta: '整理结论' })]),
      result: expect.objectContaining({ output: 'done', status: 'completed' }),
    }));
  });

  it('does not retry a task-start POST after an ambiguous connection failure', async () => {
    fetchMock.mockRejectedValue(new Error('connection reset after request was accepted'));
    await expect(client.runSingle({ input: 'hello' })).rejects.toThrow();
    expect(fetchMock).toHaveBeenCalledTimes(1);
  });

  it('forwards tenant and tool-call binding on control requests', async () => {
    fetchMock.mockResolvedValue(jsonResponse({ status: 'answered' }));
    await client.resolveUserAnswer('task-1', 'yes', 'session-1', 'tenant-1', 'call-1');
    expect(fetchMock.mock.calls[0][1].headers['X-Da-Tenant-Id']).toBe('tenant-1');
    expect(JSON.parse(fetchMock.mock.calls[0][1].body)).toEqual({ answer: 'yes', toolCallId: 'call-1' });
  });

  it('maps control endpoint statuses to booleans', async () => {
    fetchMock.mockResolvedValueOnce(jsonResponse({ taskId: 'java-1', status: 'cancelled' }));
    await expect(client.cancel('java-1', 'session-1')).resolves.toBe(true);
    expect(fetchMock.mock.calls[0][0]).toBe('http://localhost:8192/api/agents/cancel/java-1');

    fetchMock.mockResolvedValueOnce(jsonResponse({ taskId: 'java-1', status: 'answered' }));
    await expect(client.resolveUserAnswer('java-1', 'yes', 'session-1')).resolves.toBe(true);
    expect(fetchMock.mock.calls[1][0]).toBe('http://localhost:8192/api/agents/answer/java-1');

    fetchMock.mockResolvedValueOnce(jsonResponse({ taskId: 'java-1', status: 'injected', queueLength: 2 }));
    await expect(client.injectMessage('java-1', 'steer', 'session-1')).resolves.toEqual({
      success: true,
      queueLength: 2,
    });
    expect(fetchMock.mock.calls[2][0]).toBe('http://localhost:8192/api/agents/inject/java-1');
  });

  it('builds repeated push-stream query parameters', async () => {
    fetchMock.mockResolvedValue(sseResponse([]));
    await client.pushStream({
      kbIds: ['kb-1', 'kb-2'],
      workflowIds: ['wf-1'],
      sessionId: 'session-1',
    });

    const url = new URL(fetchMock.mock.calls[0][0] as string);
    expect(url.pathname).toBe('/api/agents/push-stream');
    expect(url.searchParams.getAll('kbIds')).toEqual(['kb-1', 'kb-2']);
    expect(url.searchParams.getAll('workflowIds')).toEqual(['wf-1']);
    expect(fetchMock.mock.calls[0][1].headers['X-Da-Session-Id']).toBe('session-1');
  });

  it('normalizes Java skill envelopes and calls the provider test endpoint', async () => {
    fetchMock.mockResolvedValueOnce(jsonResponse({
      skills: [{ id: 'skill-1', name: 'Skill', is_active: true, model_role: 'general' }],
    }));
    await expect(client.listSkills()).resolves.toEqual([{
      id: 'skill-1',
      name: 'Skill',
      version: '0.0.1',
      loaded: true,
    }]);

    fetchMock.mockResolvedValueOnce(jsonResponse({
      skills: [{ id: 'skill-2', name: 'Disabled', is_active: false }],
    }));
    await expect(client.listActiveSkills()).resolves.toEqual([{
      id: 'skill-2',
      name: 'Disabled',
      version: '0.0.1',
      loaded: false,
    }]);
    expect(fetchMock.mock.calls[1][0]).toBe('http://localhost:8192/api/agents/skills/active');

    fetchMock.mockResolvedValueOnce(jsonResponse({ success: true, models: ['gpt-remote'] }));
    await expect(client.testProvider('provider-1')).resolves.toEqual({ success: true, models: ['gpt-remote'] });
    expect(fetchMock.mock.calls[2][0]).toBe('http://localhost:8192/api/agents/providers/provider-1/test');
  });

  it('resolves skills locally and reloads providers on existing Java endpoints', async () => {
    const responses = [
      {
        skill: {
          id: 'skill-1',
          name: 'Skill',
          prompt: 'Analyze {{topic}}',
          tools: ['search'],
          variables: ['topic'],
        },
      },
      { accepted: true, effectiveVersion: 'provider-v1' },
    ];
    for (const response of responses) {
      fetchMock.mockResolvedValueOnce(jsonResponse(response));
    }

    await expect(client.resolveSkill('skill-1', { topic: 'finance' }, 'tenant-1')).resolves.toEqual({
      skillId: 'skill-1',
      resolvedPrompt: 'Analyze finance',
      tools: ['search'],
    });
    await expect(client.reloadConfig('providers')).resolves.toEqual({
      reloaded: true,
      accepted: true,
      scope: 'providers',
      effectiveVersion: 'provider-v1',
      reason: undefined,
    });

    const expectedPaths = [
      '/api/agents/skills/skill-1',
      '/api/agents/internal/model-config/reload',
    ];
    expectedPaths.forEach((path, index) => {
      expect(new URL(fetchMock.mock.calls[index][0] as string).pathname).toBe(path);
    });

    expect(fetchMock.mock.calls[0][1].headers['X-Da-Tenant-Id']).toBe('tenant-1');
    const reloadBody = JSON.parse(fetchMock.mock.calls[1][1].body);
    expect(reloadBody.key).toBe('providers');
    expect(typeof reloadBody.version).toBe('string');

    fetchMock.mockClear();
    await expect(client.reloadConfig('runtime')).resolves.toMatchObject({
      reloaded: false,
      scope: 'runtime',
    });
    expect(fetchMock).not.toHaveBeenCalled();
  });

  it('runs a resolved skill through the Java run-stream endpoint', async () => {
    fetchMock.mockResolvedValueOnce(jsonResponse({
      skill: {
        id: 'skill-1',
        name: 'Skill',
        prompt: 'Analyze {{topic}}',
        tools: ['search'],
      },
    }));
    fetchMock.mockResolvedValue(sseResponse([
      { event: 'done', data: { type: 'done', taskId: 'java-skill', output: 'skill done' } },
    ]));

    const { result } = await collectStream(client.runSkill({
      skillId: 'skill-1',
      sessionId: 'session-1',
      tenantId: 'tenant-1',
      variables: { topic: 'finance' },
      input: 'Please summarize the result.',
      kbId: 'kb-1',
    }));

    expect(result.output).toBe('skill done');
    expect(fetchMock.mock.calls[0][0]).toBe('http://localhost:8192/api/agents/skills/skill-1');
    expect(fetchMock.mock.calls[1][0]).toBe('http://localhost:8192/api/agents/run-stream');
    expect(fetchMock.mock.calls[1][1].headers['X-Da-Session-Id']).toBe('session-1');
    const runBody = JSON.parse(fetchMock.mock.calls[1][1].body);
    expect(runBody.input).toBe('Analyze finance\n\nUser task:\nPlease summarize the result.');
    expect(runBody.agentType).toBe('general');
    expect(runBody.toolsOverride).toBeUndefined();
    expect(runBody.scope).toEqual({ kbIds: ['kb-1'] });
  });
});
