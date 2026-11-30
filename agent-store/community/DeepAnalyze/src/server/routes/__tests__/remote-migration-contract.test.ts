import { beforeEach, describe, expect, it, vi } from 'vitest';
import { createAgentRoutes } from '../agents.js';
import type { AgentEngine } from '../../../services/agent/engine/agent-engine.js';

const fixtures = vi.hoisted(() => ({
  session: { get: vi.fn(), updateTitle: vi.fn(), updateKbScope: vi.fn() },
  message: { create: vi.fn(), updateContent: vi.fn() },
  agentTask: { get: vi.fn() },
  agentTeam: { get: vi.fn() },
}));
const terminalProjection = vi.hoisted(() => vi.fn());
vi.mock('../../../store/repos/index.js', () => ({ getRepos: async () => ({ ...fixtures, forTenant: () => fixtures }) }));
vi.mock('../../../store/pg.js', () => ({ getPool: vi.fn().mockResolvedValue({}) }));
vi.mock('../../../services/agent/engine/remote-terminal-projection.js', () => ({ projectRemoteTerminal: terminalProjection }));

describe('remote migration API and presentation contract', () => {
  beforeEach(() => {
    vi.clearAllMocks();
    fixtures.session.get.mockResolvedValue({ id: 'synthetic-session', title: 'synthetic session' });
    fixtures.message.create.mockResolvedValue({ id: 'synthetic-message' });
    fixtures.message.updateContent.mockResolvedValue(undefined);
    fixtures.agentTask.get.mockResolvedValue(undefined);
    fixtures.agentTeam.get.mockResolvedValue({ id: 'synthetic-team', isActive: true });
    terminalProjection.mockResolvedValue(undefined);
  });
  const request = (data:unknown) => ({ method:'POST', headers:{'Content-Type':'application/json'}, body:JSON.stringify(data) });
  const result = { taskId:'synthetic-task', status:'completed', output:'synthetic completed', toolCallsCount:0, turnsUsed:1, usage:{inputTokens:1,outputTokens:1} };

  it('passes execution references through the synchronous API while keeping the authenticated tenant', async () => {
    const runSingle = vi.fn().mockResolvedValue(result);
    const response = await createAgentRoutes({runSingle} as unknown as AgentEngine).request('/run', request({ sessionId:'synthetic-session', input:'test', teamId:'team', settingsRef:'settings-ref', sessionMemoryRef:'memory-ref', tenantId:'spoofed' }));
    expect(response.status).toBe(200);
    expect(runSingle).toHaveBeenCalledWith(expect.objectContaining({teamId:'team',settingsRef:'settings-ref',sessionMemoryRef:'memory-ref',tenantId:'default-user'}));
  });

  it('persists flat push cards and true tool failures through the streaming API', async () => {
    const runSingle = vi.fn().mockImplementation(async options => {
      options.onEvent({type:'tool_call',taskId:options.taskId,turn:1,toolName:'synthetic-tool',id:'synthetic-call',input:{}});
      options.onEvent({type:'tool_result',taskId:options.taskId,turn:1,toolName:'synthetic-tool',id:'synthetic-call',result:{error:'synthetic failure'}});
      options.onEvent({type:'push_content',taskId:options.taskId,pushType:'markdown',title:'synthetic card',data:'synthetic card content'});
      options.onEvent({type:'workflow_start',workflowId:'synthetic-workflow',mode:'single',goal:'synthetic goal'});
      return {...result,taskId:options.taskId};
    });
    const response = await createAgentRoutes({runSingle} as unknown as AgentEngine).request('/run-stream',request({sessionId:'synthetic-session',input:'test',teamId:'team'}));
    const body=await response.text();
    expect(body).toContain('"status":"error"'); expect(body).toContain('event: workflow_event');
    expect(body).toContain('synthetic card content');
    const saved=fixtures.message.updateContent.mock.calls.at(-1)![2];
    expect(saved.pushedContents).toEqual([expect.objectContaining({type:'markdown',data:'synthetic card content'})]);
    expect(saved.toolCalls[0].status).toBe('error');
    expect(runSingle.mock.calls[0][0].teamId).toBe('team');
  });

  it('requires an active team and forwards its identity to the coordinated run', async () => {
    const runCoordinated = vi.fn().mockResolvedValue({
      taskId: 'synthetic-parent',
      subTasks: [],
      synthesis: 'synthetic synthesis',
      status: 'completed',
      totalUsage: { inputTokens: 1, outputTokens: 1 },
    });
    const engine = { runCoordinated } as unknown as AgentEngine;

    const accepted = await createAgentRoutes(engine).request('/run-coordinated', request({
      sessionId: 'synthetic-session',
      input: 'test',
      teamId: 'synthetic-team',
    }));
    expect(accepted.status).toBe(200);
    expect(await accepted.json()).toEqual({ taskId: 'synthetic-parent', status: 'running' });
    expect(fixtures.agentTeam.get).toHaveBeenCalledWith('synthetic-team');
    expect(runCoordinated).toHaveBeenCalledWith('test', expect.objectContaining({
      sessionId: 'synthetic-session',
      teamId: 'synthetic-team',
      tenantId: 'default-user',
    }));

    fixtures.agentTeam.get.mockResolvedValueOnce(undefined);
    const rejected = await createAgentRoutes(engine).request('/run-coordinated', request({
      sessionId: 'synthetic-session',
      input: 'test',
      teamId: 'missing-team',
    }));
    expect(rejected.status).toBe(404);
  });

  it('retains pending permission tool state when a run pauses for an answer', async () => {
    const runSingle=vi.fn().mockImplementation(async options => {
      options.onEvent({type:'tool_call',taskId:options.taskId,turn:1,toolName:'synthetic-tool',id:'pending-call',input:{}});
      options.onEvent({type:'ask_user',taskId:options.taskId,kind:'permission_confirm',toolName:'synthetic-tool',toolCallId:'pending-call',question:'Synthetic permission?',options:[{label:'Allow'}]});
      return {...result,taskId:options.taskId,status:'awaiting_answer',output:'',question:'Synthetic permission?'};
    });
    const response=await createAgentRoutes({runSingle} as unknown as AgentEngine).request('/run-stream',request({sessionId:'synthetic-session',input:'test'}));
    const body=await response.text(); expect(body).toContain('"kind":"permission_confirm"'); expect(body).toContain('"toolCallId":"pending-call"');
    const saved=fixtures.message.updateContent.mock.calls.at(-1)![2];
    expect(saved.toolCalls[0].status).toBe('running');
    expect(body).toContain('"status":"awaiting_answer"');
  });

  it('projects the persisted cancellation instead of saving a late remote completion', async () => {
    fixtures.agentTask.get.mockImplementation(async (taskId: string) => ({
      id: taskId,
      sessionId: 'synthetic-session',
      tenantId: 'default-user',
      status: 'cancelled',
      output: 'cancelled by user',
    }));
    const runSingle = vi.fn().mockImplementation(async options => ({
      ...result,
      taskId: options.taskId,
      status: 'completed',
      output: 'late remote completion',
    }));

    const response = await createAgentRoutes({ runSingle } as unknown as AgentEngine)
      .request('/run-stream', request({ sessionId: 'synthetic-session', input: 'test' }));
    const body = await response.text();

    const canonical = fixtures.agentTask.get.mock.results[0]?.value;
    await expect(canonical).resolves.toEqual(expect.objectContaining({ status: 'cancelled' }));
    expect(terminalProjection).toHaveBeenCalledWith(
      {},
      expect.objectContaining({ status: 'cancelled', output: 'cancelled by user' }),
      'default-user',
    );
    expect(body).toContain('"status":"cancelled"');
    expect(body).toContain('"output":"cancelled by user"');
    expect(body).not.toContain('late remote completion');
    expect(fixtures.message.updateContent).not.toHaveBeenCalled();
  });

  it.each([
    ['Tool execution error: validate data with schema failed',undefined],
    [{isError:true,content:[{text:'synthetic MCP failure'}]},undefined],
    ['opaque wire result','failed'],
  ])('keeps wire and authoritative tool failures in live frames and history: %j', async (output,finalStatus) => {
    const runSingle=vi.fn().mockImplementation(async options=>{
      options.onEvent({type:'tool_call',taskId:options.taskId,turn:1,toolName:'synthetic-tool',id:'call',input:{}});
      options.onEvent({type:'tool_result',taskId:options.taskId,turn:1,toolName:'synthetic-tool',id:'call',result:output});
      return {...result,taskId:options.taskId,...(finalStatus?{toolCalls:[{id:'call',toolName:'synthetic-tool',input:{},output:'authoritative failure',status:finalStatus}]}:{})};
    });
    const response=await createAgentRoutes({runSingle} as unknown as AgentEngine).request('/run-stream',request({sessionId:'synthetic-session',input:'test'}));
    const body=await response.text();expect(body).toContain('"status":"error"');
    const saved=fixtures.message.updateContent.mock.calls.at(-1)![2];expect(saved.toolCalls[0].status).toBe('error');
    expect(saved.events.find((event:any)=>event.type==='tool_call').status).toBe('error');
  });

  it('does not assign a partial final result to an older same-name same-input completed call',async()=>{
    const runSingle=vi.fn().mockImplementation(async options=>{
      options.onEvent({type:'tool_call',taskId:options.taskId,turn:1,toolName:'same-tool',id:'previous',input:{}});
      options.onEvent({type:'tool_result',taskId:options.taskId,turn:1,toolName:'same-tool',id:'previous',result:'previous success'});
      options.onEvent({type:'tool_call',taskId:options.taskId,turn:2,toolName:'same-tool',id:'current',input:{}});
      return {...result,taskId:options.taskId,toolCalls:[{id:'current',toolName:'same-tool',input:{},status:'failed',output:'authoritative current failure'}]};
    });
    const response=await createAgentRoutes({runSingle} as unknown as AgentEngine).request('/run-stream',request({sessionId:'synthetic-session',input:'test'}));await response.text();
    const saved=fixtures.message.updateContent.mock.calls.at(-1)![2];
    expect(saved.toolCalls.find((call:any)=>call.id==='previous').status).toBe('completed');expect(saved.toolCalls.find((call:any)=>call.id==='current').status).toBe('error');
    expect(saved.events.find((event:any)=>event.type==='tool_call'&&event.meta.toolCallId==='previous').status).toBe('complete');expect(saved.events.find((event:any)=>event.type==='tool_call'&&event.meta.toolCallId==='current').status).toBe('error');
  });
});
