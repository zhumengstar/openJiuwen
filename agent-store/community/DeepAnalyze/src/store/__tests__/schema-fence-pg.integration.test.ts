import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { randomUUID } from 'node:crypto';
import pg from 'pg';
import { migration } from '../pg-migrations/055_session_deletion_barrier.js';
import { DELETION_FENCE_SQL } from '../schema-fence.js';
describe.skipIf(!process.env.SESSION_DELETE_PG_PORT)('055 deployment admission catalog',()=>{
 let pool:pg.Pool; const schema='f13_'+randomUUID().replaceAll('-','');
 beforeAll(async()=>{
  if(!process.env.SESSION_DELETE_PG_PASSWORD)throw Error('Synthetic credential required');
  pool=new pg.Pool({host:'127.0.0.1',port:Number(process.env.SESSION_DELETE_PG_PORT),user:'postgres',password:process.env.SESSION_DELETE_PG_PASSWORD,database:'session_delete_test',options:`-c search_path=${schema} -c app.current_org=*`});
  await pool.query(`CREATE SCHEMA ${schema}; CREATE TABLE _pg_migrations(version INTEGER PRIMARY KEY);
      CREATE TABLE sessions(id TEXT PRIMARY KEY,tenant_id TEXT NOT NULL);
      CREATE TABLE messages(id TEXT PRIMARY KEY,session_id TEXT NOT NULL,content TEXT);
      CREATE TABLE agent_tasks(id TEXT PRIMARY KEY,session_id TEXT,tenant_id TEXT,engine_task_id TEXT,status TEXT);
      CREATE TABLE workflows(id TEXT PRIMARY KEY,session_id TEXT NOT NULL);
      CREATE TABLE workflow_logs(id TEXT PRIMARY KEY,workflow_id TEXT NOT NULL);
      CREATE TABLE session_memory(id TEXT PRIMARY KEY,session_id TEXT NOT NULL,content TEXT);
      CREATE TABLE reports(id TEXT PRIMARY KEY,session_id TEXT NOT NULL,tenant_id TEXT);
      CREATE TABLE report_references(id TEXT PRIMARY KEY,report_id TEXT REFERENCES reports(id) ON DELETE CASCADE);
      CREATE TABLE agent_todos(k TEXT PRIMARY KEY,v TEXT);
`);
 });
 afterAll(async()=>{if(pool){await pool.query(`DROP SCHEMA ${schema} CASCADE`);await pool.end();}});
 const ready=async()=> (await pool.query('SELECT ('+DELETION_FENCE_SQL+') AS ready')).rows[0].ready;
 it('blocks absent 055, admits real migration, rejects disabled trigger or weakened RLS',async()=>{
  expect(await ready()).toBe(false);
  await pool.query(migration.sql); expect(await ready()).toBe(false);
  await pool.query('INSERT INTO _pg_migrations VALUES(55)'); expect(await ready()).toBe(true);
  await pool.query('ALTER TABLE messages DISABLE TRIGGER session_write_fence');expect(await ready()).toBe(false);
  await pool.query('ALTER TABLE messages ENABLE TRIGGER session_write_fence');expect(await ready()).toBe(true);
  await pool.query('ALTER TABLE session_child_bindings NO FORCE ROW LEVEL SECURITY');expect(await ready()).toBe(false);
  await pool.query('ALTER TABLE session_child_bindings FORCE ROW LEVEL SECURITY');expect(await ready()).toBe(true);
 });
});
