import {it,expect} from 'vitest';
import pg from 'pg';
import {migration} from '../src/store/pg-migrations/057_remote_task_recovery.js';
import {RemoteTaskRecoveryRepo} from '../src/store/repos/remote-task-recovery.js';
import {projectRemoteTerminal} from '../src/services/agent/engine/remote-terminal-projection.js';
import {taskEventBuffer} from '../src/services/agent/task-event-buffer.js';
import {PgAgentTaskRepo} from '../src/store/repos/agent-task.js';
it.skipIf(!process.env.R01_PG_PORT)('real PG recovery and projection',async()=>{
 const pool=new pg.Pool({host:'127.0.0.1',port:Number(process.env.R01_PG_PORT),user:'postgres',password:'synthetic_r01_only',database:'session_delete_test'});
 try {
 await pool.query(`CREATE TABLE sessions(id text primary key,tenant_id text,updated_at timestamptz); CREATE TABLE agent_tasks(id text primary key,tenant_id text,session_id text,engine_task_id text,status text,output jsonb,error text); CREATE TABLE session_deletion_tombstones(session_id text); CREATE TABLE messages(session_id text,role text,content text,metadata jsonb);`);
 await pool.query(migration.sql);
 await pool.query(`ALTER TABLE agent_tasks ADD COLUMN completed_at timestamptz; CREATE ROLE recovery_review NOLOGIN; GRANT USAGE ON SCHEMA public TO recovery_review; GRANT SELECT,INSERT,UPDATE,DELETE ON ALL TABLES IN SCHEMA public TO recovery_review;`);
 await pool.query(`INSERT INTO sessions VALUES('s','a',now()); INSERT INTO agent_tasks VALUES('t','a','s','remote','running',null,null),('b','b',null,'rb','running',null,null);`);
 const repo=new RemoteTaskRecoveryRepo(pool); await repo.bootstrap(); await repo.bootstrap();
 const scoped=await pool.connect(); try { await scoped.query('BEGIN'); await scoped.query('SET LOCAL ROLE recovery_review'); await scoped.query("SELECT set_config('app.current_org','a',true)"); expect((await scoped.query('SELECT task_id FROM remote_task_recovery')).rows).toEqual([{task_id:'t'}]); await scoped.query('ROLLBACK'); } finally {scoped.release();}
 expect((await pool.query('SELECT count(*)::int n FROM remote_task_recovery')).rows[0].n).toBe(2);
 const [x,y]=await Promise.all([repo.claim('a','one'),repo.claim('a','two')]); expect(x.length+y.length).toBe(1);
 const claim=[...x,...y][0]; expect(claim.task_id).toBe('t');
 let ran=false; expect(await repo.withOwned({...claim,attempts:claim.attempts+1},async()=>{ran=true})).toBe(false); expect(ran).toBe(false);
 const bc=(await repo.claim('b','bowner'))[0];
 await pool.query("UPDATE remote_task_recovery SET lease_until=now()-interval '1 second' WHERE task_id='b'");
 expect(await repo.withOwned(bc,async()=>{ran=true})).toBe(false); expect(ran).toBe(false);
 const fresh=(await repo.claim('b','bnew'))[0];
 expect(await repo.withOwned(fresh,async()=>{ expect(await repo.claim('b','competing')).toEqual([]); })).toBe(true);
 expect(await repo.complete({...claim,lease_owner:'wrong'})).toBe(false);
 expect(await repo.defer(claim,'retry')).toBe(true); expect(await repo.claim('a','three')).toEqual([]);
 const tasks=new PgAgentTaskRepo(pool);
 await Promise.all([tasks.updateStatus('t','completed',{output:'winner'}),tasks.updateStatus('t','cancelled',undefined,'cancelled')]);
 const winner=(await pool.query("SELECT status,output,error,completed_at FROM agent_tasks WHERE id='t'")).rows[0];
 await tasks.updateStatus('t','running'); await tasks.updateStatus('t','failed',{output:'loser'},'loser');
 expect((await pool.query("SELECT status,output,error,completed_at FROM agent_tasks WHERE id='t'")).rows[0]).toEqual(winner);
 await pool.query(`UPDATE agent_tasks SET status='completed',output='{"output":"done"}' WHERE id='t'; INSERT INTO messages VALUES('s','assistant','old','{"taskId":"t","draft":true,"toolCalls":[{"status":"running"},{"status":"completed"}],"events":[{"status":"pending"}]}');`);
 await projectRemoteTerminal(pool,{id:'t',sessionId:'s',status:'completed'},'a'); await projectRemoteTerminal(pool,{id:'t',sessionId:'s',status:'completed'},'a');
 const m=(await pool.query('SELECT * FROM messages')).rows[0]; expect(m.content).toBe('done'); expect(m.metadata.toolCalls.map((v:any)=>v.status)).toEqual(['unavailable','completed']); expect(m.metadata.events[0].status).toBe('unavailable'); expect(taskEventBuffer.getEvents('t').length).toBe(1);
 await pool.query("UPDATE remote_task_recovery SET next_attempt_at=now(),lease_until=NULL WHERE task_id='t'");
 const deletionClaim=(await repo.claim('a','delete-race'))[0];
 // Recovery owns its transaction first; deletion must wait and then finish.
 let entered!:()=>void, release!:()=>void;
 const enteredP=new Promise<void>(r=>{entered=r;}); const releaseP=new Promise<void>(r=>{release=r;});
 const projectingFirst=repo.withOwned(deletionClaim,async client=>{
  await client.query("SET LOCAL statement_timeout='3s'"); entered(); await releaseP;
  await projectRemoteTerminal(pool,{id:'t',sessionId:'s',status:'completed'},'a',client);
 });
 await enteredP;
 const competingDelete=await pool.connect();
 await competingDelete.query('BEGIN'); await competingDelete.query("SET LOCAL statement_timeout='3s'");
 const waitingDelete=competingDelete.query("SELECT pg_advisory_xact_lock(hashtextextended('da.session:' || 's',0))").then(()=>competingDelete.query("DELETE FROM sessions WHERE id='s'"));
 release(); expect(await projectingFirst).toBe(true); await waitingDelete; await competingDelete.query('ROLLBACK'); competingDelete.release();
 const deleting=await pool.connect();
 try {
 await deleting.query('BEGIN'); await deleting.query("SET LOCAL statement_timeout='3s'");
 await deleting.query("SELECT pg_advisory_xact_lock(hashtextextended('da.session:' || 's',0))");
 const projecting=repo.withOwned(deletionClaim,async client=>{ await client.query("SET LOCAL statement_timeout='3s'"); await projectRemoteTerminal(pool,{id:'t',sessionId:'s',status:'completed'},'a',client); });
 await deleting.query("DELETE FROM sessions WHERE id='s'"); await deleting.query('COMMIT');
 const result=await projecting; expect(result).toBe(false);
 expect((await pool.query("SELECT * FROM remote_task_recovery WHERE task_id='t'")).rowCount).toBe(0);
 } finally {await deleting.query('ROLLBACK'); deleting.release();}
 await pool.query(`DELETE FROM sessions WHERE id='s'`); expect((await pool.query("SELECT * FROM remote_task_recovery WHERE task_id='t'")).rowCount).toBe(0);
 } finally {taskEventBuffer.destroy(); await pool.end();}
},20000);
