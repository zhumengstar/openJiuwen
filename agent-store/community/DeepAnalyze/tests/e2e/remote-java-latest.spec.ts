import {test,expect} from '@playwright/test';
import {execFileSync} from 'node:child_process';
const java=process.env.LATEST_JAVA_URL??'http://localhost:8195';
function frames(body:string){return body.split(/\n\n+/).flatMap(block=>{const lines=block.split('\n');const event=lines.find(line=>line.startsWith('event:'))?.slice(6).trim();const data=lines.find(line=>line.startsWith('data:'))?.slice(5).trim();return event&&data?[{event,data:JSON.parse(data)}]:[];});}
function materialized(name:string,present:boolean){for(const file of ['SKILL.md','.da-materialized'])execFileSync('docker',['exec','deepanalyze-java-latest','test',...(present?['-f']:['!','-e']),'/app/data/latest-skills/'+name+'/'+file]);}

test('latest Java readiness and tool catalog expose shared PG and startup plugin',async({request})=>{
 const ready=await request.get(java+'/ready');expect(ready.ok()).toBeTruthy();expect((await ready.json()).components.pg).toBe('up');
 const catalog=await request.get('/api/agents/tools');expect(catalog.ok()).toBeTruthy();expect((await catalog.json()).tools.some((tool:any)=>tool.name==='synthetic_plugin_echo')).toBe(true);
});

test('latest Java Node plugin executes through browser and persists after refresh',async({page,request})=>{
 const created=await request.post('/api/sessions',{data:{title:'synthetic latest Java plugin verification'}});expect(created.ok()).toBeTruthy();const session=await created.json();
 try{
  await page.goto(`/#/sessions/${session.id}`);
  await page.locator('textarea').first().fill('You must call synthetic_plugin_echo exactly once. Then report its exact returned result. Do not use any other tool and do not ask questions.');
  await page.locator('textarea').first().press('Enter');
  const allow=page.getByRole('button',{name:'允许',exact:true});
  await expect(allow).toBeVisible({timeout:60000});await allow.click();
  await page.getByRole('button',{name:'Send',exact:true}).click();
  await expect(page.locator('main')).toContainText('synthetic_plugin_execution_ok',{timeout:60000});
  await expect.poll(async()=>{const tasks=await(await request.get(`/api/agents/tasks/${session.id}`)).json();return tasks.some((task:any)=>task.status==='completed');},{timeout:15000}).toBe(true);
  const messages=await(await request.get(`/api/sessions/${session.id}/messages`)).json();
  const assistant=[...messages].reverse().find((message:any)=>message.role==='assistant');
  const metadata=typeof assistant.metadata==='string'?JSON.parse(assistant.metadata):assistant.metadata;
  const replay=await request.get(`/api/agents/stream/${metadata.taskId}`,{timeout:15000});expect(replay.ok()).toBeTruthy();
  const events=frames(await replay.text());
  const calls=events.filter(e=>e.event==='tool_call'&&e.data.toolName==='synthetic_plugin_echo');expect(calls).toHaveLength(1);
  const result=events.find(e=>e.event==='tool_result'&&e.data.id===calls[0].data.id&&e.data.output?.includes('synthetic_plugin_execution_ok'));
  expect(result).toBeDefined();expect(result!.data.toolName).toBe('synthetic_plugin_echo');
  const output=JSON.parse(result!.data.output);expect(output.error).toBeFalsy();expect(output.isError).not.toBe(true);
  const done=events.filter(e=>e.event==='done'&&e.data.status==='completed');expect(done).toHaveLength(1);
  await page.reload();await expect(page.locator('main')).toContainText('synthetic_plugin_execution_ok');
 }
 finally{await request.delete(`/api/sessions/${session.id}`);}
});

test('latest Java reconciles a shared PG skill and removes its materialized copy after deletion',async({request})=>{
 const name=`synthetic_latest_skill_${Date.now()}`;const created=await request.post('/api/agent-skills',{data:{name,description:'Synthetic latest skill reconciliation test',prompt:'Only when explicitly invoked, reply synthetic_latest_skill_ok.',isActive:true}});expect(created.ok()).toBeTruthy();const skill=await created.json();
 try{const reconcile=await request.post(java+'/api/agents/skills/reconcile',{headers:{'X-Da-Tenant-Id':'default-user'},data:{names:[name],reason:'synthetic verification'}});expect(reconcile.ok()).toBeTruthy();expect((await reconcile.json()).status).toBe('ok');materialized(name,true);const remote=await request.get(java+`/api/agents/skills/${skill.id}`,{headers:{'X-Da-Tenant-Id':'default-user'}});expect(remote.ok()).toBeTruthy();expect((await remote.json()).name).toBe(name);}
 finally{await request.delete(`/api/agent-skills/${skill.id}`);const removed=await request.post(java+'/api/agents/skills/reconcile',{data:{names:[name],reason:'synthetic cleanup'}});expect(removed.ok()).toBeTruthy();expect((await removed.json()).status).toBe('ok');materialized(name,false);}
});
