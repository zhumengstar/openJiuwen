import type pg from 'pg';
import { randomUUID } from 'node:crypto';
import type { RecoveryClaim } from '../../../store/repos/remote-task-recovery.js';
import { AgentEngineError } from './agent-engine-errors.js';
export interface RecoveryTask { id: string; engineTaskId?: string | null; sessionId?: string | null; status: string; output?: unknown; error?: string | null; createdAt?: string }
export interface RecoveryDependencies {
 queue: { discoverTenants(limit: number): Promise<string[]>; claim(tenant: string, owner: string, limit: number): Promise<RecoveryClaim[]>; withOwned(claim: RecoveryClaim, action: (client: pg.PoolClient) => Promise<void>): Promise<boolean>; defer(claim: RecoveryClaim, reason: string): Promise<boolean>; complete(claim: RecoveryClaim): Promise<boolean> };
 tasks(tenant: string, client?: pg.PoolClient): { get(id: string): Promise<RecoveryTask | undefined>; updateStatus(id: string, status: string, output?: unknown, error?: string): Promise<void> };
 remote: { getTaskStatus(id: string, session?: string, tenant?: string, options?: { onNotFound?: 'null' | 'throw' }): Promise<RecoveryTask | null> };
 onTerminal(task: RecoveryTask, tenant: string, client?: pg.PoolClient): Promise<void | (() => void)>;
 onError?(error: unknown): void;
}
const terminal = (status: string) => ['completed', 'failed', 'cancelled'].includes(status);
const remoteTaskNotFound = (error: unknown) => error instanceof AgentEngineError && error.responseStatus === 404;
const REMOTE_TASK_LOST_ERROR = 'Remote agent task is no longer available in the agent engine. Please rerun the task.';
interface RecoveryOptions { batchSize?: number; tenantLimit?: number; intervalMs?: number; disabled?: boolean; notFoundGraceMs?: number; notFoundConfirmations?: number; now?: () => number }
/** Query-only reconciliation. Completion callbacks must be durable and idempotent. */
export class RemoteTaskRecoveryWorker {
 private timer?: ReturnType<typeof setTimeout>;
 private active?: Promise<void>;
 private stopped = true;
 private stopRequested = false;
 private readonly owner = randomUUID();
 private readonly missingRemote = new Map<string, { engineTaskId: string; confirmations: number }>();
 constructor(private deps: RecoveryDependencies, private options: RecoveryOptions = {}) {}
 tick(): Promise<void> {
  if (this.active) { return this.active; }
  this.active = this.runTick().finally(() => { this.active = undefined; });
  return this.active;
 }
 private async runTick(): Promise<void> {
  if (this.options.disabled) { return; }
  const tenants = await this.deps.queue.discoverTenants(Math.max(1, Math.min(50, this.options.tenantLimit ?? 10)));
  let remaining = Math.max(1, Math.min(50, this.options.batchSize ?? 10));
  for (const tenant of tenants) {
   if (remaining <= 0 || this.stopRequested) { break; }
   const claims = await this.deps.queue.claim(tenant, this.owner, 1);
   remaining -= claims.length;
   for (const claim of claims) {
    try {
     const repo = this.deps.tasks(tenant);
     let task = await repo.get(claim.task_id);
     if (!task) { await this.deps.queue.defer(claim, 'task_missing'); continue; }
     if (!terminal(task.status)) {
      if (!task.engineTaskId) { await this.deps.queue.defer(claim, 'identity_missing'); continue; }
      let remote: RecoveryTask | null;
      try {
       remote = await this.deps.remote.getTaskStatus(task.engineTaskId, task.sessionId ?? undefined, tenant, { onNotFound: 'throw' });
      } catch (error) {
       if (remoteTaskNotFound(error)) {
        await this.reconcileMissingRemote(claim, task, tenant);
        continue;
       }
       this.missingRemote.delete(task.id);
       throw error;
      }
      this.missingRemote.delete(task.id);
      if (!remote || !terminal(remote.status)) { await this.deps.queue.defer(claim, 'remote_nonterminal_or_unknown'); continue; }
      await this.completeTerminal(claim, tenant, remote, task.engineTaskId);
      continue;
     }
     if (!task || !terminal(task.status)) { await this.deps.queue.defer(claim, 'canonical_nonterminal'); continue; }
     await this.completeTerminal(claim, tenant);
    } catch (error) {
     this.missingRemote.delete(claim.task_id);
     await this.deps.queue.defer(claim, 'reconciliation_error').catch(e => this.deps.onError?.(e));
    }
   }
  }
 }
 private async reconcileMissingRemote(claim: RecoveryClaim, task: RecoveryTask, tenant: string): Promise<void> {
  const createdAt = Date.parse(task.createdAt ?? '');
  if (!Number.isFinite(createdAt)) { this.missingRemote.delete(task.id); await this.deps.queue.defer(claim, 'remote_task_not_found_age_unknown'); return; }
  const graceMs = Math.max(0, this.options.notFoundGraceMs ?? 60_000);
  if ((this.options.now?.() ?? Date.now()) - createdAt < graceMs) {
   this.missingRemote.delete(task.id);
   await this.deps.queue.defer(claim, 'remote_task_not_found_grace');
   return;
  }
  const previous = this.missingRemote.get(task.id);
  const confirmations = previous?.engineTaskId === task.engineTaskId ? previous.confirmations + 1 : 1;
  const required = Math.max(1, Math.floor(this.options.notFoundConfirmations ?? 2));
  if (confirmations < required) {
   this.missingRemote.set(task.id, { engineTaskId: task.engineTaskId!, confirmations });
   await this.deps.queue.defer(claim, 'remote_task_not_found_unconfirmed');
   return;
  }
  this.missingRemote.delete(task.id);
  await this.completeTerminal(claim, tenant, { status: 'failed', error: REMOTE_TASK_LOST_ERROR }, task.engineTaskId);
 }
 private async completeTerminal(claim: RecoveryClaim, tenant: string, update?: { status: string; output?: unknown; error?: string | null }, expectedEngineTaskId?: string): Promise<void> {
  let afterCommit: (() => void) | undefined;
  const owned = await this.deps.queue.withOwned(claim, async (client) => {
   const repo = this.deps.tasks(tenant, client);
   const before = await repo.get(claim.task_id);
   if (!before) { throw new Error('canonical_missing'); }
   if (update) {
    if (before.engineTaskId !== expectedEngineTaskId) { throw new Error('remote_identity_changed'); }
    if (!terminal(before.status)) { await repo.updateStatus(claim.task_id, update.status, update.output, update.error ?? undefined); }
   }
   const canonical = update ? await repo.get(claim.task_id) : before;
   if (!canonical || !terminal(canonical.status)) { throw new Error('canonical_nonterminal'); }
   const publish = await this.deps.onTerminal(canonical, tenant, client); afterCommit = typeof publish === 'function' ? publish : undefined;
  });
  if (owned) { if (typeof afterCommit === 'function') { afterCommit(); } await this.deps.queue.complete(claim); }
 }
 start(): void {
  if (!this.stopped || this.options.disabled) { return; }
  this.stopped = false;
  this.stopRequested = false;
  const cycle = async () => {
   try { await this.tick(); } catch (error) { this.deps.onError?.(error); }
   if (!this.stopped) { this.timer = setTimeout(cycle, Math.max(100, this.options.intervalMs ?? 5000)); this.timer.unref?.(); }
  };
  void cycle();
 }
 async stop(): Promise<void> { this.stopped = true; this.stopRequested = true; clearTimeout(this.timer); await this.active; }
}
