import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
const m = vi.hoisted(() => ({
  due:vi.fn(), report:vi.fn(), renew:vi.fn(), request:vi.fn(), engine:vi.fn(), repos:vi.fn(),
  rows:new Map<string, any>(), update:vi.fn(), pending:vi.fn(), release:vi.fn(),
}));
vi.mock("../../../core/config.js",()=>({DEEPANALYZE_CONFIG:{toolPlatformUrl:"http://localhost:8080",cronTenantIds:["tenant-a"],agent:{engineTimeoutMs:2000}}}));
vi.mock("../platform-pull.js",()=>({fetchDuePlatformCronJobs:m.due,reportPlatformCronJobResult:m.report,renewPlatformCronClaim:m.renew,platformCronRequest:m.request}));
vi.mock("../../agent/engine/agent-engine-factory.js",()=>({getAgentEngine:m.engine}));
vi.mock("../../../store/repos/index.js",()=>({getRepos:m.repos}));
vi.mock("../execution-journal.js",()=>({CronExecutionJournal:class {
  async pending(){return m.pending();}
  async acquire(job:any,tenant:string){
    let row=m.rows.get(job.occurrenceId);
    if(!row){row={occurrence_id:job.occurrenceId,job_id:job.id,tenant_id:tenant,stage:"prepared",result:null,worker_token:"worker-a"};m.rows.set(job.occurrenceId,row);}
    return row;
  }
  async update(row:any,fields:any){
    m.update(row,fields);
    if(fields.stage)row.stage=fields.stage;if(fields.taskId)row.task_id=fields.taskId;if(fields.sessionId)row.session_id=fields.sessionId;
    if(fields.result)row.result=fields.result;if(fields.reported)row.reported=true;
  }
  async heartbeat(){} async release(){await m.release();}
  async message(row:any,role:string,text:string,metadata:any){await (await m.repos()).message.create(row.session_id,role,text,metadata);}
}}));
const job=()=>({id:"job-a",name:"synthetic",message:"synthetic prompt",tenantId:"tenant-a",sessionId:"session-a",agentType:"general",occurrenceId:"occ-a",claimToken:"claim-a",expiresAt:new Date(Date.now()+120000).toISOString()});
async function* stream(events:any[],result:any){for(const e of events)yield e;return result;}
describe("durable platform-only cron bridge",()=>{
  let scheduler:any;let engine:any;let repos:any;
  beforeEach(async()=>{
    vi.clearAllMocks();m.rows.clear();m.pending.mockResolvedValue([]);m.due.mockResolvedValue([]);m.renew.mockResolvedValue(undefined);m.report.mockResolvedValue(undefined);m.request.mockResolvedValue({});m.release.mockResolvedValue(undefined);
    repos={message:{create:vi.fn(async()=>({id:"message-a"}))},forTenant:vi.fn()};
    const scoped={knowledgeBase:{get:vi.fn(async()=>({id:"kb-a"}))},session:{get:vi.fn(async()=>({id:"session-a"})),create:vi.fn(async()=>({id:"session-new"}))},agentTask:{listBySession:vi.fn(async()=>[]),get:vi.fn(async()=>({engineTaskId:"java-a"}))}};
    repos.forTenant.mockReturnValue(scoped);m.repos.mockResolvedValue(repos);
    engine={runSingleGenerator:vi.fn(()=>stream([{type:"start",taskId:"task-a"}],{taskId:"task-a",status:"completed",output:"done"})),getTaskStatus:vi.fn(),resolveUserAnswer:vi.fn(async()=>true),cancel:vi.fn(async()=>true)};
    m.engine.mockResolvedValue(engine);const {CronScheduler}=await import("../scheduler.js");scheduler=new CronScheduler();
  });
  afterEach(()=>{scheduler.stop();vi.useRealTimers();});
  it("persists submission intent and result outbox before sending the result",async()=>{
    await scheduler.executePlatformJob(job(),"tenant-a");
    expect(engine.runSingleGenerator).toHaveBeenCalledWith(expect.objectContaining({taskId:expect.any(String),tenantId:"tenant-a"}));
    expect(m.update.mock.calls.findIndex(([,f])=>f.stage==="submitting")).toBeLessThan(m.update.mock.calls.findIndex(([,f])=>f.stage==="running"));
    expect(m.rows.get("occ-a").result).toEqual({state:"succeeded",output:"done"});
    expect(m.report).toHaveBeenCalledWith("http://localhost:8080","job-a","tenant-a",{state:"succeeded",output:"done"},expect.objectContaining({occurrenceId:"occ-a",claimToken:"claim-a"}));
    expect(repos.message.create).toHaveBeenCalledTimes(2);
  });
  it("result HTTP loss replays only the durable result, not Java execution",async()=>{
    m.report.mockRejectedValueOnce(new Error("synthetic network"));
    await expect(scheduler.executePlatformJob(job(),"tenant-a")).rejects.toThrow("synthetic network");
    m.renew.mockRejectedValue(Object.assign(new Error("already completed"),{status:409}));
    await scheduler.executePlatformJob(job(),"tenant-a");
    expect(engine.runSingleGenerator).toHaveBeenCalledTimes(1);expect(m.report).toHaveBeenCalledTimes(2);expect(m.renew).toHaveBeenCalledTimes(1);
    expect(m.rows.get("occ-a").reported).toBe(true);
  });
  it("release DB failure clears local slots and a later tick can claim more work",async()=>{
    m.release.mockRejectedValueOnce(new Error("synthetic database unavailable"));
    await scheduler.executePlatformJob(job(),"tenant-a");
    expect(scheduler.activeJobs.size).toBe(0);expect(scheduler.activeJobIds.size).toBe(0);
    m.due.mockClear();
    await scheduler.tick();
    expect(m.due).toHaveBeenCalledWith("http://localhost:8080","tenant-a",3);
  });
  it("ambiguous submission is visible unknown and is never resubmitted",async()=>{
    engine.runSingleGenerator=vi.fn(async function*(){throw new Error("connection lost before identity");});
    await scheduler.executePlatformJob(job(),"tenant-a");
    expect(m.rows.get("occ-a").stage).toBe("unknown");expect(m.report).not.toHaveBeenCalled();
    repos.forTenant().agentTask.get.mockResolvedValue(undefined);
    await scheduler.executePlatformJob(job(),"tenant-a");
    expect(engine.runSingleGenerator).toHaveBeenCalledTimes(1);expect(m.report).not.toHaveBeenCalled();
  });
  it("mapped remote task is queried after restart, without a second submit",async()=>{
    m.rows.set("occ-a",{stage:"running",task_id:"task-a",session_id:"session-a",tenant_id:"tenant-a",result:null});
    engine.getTaskStatus.mockResolvedValue({status:"completed",output:"recovered"});
    await scheduler.executePlatformJob(job(),"tenant-a");
    expect(engine.runSingleGenerator).not.toHaveBeenCalled();expect(engine.getTaskStatus).toHaveBeenCalledWith("task-a","session-a","tenant-a");
    expect(m.report).toHaveBeenCalledWith(expect.any(String),"job-a","tenant-a",{state:"succeeded",output:"recovered"},expect.any(Object));
  });
  it("busy sessions defer before submission; awaiting_answer also owns the session",async()=>{
    repos.forTenant().agentTask.listBySession.mockResolvedValue([{status:"awaiting_answer"}]);
    await scheduler.executePlatformJob(job(),"tenant-a");
    expect(engine.runSingleGenerator).not.toHaveBeenCalled();
    expect(m.report).toHaveBeenCalledWith(expect.any(String),"job-a","tenant-a",{state:"pending",reason:"Session session-a is busy"},expect.any(Object));
  });
  it("rejects foreign session and KB before any message or Java call",async()=>{
    repos.forTenant().session.get.mockResolvedValue(undefined);
    await scheduler.executePlatformJob(job(),"tenant-a");
    expect(repos.message.create).not.toHaveBeenCalled();expect(engine.runSingleGenerator).not.toHaveBeenCalled();
    expect(m.rows.get("occ-a").result.state).toBe("failed");
    m.rows.clear();repos.forTenant().session.get.mockResolvedValue({id:"session-a"});repos.forTenant().knowledgeBase.get.mockResolvedValue(undefined);
    await scheduler.executePlatformJob({...job(),kbId:"foreign-kb"},"tenant-a");
    expect(engine.runSingleGenerator).not.toHaveBeenCalled();
  });
  it("unattended questions keep tool-call identity and wait for real continuation",async()=>{
    vi.useFakeTimers();engine.runSingleGenerator=vi.fn(()=>stream([{type:"ask_user",taskId:"task-a",toolCallId:"tool-a",question:"synthetic?"}],{taskId:"task-a",status:"awaiting_answer",output:""}));
    engine.getTaskStatus.mockResolvedValueOnce({status:"running"}).mockResolvedValue({status:"completed",output:"continued"});
    const work=scheduler.executePlatformJob(job(),"tenant-a");await vi.advanceTimersByTimeAsync(500);await work;
    expect(engine.resolveUserAnswer).toHaveBeenCalledWith("task-a",expect.stringContaining("synthetic?"),"session-a","tenant-a","tool-a");
    expect(m.rows.get("occ-a").result).toEqual({state:"succeeded",output:"continued"});
  });
  it.each(["failed","cancelled","completed"])("does not report empty %s output as success",async(status)=>{
    engine.runSingleGenerator=vi.fn(()=>stream([],{taskId:"task-a",status,output:""}));
    await scheduler.executePlatformJob(job(),"tenant-a");
    expect(m.rows.get("occ-a").result.state).toBe("failed");
  });
  it("missing platform URL disables the clock and never polls local DB",async()=>{
    scheduler.platformUrl="";await scheduler.tick();expect(m.due).not.toHaveBeenCalled();expect(m.pending).not.toHaveBeenCalled();
  });
  it("manual run executes Java through the local job contract without a platform run endpoint",async()=>{
    scheduler.service={getJob:vi.fn(async()=>job()),markCompleted:vi.fn(async()=>undefined),markFailed:vi.fn(async()=>undefined)};
    await scheduler.executeJob("job-a",undefined,"tenant-a");
    expect(m.request).not.toHaveBeenCalled();
    expect(scheduler.service.getJob).toHaveBeenCalledWith("job-a","tenant-a");
    expect(engine.runSingleGenerator).toHaveBeenCalledWith(expect.objectContaining({tenantId:"tenant-a"}));
    expect(repos.message.create).toHaveBeenCalledTimes(2);
    expect(scheduler.service.markCompleted).toHaveBeenCalledWith("job-a","tenant-a");
    expect(scheduler.service.markFailed).not.toHaveBeenCalled();
  });
  it("does not claim surplus work when all process slots are occupied",async()=>{
    scheduler.activeJobs=new Set(["a","b","c"]);await scheduler.pullTick();expect(m.due).not.toHaveBeenCalled();
  });
});
