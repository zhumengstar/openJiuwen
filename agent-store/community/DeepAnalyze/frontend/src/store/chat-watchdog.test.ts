import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

const mocks = vi.hoisted(() => ({
  runAgentStream: vi.fn(),
  reconnectAgentStream: vi.fn(),
  getAgentTask: vi.fn(),
  getMessages: vi.fn().mockResolvedValue([]),
  saveMessageEvents: vi.fn().mockResolvedValue(undefined),
}));

vi.mock('../api/client.js', () => ({ api: mocks }));

let store: typeof import('./chat.js').useChatStore;

beforeEach(async () => {
  vi.useFakeTimers();
  vi.resetModules();
  vi.clearAllMocks();
  sessionStorage.clear();
  store = (await import('./chat.js')).useChatStore;
});

afterEach(() => {
  store?.setState({ isSending: false, isStreaming: false });
  vi.advanceTimersByTime(30_000);
  vi.useRealTimers();
});

function startStream() {
  let callbacks: Record<string, (...args: any[]) => void> = {};
  mocks.runAgentStream.mockImplementation((_sessionId: string, _input: string, _agentType: string | undefined, cb: Record<string, (...args: any[]) => void>) => {
    callbacks = cb;
    return { abort: vi.fn(), promise: new Promise(() => undefined) };
  });
  store.setState({
    currentSessionId: 'session-watchdog',
    messages: [],
    agentTasks: [],
    isSending: false,
    isStreaming: false,
    streamingMessageId: null,
    reconnectToRunningTask: vi.fn().mockResolvedValue(undefined),
  });
  void store.getState().sendMessage('long task');
  return callbacks;
}

describe('chat stream watchdog', () => {
  it('keeps an active long stream busy, then reconnects when activity stops', async () => {
    const callbacks = startStream();
    await Promise.resolve();
    callbacks.onStart?.('task-1', 'general');
    callbacks.onToolCall?.({ id: 'tool-1', toolName: 'bash', input: {}, status: 'running' }, 'task-1');

    callbacks.onRawEvent?.('thinking_delta', { delta: 'a', taskId: 'task-1' }, 'evt-1', 'task-1');
    vi.advanceTimersByTime(4 * 60 * 1000);
    callbacks.onRawEvent?.('thinking_delta', { delta: 'b', taskId: 'task-1' }, 'evt-2', 'task-1');
    vi.advanceTimersByTime(4 * 60 * 1000);

    expect(mocks.getAgentTask).not.toHaveBeenCalled();
    expect(store.getState().isStreaming).toBe(true);

    mocks.getAgentTask.mockResolvedValue({ id: 'task-1', status: 'running' });
    vi.advanceTimersByTime(5 * 60 * 1000 + 31_000);
    await Promise.resolve();
    await Promise.resolve();

    expect(mocks.getAgentTask).toHaveBeenCalledWith('task-1');
    expect(store.getState().reconnectToRunningTask).toHaveBeenCalledWith('task-1');
    expect(store.getState().isStreaming).toBe(true);
  });

  it('continues recovery when the watchdog aborts a reconnect that still owns the task gate', async () => {
    const taskId = 'task-reconnect-abort-race';
    const sessionId = 'session-reconnect-abort-race';
    const streams: Array<{
      callbacks: Record<string, (...args: any[]) => void>;
      abort: ReturnType<typeof vi.fn>;
    }> = [];
    mocks.getAgentTask.mockResolvedValue({ id: taskId, sessionId, status: 'running' });
    mocks.reconnectAgentStream.mockImplementation((
      _taskId: string,
      callbacks: Record<string, (...args: any[]) => void>,
    ) => {
      let rejectStream!: (reason: unknown) => void;
      const promise = new Promise<never>((_resolve, reject) => { rejectStream = reject; });
      const stream = {
        callbacks,
        abort: vi.fn(() => {
          rejectStream(new DOMException('signal is aborted without reason', 'AbortError'));
        }),
        promise,
      };
      streams.push(stream);
      return stream;
    });
    store.setState({
      currentSessionId: sessionId,
      messages: [],
      agentTasks: [{ id: taskId, sessionId, status: 'running' } as any],
      isSending: false,
      isStreaming: false,
      streamingMessageId: null,
    });

    void store.getState().reconnectToRunningTask(taskId);
    for (let index = 0; index < 12 && streams.length === 0; index += 1) {
      await Promise.resolve();
    }
    expect(streams).toHaveLength(1);
    streams[0].callbacks.onRawEvent?.(
      'thinking_delta',
      { delta: 'thinking', taskId },
      'event-before-stall',
      taskId,
    );

    vi.advanceTimersByTime(5 * 60 * 1000 + 31_000);
    for (let index = 0; index < 20 && streams.length < 2; index += 1) {
      await Promise.resolve();
    }

    expect(streams[0].abort).toHaveBeenCalledTimes(1);
    expect(streams).toHaveLength(2);
    expect(store.getState().isStreaming).toBe(true);
  });

  it('releases a stalled UI but retains recovery when the task status lookup fails', async () => {
    const callbacks = startStream();
    await Promise.resolve();
    callbacks.onStart?.('task-lookup-failed', 'general');
    mocks.getAgentTask.mockRejectedValue(new Error('temporary lookup failure'));

    vi.advanceTimersByTime(5 * 60 * 1000 + 31_000);
    await Promise.resolve();
    await Promise.resolve();

    expect(mocks.getAgentTask).toHaveBeenCalledWith('task-lookup-failed');
    expect(store.getState().isStreaming).toBe(false);
    expect(store.getState().isSending).toBe(false);
    expect(store.getState().messages).toHaveLength(2);
    expect(store.getState().messages.find((message) => message.metadata?.taskId === 'task-lookup-failed')?.isStreaming).toBe(false);
    expect(sessionStorage.getItem('deepanalyze-running-task-session-watchdog')).toBe('task-lookup-failed');
    expect(store.getState().reconnectToRunningTask).not.toHaveBeenCalled();
  });

  it('bounds repeated running reconciliations and retains manual recovery', async () => {
    const callbacks = startStream();
    await Promise.resolve();
    callbacks.onStart?.('task-always-running', 'general');
    mocks.getAgentTask.mockResolvedValue({ id: 'task-always-running', status: 'running' });

    for (let attempt = 0; attempt < 3; attempt += 1) {
      vi.advanceTimersByTime(5 * 60 * 1000 + 31_000);
      await Promise.resolve();
      await Promise.resolve();
      expect(store.getState().isStreaming).toBe(true);
    }

    vi.advanceTimersByTime(5 * 60 * 1000 + 31_000);
    await Promise.resolve();
    await Promise.resolve();

    expect(store.getState().reconnectToRunningTask).toHaveBeenCalledTimes(3);
    expect(store.getState().isStreaming).toBe(false);
    expect(store.getState().isSending).toBe(false);
    expect(store.getState().error).toBe('任务长时间没有新的执行进展，已暂停自动恢复，可稍后从任务列表恢复');
    expect(store.getState().messages.find((message) => message.metadata?.taskId === 'task-always-running')?.isStreaming).toBe(false);
    expect(sessionStorage.getItem('deepanalyze-running-task-session-watchdog')).toBe('task-always-running');
  });

  it('resets the running reconciliation budget after new business progress', async () => {
    const callbacks = startStream();
    await Promise.resolve();
    callbacks.onStart?.('task-progress-resets-budget', 'general');
    mocks.getAgentTask.mockResolvedValue({ id: 'task-progress-resets-budget', status: 'running' });

    for (let attempt = 0; attempt < 2; attempt += 1) {
      vi.advanceTimersByTime(5 * 60 * 1000 + 31_000);
      await Promise.resolve();
      await Promise.resolve();
    }
    callbacks.onRawEvent?.(
      'thinking_delta',
      { delta: 'new progress', taskId: 'task-progress-resets-budget' },
      'event-new-progress',
      'task-progress-resets-budget',
    );

    for (let attempt = 0; attempt < 3; attempt += 1) {
      vi.advanceTimersByTime(5 * 60 * 1000 + 31_000);
      await Promise.resolve();
      await Promise.resolve();
    }
    expect(store.getState().reconnectToRunningTask).toHaveBeenCalledTimes(5);
    expect(store.getState().isStreaming).toBe(true);

    vi.advanceTimersByTime(5 * 60 * 1000 + 31_000);
    await Promise.resolve();
    await Promise.resolve();
    expect(store.getState().reconnectToRunningTask).toHaveBeenCalledTimes(5);
    expect(store.getState().isStreaming).toBe(false);
  });

  it('uses a canonical terminal status after an earlier running reconciliation', async () => {
    const callbacks = startStream();
    await Promise.resolve();
    callbacks.onStart?.('task-completes-after-retry', 'general');
    mocks.getAgentTask
      .mockResolvedValueOnce({ id: 'task-completes-after-retry', status: 'running' })
      .mockResolvedValueOnce({ id: 'task-completes-after-retry', status: 'completed', output: 'finished' });

    vi.advanceTimersByTime(5 * 60 * 1000 + 31_000);
    await Promise.resolve();
    await Promise.resolve();
    expect(store.getState().reconnectToRunningTask).toHaveBeenCalledTimes(1);
    expect(store.getState().isStreaming).toBe(true);

    vi.advanceTimersByTime(5 * 60 * 1000 + 31_000);
    await Promise.resolve();
    await Promise.resolve();

    expect(store.getState().isStreaming).toBe(false);
    expect(store.getState().isSending).toBe(false);
    expect(store.getState().messages.find((message) => message.metadata?.taskId === 'task-completes-after-retry')?.content).toBe('finished');
    expect(sessionStorage.getItem('deepanalyze-running-task-session-watchdog')).toBeNull();
  });
});
