/** Real HTTP ACK loss + real synthetic PG + fresh TS scheduler recovery.
 * The Java executor alone is synthetic: no business service or DB is contacted.
 */
import {beforeAll,afterAll,it,expect,vi} from "vitest";
import {createServer,type Server} from "node:http";
import {resolve} from "node:path";
import {pathToFileURL} from "node:url";
import pg from "pg";
import {migration} from "../../src/store/pg-migrations/054_cron_execution_journal.js";
const state=vi.hoisted(()=>({pool:null as unknown as pg.Pool,url:"",javaSubmits:0}));
vi.mock("../../src/store/pg.js",()=>({getPool:async()=>state.pool}));
vi.mock("../../src/core/config.js",()=>({DEEPANALYZE_CONFIG:{
  get toolPlatformUrl(){return state.url;},cronTenantIds:["tenant-a"],agent:{engineTimeoutMs:2000},
}}));
vi.mock("../../src/store/repos/index.js",()=>({getRepos:async()=>({
  forTenant:()=>({
    session:{get:async()=>({id:"session-a"})},
    agentTask:{listBySession:async()=>[],get:async()=>({engineTaskId:"java-a"})},
  }),
})}));
vi.mock("../../src/services/agent/engine/agent-engine-factory.js",()=>({getAgentEngine:async()=>({
  async *runSingleGenerator(options:{taskId:string}){
    state.javaSubmits++;
    await state.pool.query("INSERT INTO agent_tasks(id,tenant_id,engine_task_id) VALUES($1,'tenant-a','java-a')",[options.taskId]);
    yield {type:"start",taskId:options.taskId};
    return {taskId:options.taskId,status:"completed",output:"synthetic completed output"};
  },
})}));
import {CronScheduler} from "../../src/services/cron/scheduler.js";
import {CronExecutionJournal} from "../../src/services/cron/execution-journal.js";
import { randomBytes } from 'node:crypto';

const port=Number(process.env.SYNTHETIC_CRON_PG_PORT??0);
let server:Server;
let ledger:any;
let PgCronOccurrences:any;
let OccurrenceConflict:any;
let reports=0;
let renewals=0;
let dropNextAck=true;
beforeAll(async()=>{
  if(!port)return;
  const toolsRoot=process.env.CRON_TEST_TOOL_PLATFORM_ROOT;
  if(!toolsRoot)throw new Error("CRON_TEST_TOOL_PLATFORM_ROOT is required for opt-in cross-service recovery tests");
  // No sibling checkout is imported during ordinary TS-only test discovery.
  ({PgCronOccurrences,OccurrenceConflict}=await import(/* @vite-ignore */ pathToFileURL(resolve(toolsRoot,"packages/scheduler/src/occurrences.ts")).href));
  vi.stubEnv("TOOL_PLATFORM_TOKEN","");
  vi.stubEnv('TOOL_PLATFORM_DELEGATION_SECRET',randomBytes(32).toString('hex'));
  state.pool=new pg.Pool({host:"127.0.0.1",port,database:"synthetic_cron_test",user:"postgres",max:6});
  expect((await state.pool.query("SELECT current_database() AS db")).rows[0].db).toBe("synthetic_cron_test");
  await state.pool.query(migration.sql);
  await state.pool.query("CREATE TABLE IF NOT EXISTS agent_tasks(id text PRIMARY KEY,tenant_id text,engine_task_id text)");
  await state.pool.query("CREATE TABLE IF NOT EXISTS sessions(id text PRIMARY KEY,tenant_id text,updated_at timestamptz DEFAULT now())");
  await state.pool.query("CREATE TABLE IF NOT EXISTS messages(id text PRIMARY KEY,session_id text,role text,content text,metadata jsonb)");
  // This file runs after the platform integration setup in the isolated runner.
  ledger=new PgCronOccurrences({
    primary:state.pool,readOnly:state.pool,async close(){},
    async withTransaction(work){
      const client=await state.pool.connect();
      try{await client.query("BEGIN");const result=await work(client);await client.query("COMMIT");return result;}
      catch(error){await client.query("ROLLBACK");throw error;}finally{client.release();}
    },
  });
  await ledger.initialize();
  await state.pool.query("TRUNCATE cron_jobs,cron_occurrences,cron_execution_journal,agent_tasks,messages,sessions");
  await state.pool.query("INSERT INTO sessions(id,tenant_id) VALUES('session-a','tenant-a')");
  await state.pool.query("INSERT INTO cron_jobs(id,name,schedule,message,session_id,tenant_id,next_run) VALUES('job-a','synthetic','* * * * *','synthetic prompt','session-a','tenant-a',now()-interval '1 minute')");
  server=createServer(async(req,res)=>{
    const match=req.url?.match(/^\/v1\/cron\/job-a\/(renew|result)$/);
    if(!match){res.writeHead(404);res.end();return;}
    try{
      const chunks:Buffer[]=[];for await(const chunk of req)chunks.push(Buffer.from(chunk));
      const body=JSON.parse(Buffer.concat(chunks).toString("utf8"));
      expect(req.headers["x-tenant-id"]).toBe("tenant-a");
      if(match[1]==="renew"){
        renewals++;await ledger.renew("tenant-a","job-a",body);
      }else{
        reports++;
        await ledger.complete("tenant-a","job-a",body,{state:body.state,output:body.output});
        // Commit has returned: the platform is completed but the caller receives
        // an actual transport failure, not an artificial pre-commit exception.
        if(dropNextAck){dropNextAck=false;res.destroy();return;}
      }
      res.writeHead(200,{"content-type":"application/json"});res.end(JSON.stringify({ok:true}));
    }catch(error){res.writeHead(error instanceof OccurrenceConflict?409:500);res.end();}
  });
  await new Promise<void>((resolve)=>server.listen(0,"127.0.0.1",resolve));
  state.url="http://127.0.0.1:"+(server.address() as {port:number}).port;
});
afterAll(async()=>{
  if(server)await new Promise<void>((resolve)=>server.close(()=>resolve()));
  if(state.pool)await state.pool.end();
  vi.unstubAllEnvs();
});
it.skipIf(!port)("platform commit then dropped HTTP ACK converges after TS restart without renew or Java replay",async()=>{
  const claim=(await ledger.claimDue("tenant-a"))[0]!;
  const job={...claim.job,occurrenceId:claim.occurrenceId,claimToken:claim.claimToken,expiresAt:claim.expiresAt};
  const first=new CronScheduler();
  await expect((first as any).executePlatformJob(job,"tenant-a")).rejects.toThrow();
  expect((await state.pool.query("SELECT state FROM cron_occurrences")).rows[0].state).toBe("completed");
  expect((await state.pool.query("SELECT run_count FROM cron_jobs")).rows[0].run_count).toBe(1);
  expect((await state.pool.query("SELECT report_state FROM cron_execution_journal")).rows[0].report_state).toBe("pending");
  await expect(ledger.renew("tenant-a","job-a",job)).rejects.toBeInstanceOf(OccurrenceConflict);
  const pending=await new CronExecutionJournal().pending("tenant-a");
  expect(pending).toHaveLength(1);
  const restarted=new CronScheduler();
  await (restarted as any).executePlatformJob(pending[0],"tenant-a");
  expect(reports).toBe(2);expect(renewals).toBe(1);expect(state.javaSubmits).toBe(1);
  expect((await state.pool.query("SELECT run_count FROM cron_jobs")).rows[0].run_count).toBe(1);
  expect((await state.pool.query("SELECT report_state FROM cron_execution_journal")).rows[0].report_state).toBe("acknowledged");
  expect((await state.pool.query("SELECT count(*)::int AS count FROM messages WHERE role='assistant'")).rows[0].count).toBe(1);
  expect(await new CronExecutionJournal().pending("tenant-a")).toEqual([]);
});
