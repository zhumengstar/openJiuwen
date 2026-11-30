/** Serialize Java executions sharing a conversation, without blocking other tenants/sessions. */
export class ConversationRunQueue {
  private readonly tails = new Map<string, Promise<void>>();

  async acquire(options: {sessionId?: string; tenantId?: string; signal?: AbortSignal}): Promise<() => void> {
    if (options.signal?.aborted) { throw options.signal.reason ?? new Error('Queued execution aborted'); }
    if (!options.sessionId) { return () => {}; }
    const key = JSON.stringify([options.tenantId ?? 'default-user', options.sessionId]);
    const previous = this.tails.get(key) ?? Promise.resolve();
    let unlock!: () => void;
    const done = new Promise<void>(resolve => { unlock = resolve; });
    const tail = previous.then(() => done);
    this.tails.set(key, tail);
    void tail.then(() => { if (this.tails.get(key) === tail) { this.tails.delete(key); } });
    let abort!: () => void;
    const cancelled = new Promise<never>((_, reject) => {
      abort = () => reject(options.signal?.reason ?? new Error('Queued execution aborted'));
      if (options.signal?.aborted) { abort(); }
      else { options.signal?.addEventListener('abort', abort, {once:true}); }
    });
    try { await Promise.race([previous, cancelled]); }
    catch (error) { unlock(); throw error; }
    finally { options.signal?.removeEventListener('abort', abort); }
    return unlock;
  }
}
