import { test } from 'node:test';
import assert from 'node:assert/strict';
import { mkdtempSync,mkdirSync,readFileSync,writeFileSync,copyFileSync,rmSync,existsSync } from 'node:fs';
import { resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { execFileSync,spawnSync } from 'node:child_process';
import { sha256 } from './release.mjs';
const root=fileURLToPath(new URL('.',import.meta.url));
const temp=process.env.F13_TEST_TMP || resolve(root,'.tmp-tests');mkdirSync(temp,{recursive:true});
function fixture() {
 const dir=mkdtempSync(resolve(temp,'f13-install-')),snapshot=resolve(dir,'snapshot');mkdirSync(snapshot);mkdirSync(resolve(dir,'payload'));
 for(const name of ['release.mjs','snapshot.mjs'])copyFileSync(resolve(root,name),resolve(dir,name));
 writeFileSync(resolve(dir,'payload/file'),'synthetic');
 for(const name of ['data.tar.gz','redis.tar.gz','hub-data.tar.gz'])execFileSync('tar',['-czf',name,'-C','../payload','.'],{cwd:snapshot});
 for(const name of ['core.sql','hub.sql'])writeFileSync(resolve(snapshot,name),'SELECT 1;');
 const entry={commit:'a'.repeat(40),sourcePatchHash:'b'.repeat(64),files:[{path:'src/synthetic.ts',sha256:'c'.repeat(64)}]};
 const release={version:1,mode:'release',schemaVersion:56,configContract:'remote-v3-1',sources:Object.fromEntries(['ts','javaSolution','javaCore','javaRuntime','tool'].map(k=>[k,entry])),javaArtifacts:[{name:'synthetic.jar',sha256:'d'.repeat(64)}],images:Object.fromEntries(['DEEPANALYZE_IMAGE','AGENT_IMAGE','TOOL_MAIN_IMAGE','TOOL_KNOWLEDGE_IMAGE','POSTGRES_IMAGE','REDIS_IMAGE'].map(k=>[k,'synthetic/test@sha256:'+'e'.repeat(64)]))};
 const m={version:1,schemaVersion:56,redisPolicy:'consistent-stopped-volume',inflight:'unknown-reconcile-before-resume',release,files:Object.fromEntries(['core.sql','hub.sql','data.tar.gz','redis.tar.gz','hub-data.tar.gz'].map(n=>[n,sha256(readFileSync(resolve(snapshot,n)))]))};
 writeFileSync(resolve(snapshot,'snapshot.json'),JSON.stringify(m));writeFileSync(resolve(dir,'release.json'),JSON.stringify(release));
 const script=String.raw`source "$1"
SCRIPT_DIR="$2"
CONFIRM=1
PROFILE=hub
RESTORE_DIR="$2/snapshot"
RESTORE_TARGET_DATABASE=new_core
RESTORE_TARGET_HUB_DATABASE=new_hub
get_env() {
 case "$1" in
  DA_DEPLOY_MODE) printf release;; RELEASE_MANIFEST) printf '%s' "$SCRIPT_DIR/release.json";;
  PG_DATABASE) printf original_core;; HUB_PG_DATABASE) printf original_hub;;
  PG_USER) printf synthetic_core_owner;; HUB_PG_USER) printf synthetic_hub_owner;;
  DATA_VOLUME_NAME) printf new_core_volume;; REDIS_VOLUME_NAME) printf new_redis_volume;; HUB_VOLUME_NAME) printf new_hub_volume;;
  POSTGRES_IMAGE) printf synthetic-test-image;; *) return 1;;
 esac
}
docker() { printf '%s\n' "docker $*" >> "$SCRIPT_DIR/operations"; if [ "$1 $2" = 'volume inspect' ]; then return 1; fi; }
compose() {
 printf '%s\n' "compose $*" >> "$SCRIPT_DIR/operations"
 if [[ "$*" = *pg_roles* ]]; then printf 1
 elif [[ "$*" = *pg_database* ]]; then
   if [ "$F13_EXISTING_HUB" = 1 ] && [[ "$*" = *new_hub* ]]; then printf 1; else printf 0; fi
 fi
}
if [ "$F13_ACTION" = doctor ]; then
 PROFILE=core
 get_env() { case "$1" in DA_REMOTE_PROFILE) printf knowledge;; PG_DATABASE) printf original_core;; HUB_PG_DATABASE) printf original_hub;; DATA_VOLUME_NAME) printf new_core_volume;; DEEPANALYZE_PORT) printf 21000;; *) printf none;; esac; }
 compose() { if [ "$#" -gt 1 ] && [ "$1" = ps ] && [ "$2" = -q ]; then printf synthetic-id; fi; }
 docker() { printf running; }
 container_env() { if [ "$2" = DA_PG_JDBC_URL ]; then printf jdbc:postgresql://synthetic/original_core; else printf original_core; fi; }
 container_data_mount() { printf new_core_volume; }
 check_shared_files() { printf '%s\n' check_shared_files >> "$SCRIPT_DIR/operations"; }
 check_agent_wiring() { printf '%s\n' check_agent_wiring >> "$SCRIPT_DIR/operations"; }
 check_embedding() { printf '%s\n' check_embedding >> "$SCRIPT_DIR/operations"; }
 curl() { printf '%s\n' "$*" >> "$SCRIPT_DIR/operations"; }
 doctor
else
 restore
fi
`;
 writeFileSync(resolve(dir,'fixture.sh'),script);
 return {dir,run(extra={}){return spawnSync(process.env.F13_BASH || 'bash',[resolve(dir,'fixture.sh'),resolve(root,'install.sh'),dir],{encoding:'utf8',env:{...process.env,F13_EXISTING_HUB:'0',F13_ACTION:'restore',...extra}});}};
}
test('actual install restore function stages both new databases and all three fresh volumes',()=>{
 const f=fixture();try{const result=f.run();assert.equal(result.status,0,result.stderr);
  const ops=readFileSync(resolve(f.dir,'operations'),'utf8');
  assert.match(ops,/createdb .* -O synthetic_core_owner new_core/);assert.match(ops,/createdb .* -O synthetic_hub_owner new_hub/);
  assert.match(ops,/volume create new_hub_volume/);assert.match(ops,/hub-data\.tar\.gz/);
  assert(!/DROP DATABASE|rm -rf|up -d/.test(ops));assert(existsSync(resolve(f.dir,'.execution-resume-required')));
 }finally{rmSync(f.dir,{recursive:true,force:true});}
});
test('existing Hub database is rejected before creation of any target database or volume',()=>{
 const f=fixture();try{const result=f.run({F13_EXISTING_HUB:'1'});assert.notEqual(result.status,0);assert.match(result.stderr,/Target Hub database already exists/);
  const ops=readFileSync(resolve(f.dir,'operations'),'utf8');assert(!/createdb|volume create|tar xzf/.test(ops));
 }finally{rmSync(f.dir,{recursive:true,force:true});}
});
test('doctor accepts Docker running without healthcheck only with isolated TS health probe',()=>{
 const f=fixture();try{const result=f.run({F13_ACTION:'doctor'});assert.equal(result.status,0,result.stderr);
  const ops=readFileSync(resolve(f.dir,'operations'),'utf8');assert.match(ops,/\/api\/health/);assert(!ops.includes('/api/ready'));
  for(const check of ['check_shared_files','check_agent_wiring','check_embedding'])assert(ops.includes(check),check);
 }finally{rmSync(f.dir,{recursive:true,force:true});}
});

// Sources install.sh with compose stubbed by a bash snippet; returns status, output and the compose calls.
function withInstall(stub,body){
 const dir=mkdtempSync(resolve(temp,'install-fn-'));
 try{
  writeFileSync(resolve(dir,'run.sh'),`source "$1"\nSCRIPT_DIR="$2"\nOPS="$2/operations"\n: > "$OPS"\n${stub}\n${body}\n`);
  const result=spawnSync(process.env.F13_BASH || 'bash',[resolve(dir,'run.sh'),resolve(root,'install.sh'),dir],{encoding:'utf8'});
  return {...result,ops:readFileSync(resolve(dir,'operations'),'utf8')};
 }finally{rmSync(dir,{recursive:true,force:true});}
}
// The marker written by deepanalyze is echoed back by every service unless it is listed in $BLIND.
const sharedVolumeStub=String.raw`compose() {
 printf '%s\n' "compose $*" >> "$OPS"
 if [ "$1 $2 $3" = "exec -T deepanalyze" ] && [ "$4" = sh ] && [ "$#" -ge 8 ]; then printf '%s' "$8" > "$SCRIPT_DIR/token"; return 0; fi
 if [ "$4" = cat ]; then case " $BLIND " in *" $3 "*) printf other;; *) cat "$SCRIPT_DIR/token";; esac; fi
}`;
test('shared-file check passes only when every service reads the marker deepanalyze wrote',()=>{
 const ok=withInstall(sharedVolumeStub,'BLIND=""; check_shared_files');
 assert.equal(ok.status,0,ok.stderr);
 for(const service of ['agent','tool-main','tool-knowledge'])assert.match(ok.ops,new RegExp(`exec -T ${service} cat /app/data/\\.doctor-shared-check`));
 assert.match(ok.ops,/exec -T agent sh -c touch "\$1\/probe" doctor \/app\/data\/sessions\/\.doctor-shared-check/);
 assert.match(ok.ops,/exec -T deepanalyze rm -rf/);
 const bad=withInstall(sharedVolumeStub,'BLIND="tool-knowledge"; check_shared_files');
 assert.notEqual(bad.status,0);assert.match(bad.stderr,/tool-knowledge does not see the files/);
});
const readyStub=report=>String.raw`compose() { printf '%s\n' "compose $*" >> "$OPS"; printf '${report}'; }`;
test('agent wiring check requires both tool services and the shared workspace',()=>{
 const ok=withInstall(readyStub('toolService knowledge-service up\\ntoolService tool-platform up\\ndataDir up\\n'),'check_agent_wiring');
 assert.equal(ok.status,0,ok.stderr);assert.match(ok.ops,/exec -T agent python3/);
 const noKnowledge=withInstall(readyStub('toolService knowledge-service unreachable\\ntoolService tool-platform up\\ndataDir up\\n'),'check_agent_wiring');
 assert.notEqual(noKnowledge.status,0);assert.match(noKnowledge.stderr,/knowledge-service tools \(toolService knowledge-service unreachable\)/);
 const wrongWorkspace=withInstall(readyStub('toolService knowledge-service up\\ntoolService tool-platform up\\ndataDir not_configured\\n'),'check_agent_wiring');
 assert.notEqual(wrongWorkspace.status,0);assert.match(wrongWorkspace.stderr,/dataDir not_configured/);
 const down=withInstall(readyStub(''),'check_agent_wiring');
 assert.notEqual(down.status,0);assert.match(down.stderr,/agent \/ready is not reachable/);
});
const schemaStub=state=>String.raw`compose() { printf '%s\n' "compose $*" >> "$OPS"; if [ "$1 $3" = "exec postgres" ]; then printf '${state}'; fi; }
get_env() { case "$1" in PG_DATABASE) printf deepanalyze;; *) printf '';; esac; }`;
test('an empty core database is migrated once before verification, an existing one never',()=>{
 const empty=withInstall(schemaStub('f'),'migrate_empty_database');
 assert.equal(empty.status,0,empty.stderr);assert.match(empty.ops,/run --rm --no-deps --entrypoint bun -e DA_SCHEMA_MODE=migrate deepanalyze run dist\/store\/migrate-cli\.js/);
 const existing=withInstall(schemaStub('t'),'migrate_empty_database');
 assert.equal(existing.status,0,existing.stderr);assert(!existing.ops.includes('DA_SCHEMA_MODE=migrate'));
});
test('MinerU stays disabled unless deployed or pointed at an external address',()=>{
 const run=(lines,flag)=>withInstall('',`ENV_FILE="$SCRIPT_DIR/test.env"\nprintf '%s\\n' 'DEEPANALYZE_PROFILE=core' ${lines} > "$ENV_FILE"\nWITH_MINERU="${flag}"\ninit_env >/dev/null\nprintf 'enabled=%s url=%s\\n' "$(get_env MINERU_ENABLED)" "$(get_env MINERU_API_URL)"`);
 const without=run("'MINERU_API_URL='",'0');assert.equal(without.status,0,without.stderr);assert.match(without.stdout,/enabled=false url=http:\/\/mineru:8001/);
 const withLocal=run("'MINERU_ENABLED=false'",'1');assert.match(withLocal.stdout,/enabled=true url=http:\/\/mineru:8001/);
 const external=run("'MINERU_ENABLED=' 'MINERU_API_URL=http://parser.example:8001'",'0');assert.match(external.stdout,/enabled=true url=http:\/\/parser\.example:8001/);
});
const npuStub=(devices,device='npu',image='da/mineru:3.4.5-npu')=>String.raw`WITH_MINERU=1
get_env() { case "$1" in MINERU_NPU_DEVICES) printf '${devices}';; MINERU_DEVICE) printf '${device}';; MINERU_MEM) printf 8g;; MINERU_IMAGE) printf '${image}';; *) printf '';; esac; }`;
test('MinerU NPU cards: only the listed cards are mapped and the router uses every card it sees',()=>{
 const run=(stub,after='')=>withInstall(stub,`prepare_mineru_devices\nif [ -f "$SCRIPT_DIR/docker-compose.mineru-npu.yml" ]; then cat "$SCRIPT_DIR/docker-compose.mineru-npu.yml"; else echo no-override; fi\n${after}`);
 const four=run(npuStub('4,5,6,7'));
 assert.equal(four.status,0,four.stderr);
 for(const id of [4,5,6,7])assert.match(four.stdout,new RegExp(`- /dev/davinci${id}:/dev/davinci${id}`));
 assert(!/davinci0:/.test(four.stdout));
 assert.match(four.stdout,/MINERU_DEVICES: all/);
 assert.match(four.stdout,/4 NPU card\(s\) \(4,5,6,7\)/);
 assert.match(four.stdout,/MINERU_MEM=8g is low for 4 NPU workers/);
 const cpu=run(npuStub('4,5','cpu'));assert.match(cpu.stdout,/no-override/);
 const none=run(npuStub(''));assert.match(none.stdout,/no-override/);
 const bad=run(npuStub('4;5'));assert.notEqual(bad.status,0);assert.match(bad.stderr+bad.stdout,/MINERU_NPU_DEVICES must be card ids/);
 const cpuImage=run(npuStub('0','npu','da/mineru:3.4.5-cpu'));assert.match(cpuImage.stdout,/looks like a CPU build/);
});
test('compose layers the generated NPU override on top of docker-compose.yml',()=>{
 const r=withInstall(String.raw`COMPOSE_CMD=(echo docker compose); ENV_FILE=x; COMPOSE_FILE=base.yml; PROFILE=core; WITH_MINERU=1; WITH_SEARXNG=0
touch "$SCRIPT_DIR/docker-compose.mineru-npu.yml"`,'compose config');
 assert.equal(r.status,0,r.stderr);
 assert.match(r.stdout,/-f base\.yml -f \S*docker-compose\.mineru-npu\.yml --profile mineru config/);
});
