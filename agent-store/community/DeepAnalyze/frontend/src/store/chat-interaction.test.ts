import { beforeAll, describe, expect, it, vi } from 'vitest';
const answerAskUser = vi.hoisted(() => vi.fn().mockResolvedValue({ status: 'answered' }));
// answerQuestion asks the server whether the task is resumable before picking
// the resume endpoint; these cases pin the legacy /message path, so the
// server reports a non-resumable task.
const getAgentTask = vi.hoisted(() => vi.fn().mockResolvedValue({ id: 'task-fallback', status: 'completed', resumable: false }));
vi.mock('../api/client.js', () => ({ api: { answerAskUser, getAgentTask } }));
let store: typeof import('./chat.js').useChatStore;
beforeAll(async () => { store = (await import('./chat.js')).useChatStore; });

describe('remote interaction continuation', () => {
  it('queues permission questions and binds the answer to the selected tool call', async () => {
    const reconnect = vi.fn().mockResolvedValue(undefined);
    store.setState({ currentSessionId: 'session-permission', isStreaming: false, reconnectToRunningTask: reconnect });
    store.getState().setPendingQuestion({ taskId: 'task-1', question: 'Allow access?', options: [{ label: 'Allow', description: 'Read the selected file' }], toolCallId: 'call-1', kind: 'permission', questions: [{ question: 'Which file?', options: ['example.txt'] }] });
    store.getState().setPendingQuestion({ taskId: 'task-1', question: 'Allow command?', options: [], toolCallId: 'call-2' });
    expect(store.getState().pendingQuestions).toHaveLength(2);
    expect(store.getState().pendingQuestions[0].questions?.[0].question).toBe('Which file?');
    await store.getState().answerQuestion('task-1', 'Allow', 'call-1');
    expect(answerAskUser).toHaveBeenCalledWith('task-1', 'Allow', 'call-1');
    expect(store.getState().pendingQuestions.map(q => q.toolCallId)).toEqual(['call-2']);
  });

  it('waits for the initial stream to settle when the user answers before its done frame', async () => {
    const reconnect = vi.fn().mockResolvedValue(undefined);
    store.setState({ currentSessionId: 'session-early-answer', isStreaming: true, reconnectToRunningTask: reconnect });
    store.getState().setPendingQuestion({ taskId: 'task-early', question: 'Continue?', options: ['yes'] });
    await store.getState().answerQuestion('task-early', 'yes');
    await Promise.resolve();
    expect(reconnect).not.toHaveBeenCalled();
    store.setState({ isStreaming: false });
    await Promise.resolve();
    expect(reconnect).toHaveBeenCalledWith('task-early');
  });
});
