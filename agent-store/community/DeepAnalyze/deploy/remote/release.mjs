#!/usr/bin/env node
// No environment/config values are serialized. Inputs are explicit source roots and image references.
import { createHash } from 'node:crypto';
import { readFileSync, writeFileSync, readdirSync, realpathSync, openSync, readSync, closeSync } from 'node:fs';
import { resolve, relative } from 'node:path';
import { execFileSync } from 'node:child_process';
import { pathToFileURL } from 'node:url';

export const sha256 = bytes => createHash('sha256').update(bytes).digest('hex');
/** tool-main / tool-knowledge sources inside the agent-solution repository. */
export const TOOL_SOURCE_SUBDIR = 'common/agents/deepanalyze-java/DeepAnalyze';
export function sha256File(path) {
  const hash=createHash('sha256'), buffer=Buffer.allocUnsafe(1024*1024), fd=openSync(path,'r');
  try { let count; while((count=readSync(fd,buffer,0,buffer.length,null))>0)hash.update(buffer.subarray(0,count)); return hash.digest('hex'); }
  finally { closeSync(fd); }
}
const run = (cmd, args, cwd) => execFileSync(cmd, args, { cwd, encoding: 'utf8', stdio: ['ignore','pipe','pipe'] }).trim();
const structureFile = name => /(?:^|\/)(?:docker-compose[^/]*|compose)\.ya?ml$/.test(name);
export function validateComposeTemplate(text) {
  for(const line of text.split(/\r?\n/)) {
    if(/^\s*#/.test(line))continue;
    const sensitive=line.match(/^\s*(?:-\s*)?['"]?([\w.-]*(?:password|secret|token|api[_-]?key|credential|authorization)[\w.-]*)['"]?\s*[:=]\s*(.*?)\s*$/i);
    if(sensitive) {
      const value=sensitive[2].replace(/\s+#.*$/,'').replace(/^['"]|['"]$/g,'');
      if(value && !/^\$\{[A-Z_][A-Z0-9_]*(?::\?[^}]*)?\}$/.test(value) && !/^\$\{[A-Z_][A-Z0-9_]*:-\}$/.test(value))throw Error('Compose template contains literal credentials; use an environment reference');
    }
    for(const match of line.matchAll(/[a-z][a-z0-9+.-]*:\/\/([^\s/@]+)@/gi)) {
      if(!match[1].includes('$'))throw Error('Compose template contains literal URL credentials');
    }
    const flag=line.match(/--(?:requirepass|password|api-key|token)\s+['"]?([^\s,'"\]]+)/i);
    if(flag && !flag[1].includes('$'))throw Error('Compose command contains literal credentials');
  }
}
const safeFile = name => /\.(?:ts|tsx|js|mjs|cjs|java|xml|sql|sh|py)$/.test(name)
  || /(?:^|\/)(?:package(?:-lock)?|tsconfig[^/]*)\.json$/.test(name)
  || /(?:^|\/)(?:pyproject\.toml|(?:uv|poetry|pnpm|yarn|bun)\.lock(?:b)?|pnpm-lock\.yaml|requirements[^/]*\.txt)$/.test(name)
  || /(?:^|\/)(?:skills?|prompts?|resources|templates|plugins)\/.*\.(?:md|txt|j2|jinja2?|mustache|hbs|ftl)$/.test(name)
  || /(?:^|\/)(?:schemas|prompts|templates|skills)\/.*\.json$/.test(name)
  || /(?:^|\/)(?:plugin|manifest)\.json$/.test(name)
  || structureFile(name)
  || /(?:^|\/)Dockerfile(?:\.[\w-]+)?$/.test(name);
const sourceFile = name => safeFile(name)
  && !/(^|\/)(?:\.env[^/]*|node_modules|target|dist|\.git|secrets?|credentials?)(\/|$)/i.test(name)
  && !/^(?:data|logs?|backups?)(\/|$)/i.test(name)
  // Test-only deployment credentials are not inputs to shipped services/artifacts.
  && !(structureFile(name) && (/(?:^|\/)src\/test\//i.test(name) || /^(?:tests|__tests__|testdata|fixtures)\//i.test(name)))
  && !/(?:^|\/)(?:settings[^/]*\.xml|credentials?[^/]*\.[^/]+)$/i.test(name);
export function source(root, gitRequired = true, scope = 'repository') {
  root = realpathSync(root);
  let commit = null;
  try { commit = run('git', ['rev-parse','HEAD'], root); } catch { if (gitRequired) { throw Error('Source must have a git commit'); } }
  const files = [];
  const javaModules=['common/agent-core-ext-java','common/agent-runtime-ext-java','common/agents/deepanalyze-java'];
  if(!['repository','java-solution'].includes(scope))throw Error('Unknown source scope');
  const included=(name,isDirectory)=>scope!=='java-solution' || name==='pom.xml'
    || javaModules.some(p=>name===p || name.startsWith(p+'/') || (isDirectory && p.startsWith(name+'/')));
  function visit(dir) {
    for (const entry of readdirSync(dir, { withFileTypes: true }).sort((a,b)=>a.name.localeCompare(b.name))) {
      if (entry.name.startsWith('.')) { continue; }
      if (/^(?:\.git|node_modules|target|dist|secrets?|credentials?)$/i.test(entry.name) || (dir===root && /^(?:data|logs?|backups?)$/i.test(entry.name))) { continue; }
      const path = resolve(dir,entry.name), name = relative(root,path).replaceAll('\\','/');
      if(!included(name,entry.isDirectory()))continue;
      if (entry.isSymbolicLink()) { continue; }
      if (entry.isDirectory()) { visit(path); } else if (sourceFile(name)) {
        const bytes=readFileSync(path);
        // Hash the complete unexpanded source template, never runtime .env values.
        if(structureFile(name)) {
          try { validateComposeTemplate(bytes.toString('utf8')); }
          catch(error) { throw Error(name+': '+error.message); }
        }
        files.push({ path:name, sha256:sha256(bytes) });
      }
    }
  }
  visit(root);
  // A content-addressed source delta, including untracked source files. Never include raw diffs/configs.
  const dirty = commit ? run('git',['status','--porcelain','--untracked-files=normal'],root).length > 0 : true;
  return { commit, dirty, scope, sourcePatchHash:sha256(JSON.stringify(files)), files };
}
export function validateManifest(m) {
  if (m?.version !== 1 || m.mode !== 'release' || m.schemaVersion !== 56 || m.configContract !== 'remote-v3-1') { throw Error('Incompatible release contract'); }
  for (const key of ['ts','javaSolution','javaCore','javaRuntime','tool']) {
    if (!m.sources?.[key]?.files?.length || !/^[a-f0-9]{64}$/.test(m.sources[key].sourcePatchHash)) { throw Error('Missing source inventory: '+key); }
    if (key !== 'tool' && !/^[a-f0-9]{40,64}$/.test(m.sources[key].commit ?? '')) { throw Error('Missing git version: '+key); }
    for (const file of m.sources[key].files) { if (!sourceFile(file.path) || file.path.split('/').includes('..') || !/^[a-f0-9]{64}$/.test(file.sha256)) { throw Error('Unsafe source inventory'); } }
  }
  if (!m.javaArtifacts?.length || m.javaArtifacts.some(x=> !/^[a-f0-9]{64}$/.test(x.sha256) || !/\.jar$/.test(x.name))) { throw Error('Missing Java artifacts'); }
  for (const key of ['DEEPANALYZE_IMAGE','AGENT_IMAGE','TOOL_MAIN_IMAGE','TOOL_KNOWLEDGE_IMAGE','POSTGRES_IMAGE','REDIS_IMAGE']) {
    if (!/^\S+@sha256:[a-f0-9]{64}$/.test(m.images?.[key] ?? '')) { throw Error('Image must use digest: '+key); }
  }
  return m;
}
export function verifyImages(m, envText) {
  validateManifest(m);
  const env = Object.fromEntries(envText.split(/\r?\n/).filter(x=>/^[A-Z_]+=/.test(x)).map(x=>[x.slice(0,x.indexOf('=')),x.slice(x.indexOf('=')+1)]));
  for (const [key,value] of Object.entries(m.images)) { if (env[key] !== value) { throw Error('Image differs from release manifest: '+key); } }
  for(const [enabled,key] of [[env.DEEPANALYZE_PROFILE==='hub','HUB_IMAGE'],[env.DEEPANALYZE_WITH_MINERU==='1','MINERU_IMAGE'],[env.DEEPANALYZE_WITH_SEARXNG==='1','SEARXNG_IMAGE']]) {
    if(enabled && (!/^\S+@sha256:[a-f0-9]{64}$/.test(m.images[key]??'') || env[key]!==m.images[key]))throw Error('Optional service lacks fixed digest: '+key);
  }
}
if (process.argv[1] && import.meta.url === pathToFileURL(resolve(process.argv[1])).href) {
  const [command,...args] = process.argv.slice(2);
  try {
    if (command === 'verify') { verifyImages(JSON.parse(readFileSync(args[0],'utf8')),readFileSync(args[1],'utf8')); }
    else if (command === 'create') {
      const [ts,javaSolution,javaCore,javaRuntime,imagesFile,receiptFile,out] = args;
      // tool-main / tool-knowledge are built from the agent-solution checkout that also provides the Java Agent.
      const tool = resolve(javaSolution, TOOL_SOURCE_SUBDIR);
      const roots = {ts,javaSolution,javaCore,javaRuntime,tool};
      const receipt=JSON.parse(readFileSync(receiptFile,'utf8'));
      const m = { version:1,mode:'release',schemaVersion:56,configContract:'remote-v3-1',createdAt:new Date().toISOString(),
        sources:Object.fromEntries(Object.entries(roots).map(([k,v])=>[k,source(v,k!=='tool',k==='javaSolution'?'java-solution':'repository')])),
        images:JSON.parse(readFileSync(imagesFile,'utf8')),
        javaArtifacts:receipt.artifacts };
      for(const role of ['javaSolution','javaCore','javaRuntime']) {
        if(receipt.version!==1 || receipt.sources?.[role]?.sourcePatchHash!==m.sources[role].sourcePatchHash || receipt.sources[role].commit!==m.sources[role].commit || !m.javaArtifacts?.some(a=>a.role===role))throw Error('Fresh build receipt does not match source: '+role);
      }
      validateManifest(m); writeFileSync(out,JSON.stringify(m,null,2)+'\n',{mode:0o600});
    } else { throw Error('Usage: release.mjs create TS SOLUTION CORE RUNTIME images.json java-build-receipt.json OUT | verify MANIFEST ENV'); }
  } catch (e) { console.error(e.message); process.exitCode=1; }
}
