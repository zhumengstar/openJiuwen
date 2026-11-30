import { beforeEach, describe, expect, it, vi } from 'vitest';
import { sessionRoutes } from '../sessions.js';

const fixture=vi.hoisted(()=>({query:vi.fn(),cleanup:vi.fn(),transactions:vi.fn(),kbQuery:vi.fn(),cancel:vi.fn(),active:[] as string[],failChild:false,commits:0,rollbacks:0}));
vi.mock('../../../store/repos/index.js',()=>({getRepos:async()=>({forTenant:()=>({knowledgeBase:{delete:vi.fn()}})})}));
vi.mock('../../../store/pg.js',()=>({getPool:async()=>({query:fixture.kbQuery}),transaction:fixture.transactions}));
vi.mock('../../../services/agent/tool-result-storage.js',()=>({cleanupSessionToolResults:fixture.cleanup}));
vi.mock('../../../services/agent/engine/agent-engine-client.js',()=>({AgentEngineClient:class {cancel=fixture.cancel;}}));

describe('remote session deletion route',()=>{
  beforeEach(()=>{
    vi.clearAllMocks();fixture.failChild=false;fixture.active=[];fixture.commits=0;fixture.rollbacks=0;
    fixture.cancel.mockResolvedValue(true);
    fixture.kbQuery.mockResolvedValue({rows:[]});
    fixture.query.mockImplementation(async(sql:string,args:any[]=[])=>{
      if(sql.startsWith('SELECT id FROM sessions'))return {rows:args[0]==='synthetic-foreign'?[]:[{id:args[0]}],rowCount:args[0]==='synthetic-foreign'?0:1};
      if(sql.includes('to_regclass'))return {rows:[{present:false}],rowCount:1};
      if(sql.startsWith('SELECT DISTINCT engine_task_id'))return {rows:fixture.active.map(engine_task_id=>({engine_task_id})),rowCount:fixture.active.length};
      if(sql.startsWith('DELETE FROM reports')&&fixture.failChild)throw new Error('synthetic child cleanup failure');
      return {rows:[],rowCount:sql.startsWith('DELETE FROM sessions')?1:0};
    });
    fixture.transactions.mockImplementation(async(fn:any)=>{try{const result=await fn({query:fixture.query});fixture.commits++;return result;}catch(error){fixture.rollbacks++;throw error;}});
  });
  it('rejects another tenant session before any destructive work or filesystem cleanup',async()=>{
    const response=await sessionRoutes.request('/synthetic-foreign',{method:'DELETE'});
    expect(response.status).toBe(404);expect(fixture.query).toHaveBeenCalledTimes(3);expect(fixture.cleanup).not.toHaveBeenCalled();expect(fixture.kbQuery).not.toHaveBeenCalled();
  });
  it('routes a batch of individual deletions through separate scoped transactions on the old Java schema',async()=>{
    const responses=await Promise.all(['synthetic-own-a','synthetic-own-b','synthetic-foreign'].map(id=>sessionRoutes.request('/'+id,{method:'DELETE'})));
    expect(responses.map(response=>response.status)).toEqual([200,200,404]);
    expect(fixture.query.mock.calls.filter(([sql])=>sql.startsWith('DELETE FROM sessions')).map(([,args])=>args)).toEqual(expect.arrayContaining([['synthetic-own-a','default-user'],['synthetic-own-b','default-user']]));
    expect(fixture.query.mock.calls.some(([sql])=>sql.startsWith('DELETE FROM agent_todos'))).toBe(false);
    expect(fixture.cleanup.mock.calls.every(([,id])=>['synthetic-own-a','synthetic-own-b'].includes(id))).toBe(true);expect(fixture.rollbacks).toBe(0);
  });
  it('returns failure and does not remove session files when the transaction fails',async()=>{
    fixture.failChild=true;fixture.active=['captured-before-rollback'];
    const response=await sessionRoutes.request('/synthetic-own',{method:'DELETE'});
    expect(response.status).toBe(500);expect(fixture.rollbacks).toBe(1);expect(fixture.commits).toBe(0);expect(fixture.cleanup).not.toHaveBeenCalled();expect(fixture.kbQuery).not.toHaveBeenCalled();
    expect(fixture.query.mock.calls.some(([sql])=>sql.startsWith('DELETE FROM sessions'))).toBe(false);
    expect(fixture.cancel).not.toHaveBeenCalled();
  });
  it('cancels the captured remote identity only after deletion committed',async()=>{
    fixture.active=['java-owned-task'];
    fixture.cancel.mockImplementation(async()=>{expect(fixture.commits).toBe(1);return true;});
    const response=await sessionRoutes.request('/synthetic-owned',{method:'DELETE'});
    expect(response.status).toBe(200);
    await vi.waitFor(()=>expect(fixture.cancel).toHaveBeenCalledWith('java-owned-task','synthetic-owned','default-user'));
  });
  it('keeps deletion successful when remote cancellation fails after commit',async()=>{
    fixture.active=['java-offline-task'];fixture.cancel.mockRejectedValue(new Error('synthetic remote offline'));
    const response=await sessionRoutes.request('/synthetic-owned',{method:'DELETE'});
    expect(response.status).toBe(200);expect(fixture.commits).toBe(1);expect(fixture.rollbacks).toBe(0);
    await vi.waitFor(()=>expect(fixture.cancel).toHaveBeenCalled());
  });
});
