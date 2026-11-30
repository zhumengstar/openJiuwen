import { describe, expect, it } from 'vitest';
import { buildTimelineFromBuffer } from '../event-builder.js';

describe('persisted terminal timeline', () => {
  it.each([
    ['done', 'awaiting_answer', 'streaming'],
    ['complete', 'awaiting_answer', 'streaming'],
    ['done', 'failed', 'error'],
    ['complete', 'failed', 'error'],
    ['done', 'cancelled', 'cancelled'],
    ['done', 'completed', 'complete'],
    ['error', undefined, 'error'],
    ['cancelled', undefined, 'cancelled'],
  ])('%s status %s preserves pending or terminal tool state %s', (event, status, expected) => {
    const timeline = buildTimelineFromBuffer([
      {id:'1',event:'tool_call',data:{id:'ask-1',toolName:'ask_user',input:{}},timestamp:10},
      {id:'2',event,data:{status},timestamp:20},
    ]);
    expect(timeline[0].status).toBe(expected);
    expect(timeline[0].completedAt).toBe(expected === 'streaming' ? undefined : 20);
  });
});
