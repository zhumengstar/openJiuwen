import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import net from 'node:net';
import {spawn} from 'node:child_process';
import assert from 'node:assert/strict';
import {setTimeout as delay} from 'node:timers/promises';

const [dist,java] = process.argv.slice(2);
if (!dist || !java) throw new Error('Usage: node packaged-smoke.mjs DIST JAVA_EXECUTABLE');
const root=fs.mkdtempSync(path.join(os.tmpdir(),'swarm-packaged-smoke-'));
const jar=path.resolve(dist,'jiuwenswarm-server.jar');
const children=[];
async function freePort(){
  const server=net.createServer();
  await new Promise(resolve=>server.listen(0,'127.0.0.1',resolve));
  const port=server.address().port;
  await new Promise(resolve=>server.close(resolve));
  return port;
}
const serverPort=await freePort(), gatewayPort=await freePort();
const env={...process.env,JIUWENSWARM_DATA_DIR:root,JIUWENSWARM_JAVA_DATA_DIR:root,
  AGENT_SERVER_URL:`ws://127.0.0.1:${serverPort}/ws`,WEB_HOST:'127.0.0.1',WEB_PORT:String(gatewayPort),
  GATEWAY_PORT:'0',WEB_STATIC_DIR:path.resolve(dist,'web')};
for(const name of ['LLM_API_KEY','LLM_API_BASE','LLM_MODEL_NAME','LLM_PROVIDER','API_KEY','API_BASE','MODEL_NAME','MODEL_PROVIDER'])delete env[name];
function start(name,args){
  const child=spawn(java,args,{env,stdio:['ignore','pipe','pipe']});
  const log=fs.createWriteStream(path.join(root,`${name}.log`));
  child.stdout.pipe(log);child.stderr.pipe(log);children.push(child);
  return child;
}
async function ready(url,child){
  for(let attempt=0;attempt<60;attempt++){
    if(child.exitCode!==null)throw new Error('Packaged process exited before readiness');
    try{await fetch(url,{signal:AbortSignal.timeout(1000)});return;}catch{}
    await delay(1000);
  }
  throw new Error('Packaged readiness timed out');
}
try{
  const server=start('server',['-jar',jar,'--server.address=127.0.0.1',`--server.port=${serverPort}`]);
  await ready(`http://127.0.0.1:${serverPort}/`,server);
  const gateway=start('gateway',['-Dloader.main=com.openjiuwen.swarm.gateway.AppGateway','-cp',jar,
    'org.springframework.boot.loader.launch.PropertiesLauncher']);
  const base=`http://127.0.0.1:${gatewayPort}`;
  await ready(`${base}/api/capabilities`,gateway);
  assert.equal((await (await fetch(`${base}/api/capabilities`)).json()).backend,'java');
  assert.match(await (await fetch(base)).text(),/<!doctype html>/i);
  const result=await new Promise((resolve,reject)=>{
    const ws=new WebSocket(`ws://127.0.0.1:${gatewayPort}/ws`);
    const timeout=setTimeout(()=>{ws.close();reject(new Error('Packaged session.create timed out'));},10000);
    ws.onopen=()=>ws.send(JSON.stringify({type:'req',id:'packaged-create',method:'session.create',
      params:{create_token:crypto.randomUUID(),mode:'agent',work_mode:'work'}}));
    ws.onmessage=({data})=>{const frame=JSON.parse(data);if(frame.id==='packaged-create'){
      clearTimeout(timeout);ws.close();resolve(frame);
    }};
    ws.onerror=()=>{clearTimeout(timeout);reject(new Error('Packaged WebSocket failed'));};
  });
  assert.equal(result.ok,true);
  assert.ok(result.payload.session_id);
  assert.ok(fs.existsSync(path.join(root,'agent','sessions',result.payload.session_id,'metadata.json')));
  console.log(JSON.stringify({status:'passed',root,serverPort,gatewayPort,session:result.payload.session_id}));
}finally{
  for(const child of children.reverse()){
    if(child.exitCode!==null)continue;
    child.kill('SIGTERM');
    const timer=setTimeout(()=>child.kill('SIGKILL'),5000);
    await new Promise(resolve=>child.once('exit',resolve));clearTimeout(timer);
  }
}
