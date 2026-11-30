#!/usr/bin/env node
// Build every dependency from the captured source, then bind fresh artifacts to that source inventory.
import { execFileSync } from 'node:child_process';
import { readdirSync, readFileSync, writeFileSync, statSync } from 'node:fs';
import { resolve, relative } from 'node:path';
import { source, sha256 } from './release.mjs';
const [core,runtime,solution,out] = process.argv.slice(2);
try {
  if (!out) { throw Error('Usage: java-build.mjs CORE RUNTIME SOLUTION RECEIPT'); }
  const roots={javaCore:resolve(core),javaRuntime:resolve(runtime),javaSolution:resolve(solution)};
  const inventory=(role,root)=>source(root,true,role==='javaSolution'?'java-solution':'repository');
  const before=Object.fromEntries(Object.entries(roots).map(([k,v])=>[k,inventory(k,v)]));
  const start=Date.now();
  const mvn=process.env.MAVEN_CMD || (process.platform==='win32'?'mvn.cmd':'mvn');
  const flags=['-Dmaven.test.skip=true',...(process.env.DA_MAVEN_OFFLINE==='1'?['-o']:[]),...(process.env.DA_MAVEN_REPO?['-Dmaven.repo.local='+resolve(process.env.DA_MAVEN_REPO)]:[])];
  if(process.platform==='win32' && [mvn,...flags,...Object.values(roots)].some(x=>/[&|<>^%!"\r\n]/.test(x)))throw Error('Unsupported shell characters in Maven executable/path');
  if(process.env.DA_MAVEN_REPO && Object.values(roots).some(r=>resolve(process.env.DA_MAVEN_REPO).startsWith(r+'/target/')))throw Error('Maven cache must be outside clean build targets');
  const build=(root,args)=>execFileSync(mvn,[...flags,...args],{cwd:root,stdio:'inherit',shell:process.platform==='win32'});
  build(roots.javaCore,['clean','install']);
  build(roots.javaRuntime,['clean','install']);
  build(roots.javaSolution,['-N','install']);
  build(roots.javaSolution,['-f','common/agent-core-ext-java/pom.xml','clean','install']);
  build(roots.javaSolution,['-f','common/agent-runtime-ext-java/pom.xml','clean','install']);
  build(roots.javaSolution,['-f','common/agents/deepanalyze-java/pom.xml','clean','package']);
  const artifacts=[];
  for(const [role,root] of Object.entries(roots)) {
    const after=inventory(role,root);
    if(after.sourcePatchHash!==before[role].sourcePatchHash || after.commit!==before[role].commit) { throw Error('Source changed while building: '+role); }
    function scan(dir) { for(const e of readdirSync(dir,{withFileTypes:true})) {
      if(e.isSymbolicLink() || ['.git','node_modules'].includes(e.name))continue;
      const p=resolve(dir,e.name);
      if(e.isDirectory())scan(p);
      else if(e.name.endsWith('.jar') && relative(root,p).replaceAll('\\','/').includes('/target/') && !/-(?:sources|javadoc|tests)\.jar$/.test(e.name) && statSync(p).mtimeMs>=start)artifacts.push({role,name:relative(root,p).replaceAll('\\','/'),sha256:sha256(readFileSync(p))});
    }} scan(root);
    if(!artifacts.some(a=>a.role===role))throw Error('No freshly built artifacts: '+role);
  }
  writeFileSync(out,JSON.stringify({version:1,completedAt:new Date().toISOString(),sources:before,artifacts},null,2)+'\n',{mode:0o600});
}catch(e){console.error(e.message);process.exitCode=1;}
