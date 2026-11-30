import { describe, expect, it } from 'vitest';
import { mergeReplayMetadata, repairPersistedReplayMetadata, replayFrameId, type ReplayFrame } from '../replay-metadata.js';

describe('Java replay metadata', () => {
  it('preserves TS-only cards and events during a no-cursor Java replay', () => {
    const card = { type: 'markdown', title: 'Finish artifact', data: 'saved report' };
    const event = { id: 'ts-finish-artifact', type: 'pushed', text: card.data, status: 'complete', meta: { title: card.title } };
    const tool = { id: 'original-tool', toolName: 'finish', status: 'completed', outputSummary: 'saved report' };
    const merged = mergeReplayMetadata({ taskId: 'task-1', toolCalls: [tool], pushedContents: [card], events: [event] }, [
      { id: 'java:1', event: 'content_delta', data: { delta: 'answer' }, timestamp: 1 },
      { id: 'java:2', event: 'done', data: { output: 'answer', status: 'completed' }, timestamp: 2 },
    ], true);
    expect(merged.toolCalls).toContainEqual(tool);
    expect(merged.pushedContents).toContainEqual(card);
    expect(merged.events).toContainEqual(event);
    expect(merged.events.some((item: any) => item.type === 'content' && item.text === 'answer')).toBe(true);
  });
  it('deduplicates overlapping Java cursors while retaining cards and completed tool results', () => {
    const frames: ReplayFrame[] = [
      { id: 'java:1', event: 'tool_call', timestamp: 1, data: { toolCallId: 'call-1', toolName: 'push_content', input: {} } },
      { id: 'java:2', event: 'tool_result', timestamp: 2, data: { toolCallId: 'call-1', toolName: 'push_content', result: { pushed: true, type: 'markdown', title: 'Synthetic report', data: 'report body' } } },
      { id: 'java:3', event: 'workflow_complete', timestamp: 3, data: { workflowId: 'workflow-1', status: 'completed' } },
    ];
    const once = mergeReplayMetadata({ taskId: 'task-1' }, frames, false);
    const twice = mergeReplayMetadata(once, frames, false);
    expect(twice.toolCalls).toHaveLength(1);
    expect(twice.toolCalls[0].status).toBe('completed');
    expect(twice.pushedContents).toHaveLength(1);
    expect(twice.events.filter((event: any) => event.type === 'pushed')).toHaveLength(1);
    expect(twice.remoteReplayFrames).toHaveLength(3);
    expect(twice.workflowEvents).toHaveLength(1);
  });

  it.each(['tool-first', 'native-first'])('pairs tool and native cards in %s order without collapsing repeated pushes', order => {
    const result = { pushed: true, type: 'markdown', title: 'Repeated', data: 'same body' };
    const native = { type: 'markdown', title: 'Repeated', data: 'same body' };
    const frames: ReplayFrame[] = [0, 1].flatMap(index => {
      const tool = { id: `java:${index}:tool`, event: 'tool_result', timestamp: index * 2 + 1, data: { toolCallId: `call-${index}`, toolName: 'push_content', result } };
      const push = { id: `java:${index}:push`, event: 'push_content', timestamp: index * 2 + 2, data: native };
      return order === 'tool-first' ? [tool, push] : [push, tool];
    });

    const once = mergeReplayMetadata({ taskId: 'task-1' }, frames, false);
    const twice = mergeReplayMetadata(once, [], false);

    for (const merged of [once, twice]) {
      expect(merged.pushedContents).toHaveLength(2);
      expect(merged.events.filter((event: any) => event.type === 'pushed')).toHaveLength(2);
    }
    expect(twice.remoteReplayFrames).toHaveLength(4);
  });

  it('does not pair independent identical cards across an intervening event', () => {
    const card = { type: 'markdown', title: 'Independent', data: 'same body' };
    const merged = mergeReplayMetadata({ taskId: 'task-1' }, [
      { id: 'java:native', event: 'push_content', timestamp: 1, data: card },
      { id: 'java:content', event: 'content_delta', timestamp: 2, data: { delta: 'between two pushes' } },
      { id: 'java:tool', event: 'tool_result', timestamp: 3, data: { toolCallId: 'independent-push', toolName: 'push_content', result: { pushed: true, ...card } } },
    ], false);

    expect(merged.pushedContents).toHaveLength(2);
    expect(merged.events.filter((event: any) => event.type === 'pushed')).toHaveLength(2);
  });

  it('preserves a TS-only card when incremental replay adds an identical independent push', () => {
    const card = { type: 'markdown', title: 'Shared title', data: 'same body' };
    const event = {
      id: 'ts-only-push', type: 'pushed', text: card.data, status: 'complete',
      meta: { pushType: card.type, title: card.title, metadata: {} },
    };
    const merged = mergeReplayMetadata({ taskId: 'task-1', pushedContents: [card], events: [event] }, [{
      id: 'java:new-independent', event: 'tool_result', timestamp: 1,
      data: { toolCallId: 'new-independent', toolName: 'push_content', result: { pushed: true, ...card } },
    }], false);

    expect(merged.pushedContents).toHaveLength(2);
    expect(merged.events.filter((item: any) => item.type === 'pushed')).toHaveLength(2);
  });

  function previousWithTsOnlyTwin() {
    const shared = { type: 'markdown', title: 'Shared title', data: 'same body' };
    const tsOnly = { ...shared, timestamp: 'ts-only', format: 'local-format' };
    const tsEvent = {
      id: 'ts-only-push', type: 'pushed', text: shared.data, status: 'complete',
      meta: { pushType: shared.type, title: shared.title, metadata: { timestamp: tsOnly.timestamp } },
    };
    const previous = mergeReplayMetadata({ taskId: 'task-1' }, [{
      id: 'java:old', event: 'push_content', timestamp: 1,
      data: { ...shared, timestamp: 'java-old', format: 'remote-format' },
    }], false);
    previous.pushedContents.unshift(tsOnly);
    previous.events.push(tsEvent);
    return { shared, tsOnly, tsEvent, previous };
  }

  it('keeps a TS-only twin and both independent replay copies across incremental merges', () => {
    const { shared, tsOnly, tsEvent, previous } = previousWithTsOnlyTwin();

    const incoming: ReplayFrame[] = [{
      id: 'java:new', event: 'push_content', timestamp: 2,
      data: { ...shared, timestamp: 'java-new', format: 'remote-format' },
    }];
    const once = mergeReplayMetadata(previous, incoming, false);
    const twice = mergeReplayMetadata(once, [], false);

    for (const merged of [once, twice]) {
      expect(merged.pushedContents).toHaveLength(3);
      expect(merged.pushedContents).toContainEqual(tsOnly);
      expect(merged.pushedContents).toContainEqual(expect.objectContaining({ timestamp: 'java-old' }));
      expect(merged.pushedContents).toContainEqual(expect.objectContaining({ timestamp: 'java-new' }));
      expect(merged.events).toContainEqual(tsEvent);
      expect(merged.events.filter((event: any) => event.type === 'pushed')).toHaveLength(3);
    }
  });

  it('replaces only the matching replay copy when a TS-only twin precedes it', () => {
    const { shared, tsOnly, tsEvent, previous } = previousWithTsOnlyTwin();
    const merged = mergeReplayMetadata(previous, [{
      id: 'java:old', event: 'push_content', timestamp: 2,
      data: { ...shared, timestamp: 'java-new', format: 'remote-format' },
    }], false);

    expect(merged.pushedContents).toHaveLength(2);
    expect(merged.pushedContents).toContainEqual(tsOnly);
    expect(merged.pushedContents).toContainEqual(expect.objectContaining({ timestamp: 'java-new' }));
    expect(merged.pushedContents).not.toContainEqual(expect.objectContaining({ timestamp: 'java-old' }));
    expect(merged.events).toContainEqual(tsEvent);
    expect(merged.events.filter((event: any) => event.type === 'pushed')).toHaveLength(2);
  });

  it.each(['tool_result', 'push_content'])('retains two identical %s-only cards', channel => {
    const frames: ReplayFrame[] = [0, 1].map(index => channel === 'tool_result'
      ? { id: `java:${index}`, event: channel, timestamp: index, data: { toolCallId: `call-${index}`, toolName: 'push_content', result: { pushed: true, type: 'markdown', title: 'Single', data: 'same body' } } }
      : { id: `java:${index}`, event: channel, timestamp: index, data: { type: 'markdown', title: 'Single', data: 'same body' } });

    const merged = mergeReplayMetadata({ taskId: 'task-1' }, frames, false);

    expect(merged.pushedContents).toHaveLength(2);
    expect(merged.events.filter((event: any) => event.type === 'pushed')).toHaveLength(2);
  });

  it('keeps replay idempotence and independent identical frames without Java SSE IDs', () => {
    const data = { type: 'markdown', title: 'No SSE ID', data: 'same body' };
    const frames: ReplayFrame[] = [0, 1].map(index => ({
      id: replayFrameId(undefined, 'push_content', data, index),
      event: 'push_content',
      timestamp: index,
      data,
    }));

    expect(frames[0].id).not.toBe(frames[1].id);
    const once = mergeReplayMetadata({ taskId: 'task-1' }, frames, true);
    const twice = mergeReplayMetadata(once, frames, true);

    expect(twice.remoteReplayFrames).toHaveLength(2);
    expect(twice.pushedContents).toHaveLength(2);
    expect(twice.events.filter((event: any) => event.type === 'pushed')).toHaveLength(2);
  });

  it('does not turn a skipped push tool result into a successful card', () => {
    const merged = mergeReplayMetadata({ taskId: 'task-1' }, [{
      id: 'java:skipped',
      event: 'tool_result',
      timestamp: 1,
      data: {
        toolCallId: 'push-skipped',
        toolName: 'push_content',
        result: { pushed: false, skipped: true, reason: 'duplicate content', title: 'Skipped' },
      },
    }], false);

    expect(merged.pushedContents).toHaveLength(0);
    expect(merged.events.filter((event: any) => event.type === 'pushed')).toHaveLength(0);
  });
});

describe('proxy replay terminal timeline', () => {
  it('sorts overlapping Java replay segments before reducing terminal tool state', () => {
    const engineTaskId = 'ad4626e5-1234-4000-8000-123456789abc';
    const id = (cursor: number) => `java:${engineTaskId}-${cursor}`;
    const previous = mergeReplayMetadata({ taskId: 'ts-task' }, [
      { id: id(9092), event: 'tool_result', data: { toolCallId: 'write-call', toolName: 'write_file', result: 'report saved' }, timestamp: 9092 },
      { id: id(10276), event: 'complete', data: { status: 'completed', output: 'final report', toolCalls: [] }, timestamp: 10276 },
      { id: id(10277), event: 'done', data: { status: 'completed', output: 'final report', toolCalls: [] }, timestamp: 10277 },
    ], false);

    const merged = mergeReplayMetadata(previous, [
      { id: id(1), event: 'thinking_delta', data: { delta: 'drafting' }, timestamp: 1 },
      { id: id(9090), event: 'tool_call', data: { toolCallId: 'write-call', toolName: 'write_file', input: { path: 'report.md' } }, timestamp: 9090 },
      { id: id(9091), event: 'ask_user', data: { toolCallId: 'write-call', toolName: 'write_file', question: 'Allow write?' }, timestamp: 9091 },
    ], true);

    expect(merged.remoteReplayFrames.map((frame: ReplayFrame) => Number(frame.id.split('-').at(-1)))).toEqual([
      1, 9090, 9091, 9092, 10276, 10277,
    ]);
    expect(merged.remoteReplayFrames.at(-1)).toEqual(expect.objectContaining({
      id: id(10277), event: 'done', data: expect.objectContaining({ status: 'completed' }),
    }));
    expect(merged.toolCalls).toEqual([
      expect.objectContaining({ id: 'write-call', toolName: 'write_file', status: 'completed', output: 'report saved' }),
    ]);
    expect(merged.events.filter((event: any) => event.status === 'streaming')).toEqual([]);
  });

  it('uses numeric cursors without moving frames that have no Java SSE ID', () => {
    const hashFrame: ReplayFrame = {
      id: replayFrameId(undefined, 'push_content', { title: 'local card' }),
      event: 'push_content',
      data: { type: 'markdown', title: 'local card', data: 'body' },
      timestamp: 5,
    };
    const merged = mergeReplayMetadata({ taskId: 'ts-task' }, [
      { id: 'java:engine-task-10', event: 'done', data: { status: 'completed' }, timestamp: 10 },
      hashFrame,
      { id: 'java:engine-task-2', event: 'content_delta', data: { delta: 'answer' }, timestamp: 2 },
    ], false);

    expect(merged.remoteReplayFrames.map((frame: ReplayFrame) => frame.id)).toEqual([
      'java:engine-task-2', hashFrame.id, 'java:engine-task-10',
    ]);
    expect(merged.remoteReplayOrderVersion).toBe(1);
  });

  it('marks an already ordered legacy replay without reprojecting its timeline', () => {
    const events = [{ id: 'local-event', type: 'content', text: 'keep me' }];
    const repaired = repairPersistedReplayMetadata({
      taskId: 'ts-task',
      remoteReplayFrames: [
        { id: 'java:engine-task-1', event: 'start', data: {}, timestamp: 1 },
        { id: 'java:engine-task-2', event: 'done', data: { status: 'completed' }, timestamp: 2 },
      ],
      events,
    });

    expect(repaired.changed).toBe(true);
    expect(repaired.metadata.remoteReplayOrderVersion).toBe(1);
    expect(repaired.metadata.events).toBe(events);
    expect(repairPersistedReplayMetadata(repaired.metadata).changed).toBe(false);
  });

  it.each([
    ['awaiting_answer', 'streaming'], ['failed', 'error'], ['cancelled', 'cancelled'],
  ])('persists %s as tool timeline %s without a separate tool result/error frame', (status, expected) => {
    const merged = mergeReplayMetadata({taskId:'ts-task'}, [
      {id:'java:pause:1',event:'tool_call',data:{toolCallId:'question-tool',toolName:'ask_user',input:{}},timestamp:10},
      {id:'java:pause:2',event:'done',data:{taskId:'ts-task',status},timestamp:20},
    ], false);
    const tool = merged.events.find((event: any) => event.type === 'tool_call');
    expect(tool.status).toBe(expected);
    expect(tool.completedAt).toBe(status === 'awaiting_answer' ? undefined : 20);
    expect(merged.toolCalls[0].status).toBe(status === 'awaiting_answer' ? 'running' : 'error');
  });
  it('closes a suspended tool when the terminal result omits final toolCalls', () => {
    const merged = mergeReplayMetadata({taskId:'ts-task'}, [
      {id:'java:tool:1',event:'tool_call',data:{id:'write-call',toolName:'write_file',input:{path:'report.md'}},timestamp:10},
      {id:'java:ask:2',event:'ask_user',data:{toolCallId:'java-ask',toolName:'write_file'},timestamp:11},
      {id:'java:ask:3',event:'ask_user_answered',data:{toolCallId:'java-ask'},timestamp:12},
      {id:'java:complete:4',event:'complete',data:{status:'completed',toolCalls:[]},timestamp:13},
      {id:'java:done:5',event:'done',data:{status:'completed',output:'done',toolCalls:[]},timestamp:14},
    ], false);
    expect(merged.toolCalls).toEqual([
      expect.objectContaining({id:'write-call', toolName:'write_file', status:'completed', output:''}),
    ]);
    expect(merged.events).toEqual(expect.arrayContaining([
      expect.objectContaining({type:'tool_call', status:'complete', meta:expect.objectContaining({toolCallId:'write-call'})}),
    ]));
    expect(merged.events.some((event: any) => event.type === 'tool_result' && event.meta?.toolCallId === 'write-call')).toBe(false);
  });
});
