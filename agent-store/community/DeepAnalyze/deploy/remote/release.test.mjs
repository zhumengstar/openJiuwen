import { test } from 'node:test';
import assert from 'node:assert/strict';
import { mkdtempSync, writeFileSync, mkdirSync, rmSync, readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { execFileSync } from 'node:child_process';
import { gzipSync } from 'node:zlib';
import { fileURLToPath } from 'node:url';
import { source, validateManifest, verifyImages, sha256 } from './release.mjs';
import { verifySnapshot, validateArchive } from './snapshot.mjs';
const testTmp=process.env.F13_TEST_TMP || fileURLToPath(new URL('./.tmp-tests/',import.meta.url));
mkdirSync(testTmp,{recursive:true});
export const syntheticManifest = () => {
  const item={commit:'a'.repeat(40),sourcePatchHash:'b'.repeat(64),files:[{path:'src/example.ts',sha256:'c'.repeat(64)}]};
  return {version:1,mode:'release',schemaVersion:56,configContract:'remote-v3-1',sources:Object.fromEntries(['ts','javaSolution','javaCore','javaRuntime','tool'].map(k=>[k,structuredClone(item)])),javaArtifacts:[{name:'synthetic.jar',sha256:'d'.repeat(64)}],images:Object.fromEntries(['DEEPANALYZE_IMAGE','AGENT_IMAGE','TOOL_MAIN_IMAGE','TOOL_KNOWLEDGE_IMAGE','POSTGRES_IMAGE','REDIS_IMAGE'].map(k=>[k,'synthetic/'+k.toLowerCase()+'@sha256:'+'e'.repeat(64)]))};
};
test('release rejects tag, schema mismatch and image drift',()=>{
  const m=syntheticManifest();validateManifest(m);
  assert.throws(()=>validateManifest({...m,schemaVersion:55}));
  assert.throws(()=>validateManifest({...m,images:{...m.images,AGENT_IMAGE:'example:latest'}}));
  verifyImages(m,Object.entries(m.images).map(([k,v])=>k+'='+v).join('\n'));
  assert.throws(()=>verifyImages(m,'AGENT_IMAGE=example:latest'));
});
test('source inventory excludes env/data/application configuration and hashes dirty source',()=>{
  const dir=mkdtempSync(resolve(testTmp,'f13-source-'));
  try { mkdirSync(resolve(dir,'src'));mkdirSync(resolve(dir,'data'));
    writeFileSync(resolve(dir,'src/example.ts'),'export const value=1;');
    writeFileSync(resolve(dir,'.env'),'SYNTHETIC_SECRET=never-in-manifest');
    writeFileSync(resolve(dir,'application.yml'),'secret: never-in-manifest');
    writeFileSync(resolve(dir,'data/secret.ts'),'never-in-manifest');
    mkdirSync(resolve(dir,'src/test/fixtures'),{recursive:true});writeFileSync(resolve(dir,'src/test/fixtures/docker-compose.yml'),'services:\n  fixture:\n    environment:\n      PASSWORD: synthetic-nonshipping-fixture\n');
    writeFileSync(resolve(dir,'src/worker.py'),'value=1');
    writeFileSync(resolve(dir,'requirements.txt'),'synthetic-library==1');
    writeFileSync(resolve(dir,'uv.lock'),'version=1');
    mkdirSync(resolve(dir,'skills/synthetic'),{recursive:true});writeFileSync(resolve(dir,'skills/synthetic/SKILL.md'),'synthetic prompt 1');
    const compose='services:\n  worker:\n    command: [node, worker.js]\n    ports: ["1000:1000"]\n    volumes: ["shared:/app/data"]\n    healthcheck:\n      test: [CMD, node, health.js]\n    environment:\n      PASSWORD: ${SYNTHETIC_PASSWORD:?required}\n';
    writeFileSync(resolve(dir,'docker-compose.yml'),compose);
    const first=source(dir,false); assert.deepEqual(first.files.map(x=>x.path).sort(),['docker-compose.yml','requirements.txt','skills/synthetic/SKILL.md','src/example.ts','src/worker.py','uv.lock']);
    writeFileSync(resolve(dir,'.env'),'SYNTHETIC_PASSWORD=different-synthetic-value');
    assert.equal(first.sourcePatchHash,source(dir,false).sourcePatchHash,'runtime .env is not read or hashed');
    for(const [before,after] of [['worker.js','other.js'],['1000:1000','2000:2000'],['shared:/app/data','other:/app/data'],['health.js','probe.js']]) {
      writeFileSync(resolve(dir,'docker-compose.yml'),compose.replace(before,after));assert.notEqual(first.sourcePatchHash,source(dir,false).sourcePatchHash);
    }
    writeFileSync(resolve(dir,'docker-compose.yml'),'services:\n  worker:\n    environment:\n      PASSWORD: synthetic-literal\n');
    assert.throws(()=>source(dir,false),/literal credentials/);
    writeFileSync(resolve(dir,'docker-compose.yml'),compose);
    writeFileSync(resolve(dir,'src/worker.py'),'value=2');
    assert.notEqual(first.sourcePatchHash,source(dir,false).sourcePatchHash);
    const pythonChanged=source(dir,false).sourcePatchHash;
    writeFileSync(resolve(dir,'uv.lock'),'version=2');assert.notEqual(pythonChanged,source(dir,false).sourcePatchHash);
    const lockChanged=source(dir,false).sourcePatchHash;
    writeFileSync(resolve(dir,'skills/synthetic/SKILL.md'),'synthetic prompt 2');assert.notEqual(lockChanged,source(dir,false).sourcePatchHash);
    writeFileSync(resolve(dir,'src/example.ts'),'export const value=2;');
    assert.notEqual(first.sourcePatchHash,source(dir,false).sourcePatchHash);
    assert(!JSON.stringify(first).includes('never-in-manifest'));
  } finally { rmSync(dir,{recursive:true,force:true}); }
});
test('snapshot verifies payload, rejects tampering/incompatible contract before restore',()=>{
  const dir=mkdtempSync(resolve(testTmp,'f13-snapshot-'));
  try {
    mkdirSync(resolve(dir,'payload'));writeFileSync(resolve(dir,'payload/file.txt'),'synthetic-data');
    for(const name of ['data.tar.gz','redis.tar.gz'])execFileSync('tar',['-czf',name,'-C','payload','.'],{cwd:dir});
    writeFileSync(resolve(dir,'core.sql'),'SELECT 1;');
    const files=Object.fromEntries(['core.sql','data.tar.gz','redis.tar.gz'].map(n=>[n,sha256(readFileSync(resolve(dir,n)))]));
    const m={version:1,schemaVersion:56,redisPolicy:'consistent-stopped-volume',inflight:'unknown-reconcile-before-resume',release:syntheticManifest(),files};
    writeFileSync(resolve(dir,'snapshot.json'),JSON.stringify(m)); assert.equal(verifySnapshot(dir).schemaVersion,56);
    writeFileSync(resolve(dir,'core.sql'),'SELECT 2;');assert.throws(()=>verifySnapshot(dir),/checksum/);
  }finally {rmSync(dir,{recursive:true,force:true});}
});
test('Java solution inventory follows actual dependency build roots and still rejects shipping credentials',()=>{
  const dir=mkdtempSync(resolve(testTmp,'f13-java-source-'));
  try {
    const host='common/agents/deepanalyze-java';mkdirSync(resolve(dir,host,'engine/src/main/java'),{recursive:true});
    mkdirSync(resolve(dir,'common/agent-evolve/deployment'),{recursive:true});
    writeFileSync(resolve(dir,'pom.xml'),'<project/>');writeFileSync(resolve(dir,host,'engine/src/main/java/Example.java'),'class Example {}');
    const runtimeAsset=host+'/engine/src/main/resources/skills/synthetic/tests/compose.yml';mkdirSync(resolve(dir,runtimeAsset,'..'),{recursive:true});writeFileSync(resolve(dir,runtimeAsset),'services:\n  runtime:\n    command: [node, runtime.js]\n');
    writeFileSync(resolve(dir,'common/agent-evolve/deployment/docker-compose.yml'),'services:\n  unrelated:\n    environment:\n      PASSWORD: synthetic-nonshipping-fixture\n');
    const first=source(dir,false,'java-solution');assert(!first.files.some(f=>f.path.includes('agent-evolve')));assert(first.files.some(f=>f.path===runtimeAsset),'runtime skill assets remain included even inside a tests directory');
    writeFileSync(resolve(dir,host,'engine/src/main/java/Example.java'),'class Example { int value; }');assert.notEqual(first.sourcePatchHash,source(dir,false,'java-solution').sourcePatchHash);
    mkdirSync(resolve(dir,host,'deploy'),{recursive:true});writeFileSync(resolve(dir,host,'deploy/docker-compose.yml'),'services:\n  shipping:\n    environment:\n      PASSWORD: synthetic-literal\n');
    assert.throws(()=>source(dir,false,'java-solution'),/literal credentials/);
  }finally{rmSync(dir,{recursive:true,force:true});}
});
test('archive absolute/traversal/link rejection is independent of valid checksums',()=>{
  // Construct a portable ustar member; do not rely on GNU-only --transform.
  const dir=mkdtempSync(resolve(testTmp,'f13-archive-'));
  try {
    const header=Buffer.alloc(512);header.write('../escape',0);header.write('0000644\0',100);
    header.write('0000000\0',108);header.write('0000000\0',116);header.write('00000000000\0',124);
    header.write('00000000000\0',136);header.fill(32,148,156);header.write('0',156);header.write('ustar\0',257);header.write('00',263);
    const sum=[...header].reduce((a,b)=>a+b,0);header.write(sum.toString(8).padStart(6,'0')+'\0 ',148);
    writeFileSync(resolve(dir,'unsafe.tar.gz'),gzipSync(Buffer.concat([header,Buffer.alloc(1024)])));
    assert.throws(()=>validateArchive(resolve(dir,'unsafe.tar.gz')),/Unsafe/);
  }finally {rmSync(dir,{recursive:true,force:true});}
});
