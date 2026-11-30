// Copyright 2025-2026 钟河东 <zhonghedong@qq.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — Java API v1.0：验证 TS/Java 任务 ID 与会话属主映射

import { beforeEach, describe, expect, it, vi } from 'vitest';
import { RemoteAgentEngine } from '../remote-agent-engine.js';
import { AgentEngineError } from '../agent-engine-errors.js';
import { clearAgentEngineTaskIds, getAgentEngineTaskId, setAgentEngineTaskId, resolveAgentEngineTaskMapping } from '../agent-task-id-mapper.js';
import { getRepos } from '../../../../store/repos/index.js';
import type { AgentEvent, AgentResult } from '../../types.js';

vi.mock('../../../../store/repos/index.js', () => ({
  getRepos: vi.fn(),
}));

const pluginControlPlane = vi.hoisted(() => ({
  construct: vi.fn(),
  list: vi.fn(),
  setEnabled: vi.fn(),
  reconcileAfterChange: vi.fn(),
}));
const terminalProjection = vi.hoisted(() => vi.fn());

vi.mock('../../../../store/pg.js', () => ({ getPool: vi.fn().mockResolvedValue({}) }));
vi.mock('../remote-terminal-projection.js', () => ({ projectRemoteTerminal: terminalProjection }));

vi.mock('../remote-plugin-control-plane.js', () => ({
  RemotePluginControlPlane: class {
    constructor(...args: unknown[]) {
      pluginControlPlane.construct(...args);
    }
    list = () => pluginControlPlane.list();
    setEnabled = (...args: Parameters<typeof pluginControlPlane.setEnabled>) => pluginControlPlane.setEnabled(...args);
    reconcileAfterChange = () => pluginControlPlane.reconcileAfterChange();
  },
}));

function makeResult(taskId: string, output: string): AgentResult {
  return {
    taskId,
    output,
    toolCallsCount: 0,
    turnsUsed: 1,
    usage: { inputTokens: 1, outputTokens: 2 },
  };
}

async function collectGenerator(
  generator: AsyncGenerator<AgentEvent, AgentResult>,
): Promise<{ events: AgentEvent[]; result: AgentResult }> {
  const events: AgentEvent[] = [];
  while (true) {
    const next = await generator.next();
    if (next.done === true) {
      return { events, result: next.value };
    }
    events.push(next.value);
  }
}

describe('RemoteAgentEngine', () => {
  it('queues a bound response read interruption without marking the task failed', async () => {
    const enqueue = vi.spyOn(RemoteAgentEngine.prototype as any, 'enqueueRecovery').mockResolvedValue(undefined);
    const client = { runSingle: vi.fn().mockResolvedValue({ ...makeResult('remote', ''), status: 'awaiting_answer' }), readAskUser: vi.fn().mockRejectedValue(new Error('private transport detail')) };
    const instance = new RemoteAgentEngine(client as any);
    vi.spyOn(instance as any, 'persistTaskStart').mockResolvedValue(undefined);
    vi.spyOn(instance as any, 'bindTask').mockResolvedValue(undefined);
    const end = vi.spyOn(instance as any, 'persistTaskEnd').mockResolvedValue(undefined);
    await expect(instance.runSingle({ taskId: 'local', input: 'x', tenantId: 'tenant' })).rejects.toThrow('private transport detail');
    expect(enqueue).toHaveBeenCalledWith('local', 'tenant', 'response_read_interrupted');
    expect(end).not.toHaveBeenCalled();
    enqueue.mockRestore();
  });
  let mockClient: {
    runSingle: ReturnType<typeof vi.fn>;
    runStream: ReturnType<typeof vi.fn>;
    readAskUser: ReturnType<typeof vi.fn>;
    cancel: ReturnType<typeof vi.fn>;
    resolveUserAnswer: ReturnType<typeof vi.fn>;
    waitForUserAnswer: ReturnType<typeof vi.fn>;
    injectMessage: ReturnType<typeof vi.fn>;
    resumeTask: ReturnType<typeof vi.fn>;
    getTaskStatus: ReturnType<typeof vi.fn>;
    prepareSkillRun: ReturnType<typeof vi.fn>;
    reconcileSkills: ReturnType<typeof vi.fn>;
    listTools: ReturnType<typeof vi.fn>;
    listSkills: ReturnType<typeof vi.fn>;
    resolveSkill: ReturnType<typeof vi.fn>;
    listWorkflows: ReturnType<typeof vi.fn>;
    reloadConfig: ReturnType<typeof vi.fn>;
  };
  let engine: RemoteAgentEngine;
  let agentTask: {
    create: ReturnType<typeof vi.fn>;
    updateStatus: ReturnType<typeof vi.fn>;
    bindEngineTaskId: ReturnType<typeof vi.fn>;
    rebindEngineTaskId: ReturnType<typeof vi.fn>;
    get: ReturnType<typeof vi.fn>;
  };
  let tenantSession: { get: ReturnType<typeof vi.fn> };
  let tenantSkills: { get: ReturnType<typeof vi.fn> };
  let workflowRepo: { listBySession: ReturnType<typeof vi.fn> };

  beforeEach(() => {
    clearAgentEngineTaskIds();
    mockClient = {
      runSingle: vi.fn(),
      runStream: vi.fn(),
      readAskUser: vi.fn(),
      cancel: vi.fn(),
      resolveUserAnswer: vi.fn(),
      waitForUserAnswer: vi.fn(),
      injectMessage: vi.fn(),
      resumeTask: vi.fn(),
      getTaskStatus: vi.fn(),
      prepareSkillRun: vi.fn(),
      reconcileSkills: vi.fn(),
      listTools: vi.fn(),
      listSkills: vi.fn(),
      resolveSkill: vi.fn(),
      listWorkflows: vi.fn(),
      reloadConfig: vi.fn(),
    };
    agentTask = { create: vi.fn(), updateStatus: vi.fn(), bindEngineTaskId: vi.fn().mockResolvedValue(undefined), rebindEngineTaskId: vi.fn().mockResolvedValue(undefined), get: vi.fn() };
    const settings = { get: vi.fn().mockResolvedValue(null) };
    tenantSession = { get: vi.fn().mockResolvedValue(null) };
    tenantSkills = { get: vi.fn().mockResolvedValue(null) };
    workflowRepo = { listBySession: vi.fn().mockResolvedValue([]) };
    vi.mocked(getRepos).mockReset().mockResolvedValue({
      agentTask,
      settings,
      workflow: workflowRepo,
      forTenant: (tenantId: string) => ({
        session: tenantSession,
        agentSkill: { tenantId, ...tenantSkills },
        agentTask,
      }),
    } as never);
    terminalProjection.mockReset().mockResolvedValue(undefined);
    pluginControlPlane.construct.mockReset();
    pluginControlPlane.list.mockReset();
    pluginControlPlane.setEnabled.mockReset();
    pluginControlPlane.reconcileAfterChange.mockReset();
    engine = new RemoteAgentEngine(mockClient as never);
  });

  it('injects the Java client into the plugin control plane', async () => {
    pluginControlPlane.list.mockResolvedValue([]);

    await expect(engine.listPlugins()).resolves.toEqual([]);
    const constructorArgs = pluginControlPlane.construct.mock.calls[0];
    expect(constructorArgs).toBeDefined();
    expect(constructorArgs).toHaveLength(3);
    expect(constructorArgs?.[1]).toBe(mockClient);
  });

  it('scopes plugin skill mutation to the requesting tenant', async () => {
    pluginControlPlane.setEnabled.mockResolvedValue({ success: true });

    await expect(engine.enablePlugin('demo', 'tenant-a')).resolves.toEqual({ success: true });
    const constructorArgs = pluginControlPlane.construct.mock.calls.at(-1);
    expect(constructorArgs?.[2]).toMatchObject({
      skillRepo: expect.objectContaining({ tenantId: 'tenant-a' }),
    });
    expect(constructorArgs?.[2].reconcileSkills).toBeTypeOf('function');
  });

  it('atomically rebinds resume to the new Java task while preserving the TS identity', async () => {
    agentTask.get.mockResolvedValue({ id: 'local-resume', engineTaskId: 'java-old', sessionId: 'session-resume' });
    mockClient.resumeTask.mockResolvedValue({
      taskId: 'java-new', status: 'resumed', duplicate: false,
      streamUrl: '/api/agents/stream/java-new',
    });

    await expect(engine.resumeTask('local-resume', '允许', 'resume-key', 'session-resume'))
      .resolves.toEqual({
        taskId: 'local-resume', status: 'resumed', duplicate: false,
        streamUrl: '/api/agents/stream/local-resume',
      });
    expect(agentTask.rebindEngineTaskId).toHaveBeenCalledWith('local-resume', 'java-old', 'java-new');
    expect(agentTask.updateStatus).toHaveBeenCalledWith('local-resume', 'running', undefined, undefined);
    expect(getAgentEngineTaskId('local-resume')).toBe('java-new');
  });

  it('projects a terminal answer during API-only status reconciliation', async () => {
    const row = {
      id: 'local-poll', engineTaskId: 'java-poll', sessionId: 'session-poll', tenantId: 'tenant-poll',
      agentType: 'general', status: 'running', createdAt: new Date().toISOString(),
    };
    const terminal = { ...row, status: 'completed', output: 'final answer', completedAt: new Date().toISOString() };
    agentTask.get.mockResolvedValueOnce(row).mockResolvedValueOnce(terminal);
    mockClient.getTaskStatus.mockResolvedValue({ status: 'completed', output: 'final answer' });

    await expect(engine.getTaskStatus(row.id, row.sessionId, row.tenantId))
      .resolves.toMatchObject({ status: 'completed', output: 'final answer' });
    expect(terminalProjection).toHaveBeenCalledWith(expect.anything(), terminal, 'tenant-poll');
  });

  it('returns the persisted winner when reconciliation loses a terminal race', async () => {
    const row = { id: 'local-race', engineTaskId: 'remote-race', sessionId: 'session-race', agentType: 'general', status: 'running', createdAt: new Date().toISOString() };
    agentTask.get.mockResolvedValueOnce(row).mockResolvedValueOnce({ ...row, status: 'cancelled', output: 'first winner' });
    (mockClient as any).getTaskStatus = vi.fn().mockResolvedValue({ status: 'completed', output: 'stale remote' });
    expect(await engine.getTaskStatus(row.id, row.sessionId)).toMatchObject({ status: 'cancelled', output: 'first winner' });
    expect(agentTask.get).toHaveBeenCalledTimes(2);
  });

  it('uses Java SSE when runSingle has an event callback', async () => {
    mockClient.runStream.mockImplementation(async function* () {
      yield { type: 'start', taskId: 'java-1', agentType: 'general' } as AgentEvent;
      return makeResult('java-1', 'done');
    });

    const events: AgentEvent[] = [];
    const result = await engine.runSingle({
      taskId: 'ts-1',
      input: 'hello',
      sessionId: 'session-1',
      onEvent: (event) => events.push(event),
    });

    expect(result.taskId).toBe('ts-1');
    expect(events[0].taskId).toBe('ts-1');
    expect(getAgentEngineTaskId('ts-1')).toBe('java-1');
    expect(mockClient.runSingle).not.toHaveBeenCalled();
    expect(agentTask.create).toHaveBeenCalledWith(expect.objectContaining({
      id: 'ts-1',
      sessionId: 'session-1',
    }));
    expect(agentTask.updateStatus).toHaveBeenCalledWith('ts-1', 'completed', 'done', undefined);
  });

  it('persists terminal failure details from a non-streaming run', async () => {
    const error = 'Output data may contain inappropriate content (data_inspection_failed)';
    mockClient.runSingle.mockResolvedValue({
      ...makeResult('java-failed-single', ''),
      status: 'failed',
      error,
      code: 'ENGINE_MODEL_ERROR',
    });

    const result = await engine.runSingle({
      taskId: 'ts-failed-single',
      input: 'write a report',
      sessionId: 'session-failed-single',
    });

    expect(result).toMatchObject({ taskId: 'ts-failed-single', status: 'failed', error });
    expect(agentTask.updateStatus).toHaveBeenCalledWith(
      'ts-failed-single',
      'failed',
      undefined,
      error,
    );
  });

  it('rewrites generator events and final result to the TS task ID', async () => {
    mockClient.runStream.mockImplementation(async function* () {
      yield { type: 'start', taskId: 'java-2', agentType: 'general' } as AgentEvent;
      return makeResult('java-2', 'finished');
    });

    const { events, result } = await collectGenerator(engine.runSingleGenerator({
      taskId: 'ts-2',
      input: 'hello',
      sessionId: 'session-2',
    }));

    expect(events[0].taskId).toBe('ts-2');
    expect(result.taskId).toBe('ts-2');
    expect(getAgentEngineTaskId('ts-2')).toBe('java-2');
  });

  it('persists terminal failure details from a streaming run', async () => {
    const error = 'Output data may contain inappropriate content (data_inspection_failed)';
    mockClient.runStream.mockImplementation(async function* () {
      yield { type: 'start', taskId: 'java-failed-stream', agentType: 'general' } as AgentEvent;
      return {
        ...makeResult('java-failed-stream', ''),
        status: 'failed',
        error,
        code: 'ENGINE_MODEL_ERROR',
      } as AgentResult;
    });

    const { result } = await collectGenerator(engine.runSingleGenerator({
      taskId: 'ts-failed-stream',
      input: 'write a report',
      sessionId: 'session-failed-stream',
    }));

    expect(result).toMatchObject({ taskId: 'ts-failed-stream', status: 'failed', error });
    expect(agentTask.updateStatus).toHaveBeenCalledWith(
      'ts-failed-stream',
      'failed',
      undefined,
      error,
    );
  });

  it('uses the mapped Java task ID and creation session for control calls', async () => {
    mockClient.runStream.mockImplementation(async function* () {
      yield { type: 'start', taskId: 'java-3', agentType: 'general' } as AgentEvent;
      return makeResult('java-3', 'done');
    });
    await collectGenerator(engine.runSingleGenerator({
      taskId: 'ts-3',
      input: 'hello',
      sessionId: 'session-3',
    }));

    mockClient.injectMessage.mockResolvedValue({ success: true, queueLength: 1 });
    await expect(engine.injectMessage('ts-3', 'steer')).resolves.toEqual({
      success: true,
      queueLength: 1,
    });
    expect(mockClient.injectMessage).toHaveBeenCalledWith('java-3', 'steer', 'session-3', undefined);

    mockClient.resolveUserAnswer.mockResolvedValue(true);
    await expect(engine.resolveUserAnswer('ts-3', 'yes')).resolves.toBe(true);
    expect(mockClient.resolveUserAnswer).toHaveBeenCalledWith('java-3', 'yes', 'session-3', undefined, undefined);
    expect(agentTask.updateStatus).toHaveBeenLastCalledWith(
      'ts-3',
      'running',
      undefined,
      undefined,
    );

    mockClient.waitForUserAnswer.mockResolvedValue('yes');
    await expect(engine.waitForUserAnswer('ts-3')).resolves.toBe('yes');
    expect(mockClient.waitForUserAnswer).toHaveBeenCalledWith('java-3', 'session-3');
  });

  it('delegates retained Java interfaces from the remote engine', async () => {
    mockClient.listTools.mockResolvedValue([]);
    await expect(engine.listTools()).resolves.toEqual([]);
    expect(mockClient.listTools).toHaveBeenCalledWith();

    mockClient.resolveSkill.mockResolvedValue({
      skillId: 'skill-1',
      resolvedPrompt: 'prompt',
      tools: [],
    });
    await expect(engine.resolveSkill('skill-1', { question: 'hello' })).resolves.toEqual({
      skillId: 'skill-1',
      resolvedPrompt: 'prompt',
      tools: [],
    });
    expect(mockClient.resolveSkill).toHaveBeenCalledWith('skill-1', { question: 'hello' }, undefined);

    tenantSession.get.mockResolvedValueOnce({ id: 'session-1' });
    workflowRepo.listBySession.mockResolvedValueOnce([{
      id: 'workflow-1',
      sessionId: 'session-1',
      parentTaskId: null,
      teamName: 'review',
      mode: 'parallel',
      goal: 'review the code',
      agentCount: 2,
      status: 'completed',
      startedAt: new Date(0).toISOString(),
      completedAt: new Date(1000).toISOString(),
      result: { agents: [] },
      error: null,
    }]);
    await expect(engine.listWorkflows('session-1', 'tenant-1')).resolves.toEqual([
      expect.objectContaining({
      workflowId: 'workflow-1',
      sessionId: 'session-1',
      status: 'completed',
      durationMs: 1000,
      agents: [],
      }),
    ]);
    expect(mockClient.listWorkflows).not.toHaveBeenCalled();

    mockClient.reloadConfig.mockResolvedValue({ reloaded: true, scope: 'runtime' });
    await expect(engine.reloadConfig('runtime')).resolves.toEqual({
      reloaded: true,
      scope: 'runtime',
    });
    expect(mockClient.reloadConfig).toHaveBeenCalledWith('runtime');
  });

  it('runs a Java team through run-stream and maps the local parent task identity', async () => {
    const onTaskStarted = vi.fn();
    const onEvent = vi.fn();
    const teamOutcome = {
      workflowId: 'java-workflow',
      status: 'completed_with_failures',
      finalOutput: 'team synthesis',
      steps: [{
        member: 'reviewer',
        stepId: 'step-reviewer',
        skipped: false,
        output: 'review done',
        failure: '',
      }],
    };
    mockClient.runStream.mockImplementation(async function* () {
      yield { type: 'start', taskId: 'java-team', agentType: 'general' } as AgentEvent;
      yield { type: 'workflow_agent_start', workflowId: 'java-workflow', agentId: 'reviewer', role: 'reviewer', task: 'review code' } as AgentEvent;
      yield { type: 'workflow_agent_complete', workflowId: 'java-workflow', agentId: 'reviewer', role: 'reviewer', status: 'completed', duration: 10 } as AgentEvent;
      return makeResult('java-team', `member summary\n${JSON.stringify(teamOutcome)}`);
    });

    const result = await engine.runCoordinated('review the code', {
      sessionId: 'session-team',
      tenantId: 'tenant-team',
      teamId: 'team-1',
      onTaskStarted,
      onEvent,
    });

    expect(mockClient.runStream).toHaveBeenCalledWith({
      input: 'review the code',
      sessionId: 'session-team',
      tenantId: 'tenant-team',
      teamId: 'team-1',
      signal: undefined,
    });
    expect(result.taskId).not.toBe('java-team');
    expect(agentTask.bindEngineTaskId).toHaveBeenCalledWith(result.taskId, 'java-team');
    expect(result.status).toBe('partial');
    expect(result.synthesis).toBe('team synthesis');
    expect(result.subTasks).toEqual([expect.objectContaining({
      id: 'step-reviewer',
      agentType: 'reviewer',
      status: 'completed',
      result: expect.objectContaining({ output: 'review done' }),
    })]);
    expect(onTaskStarted).toHaveBeenCalledWith(result.taskId);
    expect(onEvent).toHaveBeenCalledWith(expect.objectContaining({
      type: 'workflow_agent_start',
      taskId: result.taskId,
      agentId: 'reviewer',
    }));
    expect(agentTask.updateStatus).toHaveBeenCalledWith(result.taskId, 'partial', 'team synthesis', undefined);
  });

  it('does not start Java when a coordinated run has no teamId', async () => {
    await expect(engine.runCoordinated('hello', {
      sessionId: 'session-team',
    } as never)).rejects.toThrow('teamId is required for a coordinated run');
    expect(mockClient.runStream).not.toHaveBeenCalled();
    expect(agentTask.create).not.toHaveBeenCalled();
  });

  it('prepares skills in TS and delegates execution to the Java run-stream contract', async () => {
    const runOptions = {
      input: 'Analyze finance',
      sessionId: 'session-1',
      tenantId: 'tenant-1',
      agentType: 'general',
    };
    mockClient.prepareSkillRun.mockResolvedValue(runOptions);
    mockClient.runStream.mockImplementation(async function* () {
      return makeResult('java-skill', 'skill done');
    });

    const { result } = await collectGenerator(engine.runSkill({
      skillId: 'skill-1',
      sessionId: 'session-1',
      tenantId: 'tenant-1',
    }));

    expect(result.output).toBe('skill done');
    expect(mockClient.prepareSkillRun).toHaveBeenCalledWith({
      skillId: 'skill-1',
      sessionId: 'session-1',
      tenantId: 'tenant-1',
    });
    expect(mockClient.runStream).toHaveBeenCalledWith(runOptions);
  });

  it('projects MCP control data without claiming a Java connection', async () => {
    const settings = { get: vi.fn().mockResolvedValue(JSON.stringify([
      { id: 'server-1', name: 'Primary MCP', enabled: true },
      { id: 'server-2', name: 'Disabled MCP', enabled: false },
    ])) };
    vi.mocked(getRepos).mockResolvedValue({ agentTask, settings } as never);

    await expect(engine.getMcpStatus()).resolves.toEqual([
      { id: 'server-1', name: 'Primary MCP', status: 'configured', toolCount: 0 },
      { id: 'server-2', name: 'Disabled MCP', status: 'disabled', toolCount: 0 },
    ]);
    await expect(engine.connectMcp('server-1')).resolves.toEqual({
      success: true,
      status: { id: 'server-1', name: 'Primary MCP', status: 'configured', toolCount: 0 },
      verification: 'unverified',
      effectiveAt: 'next_task',
    });
    await expect(engine.connectMcp('missing')).resolves.toMatchObject({
      success: false,
      status: { id: 'missing', status: 'not_found' },
    });
    expect(mockClient.runStream).not.toHaveBeenCalled();
  });

  it('marks saved hooks as configured for the next task without a Java ACK', async () => {
    await expect(engine.reloadHooks([{ id: 'hook-1' }, { id: 'hook-2', enabled: false }])).resolves.toEqual({
      success: true,
      hookCount: 1,
      status: 'configured',
      effectiveAt: 'next_task',
    });
  });

  it('returns Java plugin enablement without a separate skill reconciliation', async () => {
    const javaState = {
      pluginId: 'demo',
      name: 'Demo',
      version: '1.0.0',
      desiredEnabled: true,
      enabled: true,
      active: true,
      loaded: true,
      activationStatus: 'active',
      generation: 8,
      toolNames: ['demo_tool'],
      updatedAt: '2026-11-17T01:00:00Z',
    };
    pluginControlPlane.setEnabled.mockResolvedValue({ ...javaState, success: true });

    await expect(engine.enablePlugin('demo')).resolves.toEqual({
      ...javaState,
      success: true,
    });
    expect(pluginControlPlane.setEnabled).toHaveBeenCalledWith('demo', true, { tenantId: undefined });
    expect(pluginControlPlane.reconcileAfterChange).not.toHaveBeenCalled();
    expect(mockClient.reconcileSkills).not.toHaveBeenCalled();
  });

  it('persists the Java awaiting_answer status and question', async () => {
    mockClient.runSingle.mockResolvedValue({
      ...makeResult('java-await', ''),
      status: 'awaiting_answer',
      question: 'Which source should I search?',
      options: ['Knowledge base', 'Web'],
    });

    const result = await engine.runSingle({
      taskId: 'ts-await',
      input: 'hello',
      sessionId: 'session-await',
    });

    expect(result.taskId).toBe('ts-await');
    expect(getAgentEngineTaskId('ts-await')).toBe('java-await');
    expect(agentTask.updateStatus).toHaveBeenCalledWith(
      'ts-await',
      'awaiting_answer',
      'Which source should I search?',
      undefined,
    );
    expect(mockClient.readAskUser).not.toHaveBeenCalled();
  });

  it('backfills an awaiting answer from the Java replay stream', async () => {
    mockClient.runSingle.mockResolvedValue({
      ...makeResult('java-await-replay', ''),
      status: 'awaiting_answer',
    });
    mockClient.readAskUser.mockResolvedValue({
      question: 'Which source should I search?',
      options: ['Knowledge base', 'Web'],
    });

    const result = await engine.runSingle({
      taskId: 'ts-await-replay',
      input: 'hello',
      sessionId: 'session-await-replay',
      tenantId: 'tenant-await-replay',
    });

    expect(result).toMatchObject({
      taskId: 'ts-await-replay',
      status: 'awaiting_answer',
      question: 'Which source should I search?',
      options: ['Knowledge base', 'Web'],
    });
    expect(mockClient.readAskUser).toHaveBeenCalledWith(
      'java-await-replay',
      'session-await-replay',
      'tenant-await-replay',
    );
    expect(agentTask.updateStatus).toHaveBeenCalledWith(
      'ts-await-replay',
      'awaiting_answer',
      'Which source should I search?',
      undefined,
    );
  });

  it('reports cancel only after Java accepts the request', async () => {
    setAgentEngineTaskId('ts-cancel', 'java-cancel', 'session-cancel');
    mockClient.cancel.mockResolvedValueOnce(false);
    await expect(engine.cancel('ts-cancel')).resolves.toBe(false);
    expect(agentTask.updateStatus).not.toHaveBeenCalled();

    mockClient.cancel.mockResolvedValueOnce(true);
    await expect(engine.cancel('ts-cancel')).resolves.toBe(true);
    expect(agentTask.updateStatus).toHaveBeenCalledWith(
      'ts-cancel',
      'cancelled',
      undefined,
      undefined,
    );

    mockClient.cancel.mockRejectedValueOnce(new AgentEngineError(
      undefined,
      'HTTP 404: Task not found',
      { responseStatus: 404 },
    ));
    await expect(engine.cancel('ts-cancel')).resolves.toBe(false);
    expect(agentTask.updateStatus).toHaveBeenCalledTimes(1);
  });

  it('delegates skill listing to the Java client', async () => {
    mockClient.listSkills.mockResolvedValue([{ id: 'skill-1', name: 'Skill' }]);
    await expect(engine.listSkills()).resolves.toEqual([{ id: 'skill-1', name: 'Skill' }]);
  });

  it('recovers the persisted Java identity after the memory cache is lost', async () => {
    agentTask.get.mockResolvedValue({ id: 'ts-restored', engineTaskId: 'java-restored', sessionId: 'session-restored' });
    clearAgentEngineTaskIds();
    await expect(resolveAgentEngineTaskMapping('ts-restored')).resolves.toEqual({ engineTaskId: 'java-restored', sessionId: 'session-restored' });
    mockClient.cancel.mockResolvedValue(true);
    await expect(engine.cancel('ts-restored')).resolves.toBe(true);
    expect(mockClient.cancel).toHaveBeenCalledWith('java-restored', 'session-restored', undefined);
  });

  it('does not authorize another tenant using a cached identity', async () => {
    setAgentEngineTaskId('ts-private', 'java-private', 'session-private');
    const ownedGet = vi.fn().mockResolvedValue(undefined);
    vi.mocked(getRepos).mockResolvedValue({ agentTask, forTenant: vi.fn(() => ({agentTask: { get: ownedGet }})) } as never);
    await expect(engine.cancel('ts-private', undefined, 'tenant-b')).resolves.toBe(false);
    expect(ownedGet).toHaveBeenCalledWith('ts-private');
    expect(mockClient.cancel).not.toHaveBeenCalled();
  });

  it('does not launch Java when the initial task record cannot be created', async () => {
    agentTask.create.mockRejectedValue(new Error('database unavailable'));
    await expect(engine.runSingle({ input: 'hello' })).rejects.toThrow('Failed to persist task start');
    expect(mockClient.runSingle).not.toHaveBeenCalled();
  });

  it('cancels the actual Java task when its durable identity cannot be bound', async () => {
    agentTask.bindEngineTaskId.mockRejectedValue(new Error('database unavailable'));
    mockClient.cancel.mockResolvedValue(true);
    let closed = false;
    mockClient.runStream.mockImplementation(async function* () {
      try { yield {type: 'start', taskId: 'java-orphan', agentType: 'general'}; }
      finally { closed = true; }
    });
    await expect(collectGenerator(engine.runSingleGenerator({taskId:'ts-orphan', input:'hello', sessionId:'s1', tenantId:'tenant-a'}))).rejects.toThrow('Failed to persist remote task identity');
    expect(mockClient.cancel).toHaveBeenCalledWith('java-orphan', 's1', 'tenant-a');
    expect(closed).toBe(true);
  });

  it('does not overwrite a successful Java result with failed when final persistence fails', async () => {
    agentTask.updateStatus.mockImplementation(async (_id, status) => { if (status === 'completed') { throw new Error('database unavailable'); } });
    mockClient.runSingle.mockResolvedValue(makeResult('java-success', 'done'));
    await expect(engine.runSingle({taskId:'ts-success', input:'hello'})).rejects.toThrow('Failed to persist task state');
    expect(agentTask.updateStatus.mock.calls.some(([,status]) => status === 'failed')).toBe(false);
  });

  it('publishes the current coordinator ID before Java execution completes', async () => {
    let finish!: () => void;
    mockClient.runStream.mockImplementation(async function* () {
      yield { type: 'start', taskId: 'java-coordinator', agentType: 'general' } as AgentEvent;
      await new Promise<void>(resolve => { finish = resolve; });
      return makeResult('java-coordinator', 'done');
    });
    const onTaskStarted = vi.fn();
    const run = engine.runCoordinated('hello', {
      teamId: 'team-1',
      onTaskStarted,
    });
    await vi.waitFor(() => expect(onTaskStarted).toHaveBeenCalledOnce());
    const taskId = onTaskStarted.mock.calls[0][0];
    expect(agentTask.create).toHaveBeenCalledWith(expect.objectContaining({ id: taskId }));
    finish();
    await expect(run).resolves.toEqual(expect.objectContaining({
      taskId,
      synthesis: 'done',
      status: 'completed',
    }));
    expect(agentTask.bindEngineTaskId).toHaveBeenCalledWith(taskId, 'java-coordinator');
  });

  it('tracks an awaiting-answer Skill and resolves its answer with the persisted Java identity', async () => {
    const runOptions = { input: 'Analyze', sessionId: 's1', agentType: 'general' };
    mockClient.prepareSkillRun.mockResolvedValue(runOptions);
    mockClient.runStream.mockImplementation(async function* () {
      yield {type:'start', taskId:'java-skill', agentType:'general'};
      return {...makeResult('java-skill',''), status:'awaiting_answer', question:'Continue?'};
    });
    const {result} = await collectGenerator(engine.runSkill({skillId:'skill-demo',sessionId:'s1'}));
    expect(result.taskId).not.toBe('java-skill');
    expect(agentTask.bindEngineTaskId).toHaveBeenCalledWith(result.taskId,'java-skill');
    expect(agentTask.updateStatus).toHaveBeenCalledWith(result.taskId,'awaiting_answer','Continue?',undefined);
    clearAgentEngineTaskIds();
    agentTask.get.mockResolvedValue({id:result.taskId,engineTaskId:'java-skill',sessionId:'s1'});
    mockClient.resolveUserAnswer.mockResolvedValue(true);
    await expect(engine.resolveUserAnswer(result.taskId,'yes')).resolves.toBe(true);
    expect(mockClient.resolveUserAnswer).toHaveBeenCalledWith('java-skill','yes','s1',undefined,undefined);
  });
});
