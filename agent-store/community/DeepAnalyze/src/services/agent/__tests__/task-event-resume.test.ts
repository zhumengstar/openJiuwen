import { describe, expect, it } from 'vitest';
import { taskEventBuffer } from '../task-event-buffer.js';

describe('paused stream handoff', () => {
  it('routes new connections to Java even if the answer precedes the initial done', () => {
    const id = 'early-answer-resume';
    taskEventBuffer.push(id, 'ask_user', { question: 'Continue?' }, 'java-1');
    taskEventBuffer.clearCompleted(id);
    taskEventBuffer.markCompleted(id);
    taskEventBuffer.push(id, 'done', { status: 'awaiting_answer' });
    expect(taskEventBuffer.has(id)).toBe(false);
    expect(taskEventBuffer.isCompleted(id)).toBe(true);
  });
});
