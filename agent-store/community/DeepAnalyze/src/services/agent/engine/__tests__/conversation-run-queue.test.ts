import {describe,it,expect} from 'vitest';
import {ConversationRunQueue} from '../conversation-run-queue.js';

describe('remote conversation admission',()=>{
  it('serializes a conversation while admitting a different session',async()=>{
    const queue=new ConversationRunQueue();const first=await queue.acquire({sessionId:'synthetic_a'});let admitted=false;
    const waiting=queue.acquire({sessionId:'synthetic_a'}).then(release=>{admitted=true;return release;});
    const other=await queue.acquire({sessionId:'synthetic_b'});expect(admitted).toBe(false);other();first();(await waiting)();expect(admitted).toBe(true);
  });
  it('aborting a queued execution never releases the active predecessor',async()=>{
    const queue=new ConversationRunQueue();const first=await queue.acquire({sessionId:'synthetic_a'});const controller=new AbortController();
    const aborted=queue.acquire({sessionId:'synthetic_a',signal:controller.signal});controller.abort();await expect(aborted).rejects.toBeDefined();
    let admitted=false;const last=queue.acquire({sessionId:'synthetic_a'}).then(release=>{admitted=true;return release;});await Promise.resolve();expect(admitted).toBe(false);first();(await last)();
  });
});
