import { describe, it, expect, vi } from 'vitest';
import { RemoteTaskRecoveryWorker } from '../remote-task-recovery-worker.js';
import { AgentEngineError } from '../agent-engine-errors.js';
function fixture() {
 const claim = { task_id:'local', tenant_id:'tenant', session_id:'session', attempts:1, lease_owner:'owner' };
 const canonical = {id:'local',engineTaskId:'java',sessionId:'session',status:'running',createdAt:'2026-01-01T00:00:00.000Z'};
 const state = {current:{...canonical}};
 const repo = {
  get:vi.fn(() => Promise.resolve({...state.current})),
  updateStatus:vi.fn((_id:string,status:string,output?:unknown,error?:string) => {
   state.current = {...state.current,status,...(output !== undefined ? {output} : {}),...(error !== undefined ? {error} : {})};
   return Promise.resolve();
  }),
 };
 const deps = { queue:{withOwned:vi.fn(async (_claim, action) => { await action(); return true; }),discoverTenants:vi.fn().mockResolvedValue(['tenant']),claim:vi.fn().mockResolvedValue([claim]),defer:vi.fn().mockResolvedValue(true),complete:vi.fn().mockResolvedValue(true)},tasks:vi.fn(() => repo),remote:{getTaskStatus:vi.fn().mockResolvedValue({...canonical,status:'completed'})},onTerminal:vi.fn().mockResolvedValue(undefined)};
 return {deps,repo,state};
}
const workerOptions = {now:() => Date.parse('2026-01-01T00:10:00.000Z')};
const notFound = () => new AgentEngineError(undefined, 'HTTP 404: Task not found', { responseStatus:404, httpStatusOverride:404 });
describe('remote recovery worker', () => {
 it('queries Java identity and delivers canonical CAS winner before completing', async () => {
  const {deps,repo,state}=fixture();
  repo.updateStatus.mockImplementationOnce(() => { state.current = {...state.current,status:'cancelled'}; return Promise.resolve(); });
  await new RemoteTaskRecoveryWorker(deps,workerOptions).tick();
  expect(deps.remote.getTaskStatus).toHaveBeenCalledWith('java','session','tenant',{onNotFound:'throw'});
  expect(repo.updateStatus).toHaveBeenCalledWith('local','completed',undefined,undefined);
  expect(deps.onTerminal).toHaveBeenCalledWith(expect.objectContaining({status:'cancelled'}),'tenant',undefined);
  expect(deps.queue.complete).toHaveBeenCalledTimes(1);
 });
 it.each(['running','awaiting_answer'])('defers %s',async(status)=>{
  const {deps}=fixture(); deps.remote.getTaskStatus.mockResolvedValue({id:'java',status}); await new RemoteTaskRecoveryWorker(deps).tick(); expect(deps.queue.defer).toHaveBeenCalled(); expect(deps.queue.complete).not.toHaveBeenCalled();
 });
 it('coalesces overlapping ticks and waits for active work on stop',async()=>{
  const {deps}=fixture(); let release!: () => void; const pending=new Promise<void>(resolve=>{release=resolve;}); deps.onTerminal.mockImplementation(()=>pending); const worker=new RemoteTaskRecoveryWorker(deps); const first=worker.tick(); expect(worker.tick()).toBe(first); await new Promise(resolve=>setTimeout(resolve,0)); let stopped=false; const stop=worker.stop().then(()=>{stopped=true;}); await new Promise(resolve=>setTimeout(resolve,0)); expect(stopped).toBe(false); release(); await stop; expect(deps.queue.claim).toHaveBeenCalledTimes(1);
 });
 it('defers unknown remote outcomes',async()=>{
  const {deps}=fixture(); deps.remote.getTaskStatus.mockResolvedValue(null); await new RemoteTaskRecoveryWorker(deps).tick();
  expect(deps.onTerminal).not.toHaveBeenCalled(); expect(deps.queue.complete).not.toHaveBeenCalled(); expect(deps.queue.defer).toHaveBeenCalled();
 });
 it('retains callback failures without leaking error content',async()=>{
  const {deps}=fixture(); deps.onTerminal.mockRejectedValue(new Error('secret')); await new RemoteTaskRecoveryWorker(deps).tick();
  expect(deps.queue.complete).not.toHaveBeenCalled(); expect(deps.queue.defer).toHaveBeenCalledWith(expect.anything(),'reconciliation_error');
 });
 it('does not write or project with lost lease',async()=>{const {deps,repo}=fixture();deps.queue.withOwned.mockResolvedValue(false);await new RemoteTaskRecoveryWorker(deps).tick();expect(repo.updateStatus).not.toHaveBeenCalled();expect(deps.onTerminal).not.toHaveBeenCalled();});
 it('disables all work in setup mode',async()=>{
  const {deps}=fixture(); const worker=new RemoteTaskRecoveryWorker(deps,{disabled:true}); worker.start(); await worker.tick(); await worker.stop(); expect(deps.queue.discoverTenants).not.toHaveBeenCalled();
 });

 it.each(['running','awaiting_answer'])('finalizes a lost %s task only after consecutive 404 confirmations', async (status) => {
  const {deps,repo,state}=fixture();
  state.current.status=status;
  deps.remote.getTaskStatus.mockRejectedValue(notFound());
  const worker=new RemoteTaskRecoveryWorker(deps,workerOptions);

  await worker.tick();
  expect(repo.updateStatus).not.toHaveBeenCalled();
  expect(deps.queue.defer).toHaveBeenLastCalledWith(expect.anything(),'remote_task_not_found_unconfirmed');
  expect(deps.queue.complete).not.toHaveBeenCalled();

  await worker.tick();
  expect(repo.updateStatus).toHaveBeenCalledWith('local','failed',undefined,'Remote agent task is no longer available in the agent engine. Please rerun the task.');
  expect(deps.onTerminal).toHaveBeenCalledWith(expect.objectContaining({status:'failed'}),'tenant',undefined);
  expect(deps.queue.complete).toHaveBeenCalledTimes(1);
 });

 it('does not fail a recently created task during the creation grace period',async()=>{
  const {deps,repo,state}=fixture();
  state.current.createdAt='2026-01-01T00:09:59.500Z';
  deps.remote.getTaskStatus.mockRejectedValue(notFound());
  const worker=new RemoteTaskRecoveryWorker(deps,workerOptions);
  await worker.tick(); await worker.tick();
  expect(repo.updateStatus).not.toHaveBeenCalled();
  expect(deps.queue.defer).toHaveBeenLastCalledWith(expect.anything(),'remote_task_not_found_grace');
  expect(deps.queue.complete).not.toHaveBeenCalled();
 });

 it('does not infer task loss without a trustworthy creation timestamp',async()=>{
  const {deps,repo,state}=fixture();
  state.current.createdAt='invalid';
  deps.remote.getTaskStatus.mockRejectedValue(notFound());
  await new RemoteTaskRecoveryWorker(deps,workerOptions).tick();
  expect(repo.updateStatus).not.toHaveBeenCalled();
  expect(deps.queue.defer).toHaveBeenCalledWith(expect.anything(),'remote_task_not_found_age_unknown');
 });

 it.each([
  ['network failure',new Error('connect ECONNREFUSED')],
  ['server failure',new AgentEngineError(undefined,'HTTP 500',{responseStatus:500})],
 ])('keeps retrying and resets confirmations after a %s',async(_name,error)=>{
  const {deps,repo}=fixture();
  deps.remote.getTaskStatus.mockRejectedValueOnce(notFound()).mockRejectedValueOnce(error).mockRejectedValueOnce(notFound());
  const worker=new RemoteTaskRecoveryWorker(deps,workerOptions);
  await worker.tick(); await worker.tick(); await worker.tick();
  expect(repo.updateStatus).not.toHaveBeenCalled();
  expect(deps.queue.defer).toHaveBeenNthCalledWith(2,expect.anything(),'reconciliation_error');
  expect(deps.queue.defer).toHaveBeenLastCalledWith(expect.anything(),'remote_task_not_found_unconfirmed');
  expect(deps.queue.complete).not.toHaveBeenCalled();
 });

 it('resets 404 confirmations when Java reports the task alive',async()=>{
  const {deps,repo}=fixture();
  deps.remote.getTaskStatus.mockRejectedValueOnce(notFound()).mockResolvedValueOnce({id:'java',status:'running'}).mockRejectedValueOnce(notFound());
  const worker=new RemoteTaskRecoveryWorker(deps,workerOptions);
  await worker.tick(); await worker.tick(); await worker.tick();
  expect(repo.updateStatus).not.toHaveBeenCalled();
  expect(deps.queue.defer).toHaveBeenNthCalledWith(2,expect.anything(),'remote_nonterminal_or_unknown');
  expect(deps.queue.defer).toHaveBeenLastCalledWith(expect.anything(),'remote_task_not_found_unconfirmed');
 });

 it('does not write or project a confirmed loss when the recovery lease is lost',async()=>{
  const {deps,repo}=fixture();
  deps.remote.getTaskStatus.mockRejectedValue(notFound());
  deps.queue.withOwned.mockResolvedValue(false);
  const worker=new RemoteTaskRecoveryWorker(deps,workerOptions);
  await worker.tick(); await worker.tick();
  expect(repo.updateStatus).not.toHaveBeenCalled();
  expect(deps.onTerminal).not.toHaveBeenCalled();
  expect(deps.queue.complete).not.toHaveBeenCalled();
 });

 it('rejects a stale 404 after the canonical engine identity changes',async()=>{
  const {deps,repo,state}=fixture();
  deps.remote.getTaskStatus.mockRejectedValue(notFound());
  deps.queue.withOwned.mockImplementation(async (_claim,action) => {
   state.current.engineTaskId='java-rebinded';
   await action();
   return true;
  });
  const worker=new RemoteTaskRecoveryWorker(deps,workerOptions);
  await worker.tick(); await worker.tick();
  expect(repo.updateStatus).not.toHaveBeenCalled();
  expect(deps.onTerminal).not.toHaveBeenCalled();
  expect(deps.queue.complete).not.toHaveBeenCalled();
  expect(deps.queue.defer).toHaveBeenLastCalledWith(expect.anything(),'reconciliation_error');
 });
});
