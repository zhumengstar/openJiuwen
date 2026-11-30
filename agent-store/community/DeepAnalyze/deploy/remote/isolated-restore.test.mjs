// Opt-in: creates only random f13-* containers/volumes; never uses business ENV/Compose.
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import { execFileSync } from 'node:child_process';
import { mkdtempSync, readFileSync, writeFileSync, rmSync, mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { sha256 } from './release.mjs';
import { verifySnapshot } from './snapshot.mjs';
test('isolated stopped PG/shared skills+media/Redis checkpoint snapshot restores coherently', {skip:process.env.F13_ISOLATED_DOCKER!=='1'}, async()=>{
  const id='f13-'+randomUUID().replaceAll('-','');
  const ownerRole='f13_owner_'+id.replaceAll('-',''),appRole='f13_app_'+id.replaceAll('-','');
  const names={pg:id+'-pg',redis:id+'-redis',restoredRedis:id+'-redis-restored'};
  const volumes=[id+'-data',id+'-redis-data',id+'-restored-data',id+'-restored-redis',id+'-hub-data',id+'-restored-hub'];
  const testTmp=process.env.F13_TEST_TMP || fileURLToPath(new URL('./.tmp-tests/',import.meta.url));mkdirSync(testTmp,{recursive:true});
  const dir=mkdtempSync(resolve(testTmp,'f13-restore-'));const password=randomUUID();
  const docker=(args,options={})=>execFileSync('docker',args,{encoding:'utf8',stdio:['pipe','pipe','pipe'],...options}).trim();
  try {
    for(const volume of volumes)docker(['volume','create',volume]);
    docker(['run','-d','--name',names.pg,'--tmpfs','/var/lib/postgresql/data','-e','POSTGRES_PASSWORD='+password,'-e','POSTGRES_DB=synthetic','pgvector/pgvector:pg17']);
    // The initialization server accepts Unix sockets before the real server starts.
    let ready=false;for(let i=0;i<80;i++){try{docker(['exec',names.pg,'pg_isready','-h','127.0.0.1','-U','postgres','-d','synthetic']);ready=true;break;}catch{await new Promise(r=>setTimeout(r,250));}}assert(ready);
    docker(['exec','-i',names.pg,'psql','-U','postgres','-d','synthetic','-v','ON_ERROR_STOP=1'],{input:"CREATE TABLE execution(id text primary key,status text); INSERT INTO execution VALUES('synthetic-inflight','running');"});
    const ddl=`CREATE ROLE ${ownerRole} NOLOGIN NOSUPERUSER NOBYPASSRLS;
      CREATE ROLE ${appRole} NOLOGIN NOSUPERUSER NOBYPASSRLS;
      CREATE TABLE sessions(id TEXT PRIMARY KEY,tenant_id TEXT NOT NULL);
      CREATE TABLE messages(id TEXT PRIMARY KEY,session_id TEXT NOT NULL,content TEXT);
      CREATE TABLE agent_tasks(id TEXT PRIMARY KEY,session_id TEXT,tenant_id TEXT,engine_task_id TEXT,status TEXT);
      CREATE TABLE workflows(id TEXT PRIMARY KEY,session_id TEXT NOT NULL);
      CREATE TABLE workflow_logs(id TEXT PRIMARY KEY,workflow_id TEXT NOT NULL);
      CREATE TABLE session_memory(id TEXT PRIMARY KEY,session_id TEXT NOT NULL,content TEXT);
      CREATE TABLE reports(id TEXT PRIMARY KEY,session_id TEXT NOT NULL,tenant_id TEXT);
      CREATE TABLE report_references(id TEXT PRIMARY KEY,report_id TEXT REFERENCES reports(id) ON DELETE CASCADE);
      CREATE TABLE agent_todos(k TEXT PRIMARY KEY,v TEXT);`;
    const fenceSource=readFileSync(new URL('../../src/store/pg-migrations/055_session_deletion_barrier.ts',import.meta.url),'utf8');
    const fenceSql=fenceSource.match(/sql:\s*`([\s\S]*?)`\s*,/)?.[1];assert(fenceSql,'actual migration 055 SQL required');
    const owners=`GRANT SELECT,INSERT,UPDATE,DELETE ON ALL TABLES IN SCHEMA public TO ${appRole},${ownerRole};
      ALTER TABLE sessions ENABLE ROW LEVEL SECURITY; ALTER TABLE sessions FORCE ROW LEVEL SECURITY;
      CREATE POLICY session_tenant ON sessions FOR ALL
        USING(tenant_id=current_setting('app.current_org',true) OR current_setting('app.current_org',true)='*')
        WITH CHECK(tenant_id=current_setting('app.current_org',true) OR current_setting('app.current_org',true)='*');`
      +['session_deletion_tombstones','session_write_serializers','session_todo_bindings','session_child_bindings'].map(t=>`ALTER TABLE ${t} OWNER TO ${ownerRole};`).join('\n')
      +['session_deletion_check(TEXT)','session_deletion_bind(TEXT,TEXT)','capture_session_deletion()','guard_session_write()','guard_session_child_write()','guard_ambiguous_todo_delete()'].map(fn=>`ALTER FUNCTION ${fn} OWNER TO ${ownerRole};`).join('\n');
    docker(['exec','-i',names.pg,'psql','-U','postgres','-d','synthetic','-v','ON_ERROR_STOP=1'],{input:ddl+fenceSql+owners});
    docker(['exec',names.pg,'createdb','-U','postgres','synthetic_hub']);
    docker(['exec','-i',names.pg,'psql','-U','postgres','-d','synthetic_hub','-v','ON_ERROR_STOP=1'],{input:"CREATE TABLE assets(id text primary key); INSERT INTO assets VALUES('synthetic-hub-asset');"});
    docker(['run','--rm','--network','none','-v',volumes[4]+':/data','--entrypoint','sh','pgvector/pgvector:pg17','-c','mkdir -p /data/model-repo; printf hub-asset > /data/model-repo/synthetic.bin']);
    docker(['run','--rm','--network','none','-v',volumes[0]+':/data','--entrypoint','sh','pgvector/pgvector:pg17','-c','mkdir -p /data/skills/packages/synthetic/v1 /data/sessions/synthetic/media; printf skill > /data/skills/packages/synthetic/v1/SKILL.md; printf media > /data/sessions/synthetic/media/example.bin']);
    docker(['run','-d','--name',names.redis,'-v',volumes[1]+':/data','redis:7-alpine','redis-server','--appendonly','yes']);
    let redisReady=false;for(let i=0;i<80;i++){try{docker(['exec',names.redis,'redis-cli','SET','checkpoint:synthetic','checkpoint-value']);redisReady=true;break;}catch{await new Promise(r=>setTimeout(r,100));}}assert(redisReady);
    docker(['stop','--time','30',names.redis]);
    // Match production pg_dump flags: retain owners, ACL, RLS and SECURITY DEFINER attributes.
    writeFileSync(resolve(dir,'core.sql'),docker(['exec',names.pg,'pg_dump','-U','postgres','synthetic']));
    writeFileSync(resolve(dir,'hub.sql'),docker(['exec',names.pg,'pg_dump','-U','postgres','synthetic_hub']));
    for(const [i,file] of [[0,'data.tar.gz'],[1,'redis.tar.gz'],[4,'hub-data.tar.gz']])docker(['run','--rm','--network','none','-v',volumes[i]+':/source:ro','-v',dir+':/backup','--entrypoint','tar','pgvector/pgvector:pg17','czf','/backup/'+file,'-C','/source','.']);
    const entry={commit:'a'.repeat(40),sourcePatchHash:'b'.repeat(64),files:[{path:'src/synthetic.ts',sha256:'c'.repeat(64)}]};
    const release={version:1,mode:'release',schemaVersion:56,configContract:'remote-v3-1',sources:Object.fromEntries(['ts','javaSolution','javaCore','javaRuntime','tool'].map(k=>[k,entry])),javaArtifacts:[{name:'synthetic.jar',sha256:'d'.repeat(64)}],images:Object.fromEntries(['DEEPANALYZE_IMAGE','AGENT_IMAGE','TOOL_MAIN_IMAGE','TOOL_KNOWLEDGE_IMAGE','POSTGRES_IMAGE','REDIS_IMAGE'].map(k=>[k,'synthetic/test@sha256:'+'e'.repeat(64)]))};
    const snapshot={version:1,schemaVersion:56,redisPolicy:'consistent-stopped-volume',inflight:'unknown-reconcile-before-resume',release,files:Object.fromEntries(['core.sql','hub.sql','data.tar.gz','redis.tar.gz','hub-data.tar.gz'].map(n=>[n,sha256(readFileSync(resolve(dir,n)))]))};
    writeFileSync(resolve(dir,'snapshot.json'),JSON.stringify(snapshot));verifySnapshot(dir,'hub');assert.throws(()=>verifySnapshot(dir,'core'),/profile/);
    docker(['exec',names.pg,'createdb','-U','postgres','restored']);
    docker(['exec','-i',names.pg,'psql','-U','postgres','-d','restored','-v','ON_ERROR_STOP=1'],{input:readFileSync(resolve(dir,'core.sql'))});
    docker(['exec',names.pg,'createdb','-U','postgres','restored_hub']);
    docker(['exec','-i',names.pg,'psql','-U','postgres','-d','restored_hub','-v','ON_ERROR_STOP=1'],{input:readFileSync(resolve(dir,'hub.sql'))});
    const restoredSql=sql=>docker(['exec',names.pg,'psql','-At','-U','postgres','-d','restored','-v','ON_ERROR_STOP=1','-c',sql]);
    assert.equal(restoredSql("SELECT bool_and(relrowsecurity AND relforcerowsecurity) FROM pg_class WHERE oid IN ('session_deletion_tombstones'::regclass,'session_write_serializers'::regclass,'session_todo_bindings'::regclass,'session_child_bindings'::regclass)"),'t');
    assert.equal(restoredSql(`SELECT prosecdef AND pg_get_userbyid(proowner)='${ownerRole}' FROM pg_proc WHERE oid='session_deletion_check(text)'::regprocedure`),'t');
    assert.equal(restoredSql("SELECT EXISTS(SELECT 1 FROM pg_proc p CROSS JOIN LATERAL aclexplode(p.proacl) acl WHERE p.oid='session_deletion_check(text)'::regprocedure AND acl.grantee=0 AND acl.privilege_type='EXECUTE')"),'f');
    assert.throws(()=>restoredSql(`SET ROLE ${appRole}; SELECT set_config('app.current_org','tenant-a',false); INSERT INTO session_deletion_tombstones(session_id,tenant_id) VALUES('synthetic-spoof','tenant-b')`),/row-level security/i);
    restoredSql(`SET ROLE ${appRole}; SELECT set_config('app.current_org','tenant-a',false); INSERT INTO sessions VALUES('synthetic-deleted','tenant-a'); DELETE FROM sessions WHERE id='synthetic-deleted'`);
    assert.throws(()=>restoredSql(`SET ROLE ${appRole}; SELECT set_config('app.current_org','tenant-a',false); INSERT INTO messages VALUES('synthetic-late','synthetic-deleted','late')`),/DA_SESSION_DELETED/);
    for(const [i,file] of [[2,'data.tar.gz'],[3,'redis.tar.gz'],[5,'hub-data.tar.gz']])docker(['run','--rm','--network','none','-v',volumes[i]+':/target','-v',dir+':/backup:ro','--entrypoint','tar','pgvector/pgvector:pg17','xzf','/backup/'+file,'-C','/target']);
    assert.equal(docker(['exec',names.pg,'psql','-At','-U','postgres','-d','restored_hub','-c','SELECT id FROM assets']),'synthetic-hub-asset');
    assert.equal(docker(['run','--rm','--network','none','-v',volumes[5]+':/data:ro','--entrypoint','cat','pgvector/pgvector:pg17','/data/model-repo/synthetic.bin']),'hub-asset');
    assert.equal(docker(['exec',names.pg,'psql','-At','-U','postgres','-d','restored','-c',"SELECT status FROM execution WHERE id='synthetic-inflight'"]),'running');
    assert.equal(verifySnapshot(dir).inflight,'unknown-reconcile-before-resume');
    assert.equal(docker(['run','--rm','--network','none','-v',volumes[2]+':/data:ro','--entrypoint','cat','pgvector/pgvector:pg17','/data/skills/packages/synthetic/v1/SKILL.md']),'skill');
    assert.equal(docker(['run','--rm','--network','none','-v',volumes[2]+':/data:ro','--entrypoint','cat','pgvector/pgvector:pg17','/data/sessions/synthetic/media/example.bin']),'media');
    docker(['run','-d','--name',names.restoredRedis,'-v',volumes[3]+':/data','redis:7-alpine','redis-server','--appendonly','yes']);
    let value='';for(let i=0;i<80;i++){try{value=docker(['exec',names.restoredRedis,'redis-cli','GET','checkpoint:synthetic']);if(value)break;}catch{}await new Promise(r=>setTimeout(r,100));}assert.equal(value,'checkpoint-value');
  }finally {
    for(const name of Object.values(names)){try{docker(['rm','-f',name]);}catch{}}
    for(const volume of volumes){try{docker(['volume','rm',volume]);}catch{}}
    rmSync(dir,{recursive:true,force:true});
  }
});
