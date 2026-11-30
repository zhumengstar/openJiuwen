import {test,expect,type APIRequestContext} from '@playwright/test';
import pg from 'pg';
const sessions:string[]=[];
async function session(request:APIRequestContext,label:string){const r=await request.post('/api/sessions',{data:{title:`synthetic extended ${label}`}});expect(r.ok()).toBeTruthy();const s=await r.json();sessions.push(s.id);return s.id as string;}
let db:pg.Pool|undefined;let syntheticTeamId:string|undefined;
async function syntheticTeam(){
  const database=process.env.PG_DATABASE;
  const password=process.env.PG_PASSWORD;
  if(!database)throw new Error('PG_DATABASE must explicitly point to the same logical database as the backend');
  if(!password)throw new Error('PG_PASSWORD must be set explicitly for coordinated E2E verification');
  db??=new pg.Pool({host:process.env.PG_HOST??'localhost',port:Number(process.env.PG_PORT??5432),database,user:process.env.PG_USER??'deepanalyze',password,max:1});
  const id=`synthetic_team_${Date.now()}`;syntheticTeamId=id;
  await db.query(`INSERT INTO agent_teams(id,name,description,mode,is_active,cross_review,enable_skills,model_config) VALUES($1,$2,$3,'pipeline',true,false,false,NULL)`,[id,`Synthetic team ${id}`,'Synthetic remote-only coordinated run verification']);
  await db.query(`INSERT INTO agent_team_members(id,team_id,role,system_prompt,task,perspective,depends_on,condition_config,tools,sort_order) VALUES($1,$2,$3,$4,$5,NULL,'[]'::jsonb,NULL,'[]'::jsonb,0)`,[`${id}_member`,id,'responder','Reply exactly synthetic_coordinator_ok. Do not use tools. Do not ask the user questions.','Reply exactly synthetic_coordinator_ok.']);
  return id;
}
test.afterAll(async({request})=>{for(const id of sessions)await request.delete(`/api/sessions/${id}`);if(syntheticTeamId)await db?.query('DELETE FROM agent_teams WHERE id=$1',[syntheticTeamId]);await db?.end();});

test('two browser sessions keep concurrent responses isolated',async({browser,request})=>{
  const a=await session(request,'parallel_a'),b=await session(request,'parallel_b');
  const pa=await browser.newPage(),pb=await browser.newPage();
  try{
    await Promise.all([pa.goto(`/#/sessions/${a}`),pb.goto(`/#/sessions/${b}`)]);
    for(const [page,marker]of [[pa,'synthetic_alpha_ok'],[pb,'synthetic_beta_ok']] as const){await page.locator('textarea').first().fill(`Reply exactly ${marker} without tools.`);}
    await Promise.all([pa.locator('textarea').first().press('Enter'),pb.locator('textarea').first().press('Enter')]);
    await expect(pa.locator('main')).toContainText('synthetic_alpha_ok',{timeout:90000});await expect(pb.locator('main')).toContainText('synthetic_beta_ok',{timeout:90000});
    await expect(pa.locator('main')).not.toContainText('synthetic_beta_ok');await expect(pb.locator('main')).not.toContainText('synthetic_alpha_ok');
    await Promise.all([pa.reload(),pb.reload()]);await expect(pa.locator('main')).toContainText('synthetic_alpha_ok');await expect(pb.locator('main')).toContainText('synthetic_beta_ok');
  }finally{await pa.close();await pb.close();}
});

test('conversation continues across two real remote turns',async({request})=>{
  const id=await session(request,'memory');
  for(const input of ['Remember the synthetic marker amber_742. Reply acknowledged.','What synthetic marker did I ask you to remember? Reply only that marker.']){
    const r=await request.post('/api/agents/run',{data:{sessionId:id,input},timeout:90000});expect(r.ok()).toBeTruthy();const result=await r.json();expect(result.status).toBe('completed');if(input.startsWith('What'))expect(result.output).toContain('amber_742');
  }
});

test('two concurrent runs in one session keep distinct task identities and outputs',async({request})=>{
 const id=await session(request,'same_session_parallel');const markers=['synthetic_parallel_one','synthetic_parallel_two'];
 const results=await Promise.all(markers.map(async marker=>{const r=await request.post('/api/agents/run-stream',{data:{sessionId:id,input:`Reply exactly ${marker} and do not use tools.`},timeout:90000});expect(r.ok()).toBeTruthy();const body=await r.text();expect(body).toContain('"status":"completed"');expect(body).toContain(marker);return body.match(/"taskId":"([^"]+)"/)?.[1];}));
 expect(new Set(results).size).toBe(2);const messages=await(await request.get(`/api/sessions/${id}/messages`)).json();for(const marker of markers)expect(JSON.stringify(messages)).toContain(marker);
});

test('real Java multi-question interaction requires both answers and survives refresh',async({page,request})=>{
  const id=await session(request,'multi_question');await page.goto(`/#/sessions/${id}`);
  await page.locator('textarea').first().fill('Call ask_user exactly once with two questions. First question: "Synthetic first choice?", options "Choice A" and "Choice B". Second question: "Synthetic second choice?", options "Choice C" and "Choice D". Wait for both answers. After receiving both reply exactly structured_answer_ok.');await page.locator('textarea').first().press('Enter');
  await expect(page.getByRole('button',{name:'Choice A',exact:true})).toBeVisible({timeout:90000});await page.getByRole('button',{name:'Choice A',exact:true}).click();await expect(page.getByRole('button',{name:'Send',exact:true})).toBeDisabled();await page.getByRole('button',{name:'Choice C',exact:true}).click();await page.getByRole('button',{name:'Send',exact:true}).click();await expect(page.locator('main')).toContainText('structured_answer_ok',{timeout:90000});await page.reload();await expect(page.locator('main')).toContainText('structured_answer_ok');
});

test('synthetic skill CRUD, package upload and browser listing persist',async({page,request})=>{
  const name=`synthetic_skill_${Date.now()}`;const r=await request.post('/api/agent-skills',{data:{name,prompt:'Reply exactly synthetic_skill_ok.',description:'Synthetic verification skill',isActive:false}});expect(r.status()).toBe(201);const skill=await r.json();
  try{
    const upload=await request.post(`/api/agent-skills/${skill.id}/package`,{multipart:{files:{name:'synthetic.txt',mimeType:'text/plain',buffer:Buffer.from('Synthetic package fixture only.')}}});expect(upload.ok()).toBeTruthy();
    const tree=await(await request.get(`/api/agent-skills/${skill.id}/package`)).json();expect(JSON.stringify(tree)).toContain('synthetic.txt');
    await page.goto('/');await page.getByTitle('技能库',{exact:true}).click();await expect(page.getByText(name,{exact:false}).first()).toBeVisible();
  }finally{await request.delete(`/api/agent-skills/${skill.id}`);}
  expect((await request.get(`/api/agent-skills/${skill.id}`)).status()).toBe(404);
});

test('manual skill executes through Java shared PG and persists its task',async({request})=>{
  const id=await session(request,'skill_run');const r=await request.post('/api/agent-skills',{data:{name:`synthetic_run_${Date.now()}`,prompt:'Reply exactly synthetic_skill_run_ok and do not use tools.',isActive:true}});expect(r.ok()).toBeTruthy();const skill=await r.json();
  try{const run=await request.post('/api/agents/run-skill',{data:{sessionId:id,skillId:skill.id,useAgentSkills:true,input:'Execute the skill.'},timeout:90000});expect(run.ok()).toBeTruthy();const result=await run.json();expect(result.status).toBe('completed');expect(result.output).toContain('synthetic_skill_run_ok');const task=await(await request.get(`/api/agents/task/${result.taskId}`)).json();expect(task.status).toBe('completed');}finally{await request.delete(`/api/agent-skills/${skill.id}`);}
});

test('skill waiting for an answer is not reported as completed',async({request})=>{
  test.setTimeout(180000);
  const id=await session(request,'skill_wait');const created=await request.post('/api/agent-skills',{data:{name:`synthetic_wait_${Date.now()}`,prompt:'You must call ask_user and ask "Synthetic skill choice?" with options A and B. Wait for my answer.',isActive:true}});expect(created.ok()).toBeTruthy();const skill=await created.json();let taskId:string|undefined;
  try{const run=await request.post('/api/agents/run-skill',{data:{sessionId:id,skillId:skill.id,useAgentSkills:true,input:'Execute the skill.'},timeout:180000});expect(run.ok()).toBeTruthy();const result=await run.json();taskId=result.taskId;expect(result.status).toBe('awaiting_answer');expect(result.question).toBeTruthy();const cancel=await request.post(`/api/agents/cancel/${taskId}`);expect(cancel.ok()).toBeTruthy();}finally{if(taskId)await request.post(`/api/agents/cancel/${taskId}`);await request.delete(`/api/agent-skills/${skill.id}`);}
});

test('coordinated run returns a real parent ID and reaches a terminal result',async({page,request})=>{
  test.setTimeout(180000);const id=await session(request,'coordinator');const teamId=await syntheticTeam();const r=await request.post('/api/agents/run-coordinated',{data:{sessionId:id,input:'Coordinate the smallest possible task. Produce exactly synthetic_coordinator_ok. Do not ask the user questions.',teamId}});expect(r.ok()).toBeTruthy();const started=await r.json();expect(started.taskId).toBeTruthy();expect(started.taskId).not.toBe('pending');
  await expect.poll(async()=>{const task=await(await request.get(`/api/agents/task/${started.taskId}`)).json();return task.status;},{timeout:150000,intervals:[1000,2000,5000]}).toBe('completed');
  const taskRows=(await db!.query('SELECT engine_task_id FROM agent_tasks WHERE id=$1',[started.taskId])).rows;expect(taskRows[0]?.engine_task_id).toBeTruthy();
  const workflowResponse=await request.get(`/api/sessions/${id}/workflows`);expect(workflowResponse.ok()).toBeTruthy();const workflowPayload=await workflowResponse.json();expect(workflowPayload.sessionId).toBe(id);expect(Array.isArray(workflowPayload.workflows)).toBe(true);expect(workflowPayload.workflows.length).toBeGreaterThan(0);
  expect(workflowPayload.workflows.some((workflow:any)=>workflow.parentTaskId===taskRows[0]?.engine_task_id)).toBe(true);
  await page.goto(`/#/sessions/${id}`);await expect(page.locator('main')).toContainText('synthetic_coordinator_ok',{timeout:20000});
});

test('disabled MCP configuration CRUD does not affect other servers',async({request})=>{
  const id=`synthetic_mcp_${Date.now()}`;const r=await request.post('/api/mcp',{data:{id,name:'Synthetic disabled MCP',type:'sse',url:'http://127.0.0.1:9/synthetic',enabled:false}});expect(r.ok()).toBeTruthy();
  try{const list=await(await request.get('/api/mcp')).json();expect(list.some((s:any)=>s.id===id&&s.enabled===false)).toBe(true);expect((await request.post('/api/mcp/connect/synthetic_nonexistent')).status()).toBe(404);}finally{expect((await request.delete(`/api/mcp/${id}`)).ok()).toBeTruthy();}
});

test('cron validation and disabled synthetic job lifecycle',async({request})=>{
  expect((await(await request.post('/api/cron/validate',{data:{schedule:'invalid cron'}})).json()).valid).toBe(false);
  const r=await request.post('/api/cron/jobs',{data:{name:'synthetic disabled schedule',schedule:'0 0 1 1 *',message:'Reply synthetic_cron_ok.',enabled:false}});expect(r.status()).toBe(201);const job=await r.json();
  try{const read=await(await request.get(`/api/cron/jobs/${job.id}`)).json();expect(read.enabled).toBe(false);const edit=await request.put(`/api/cron/jobs/${job.id}`,{data:{name:'synthetic disabled schedule updated'}});expect(edit.ok()).toBeTruthy();}finally{expect((await request.delete(`/api/cron/jobs/${job.id}`)).ok()).toBeTruthy();}
});

test('manual cron trigger actually executes Java and stores a completed task',async({request})=>{
 const id=await session(request,'cron_execution');const r=await request.post('/api/cron/jobs',{data:{name:'synthetic manual cron',schedule:'0 0 1 1 *',sessionId:id,message:'Reply exactly synthetic_cron_execution_ok without tools.',enabled:false,deliverResponse:false}});expect(r.status()).toBe(201);const job=await r.json();
 try{expect((await request.post(`/api/cron/jobs/${job.id}/run`)).ok()).toBeTruthy();await expect.poll(async()=>{const current=await(await request.get(`/api/cron/jobs/${job.id}`)).json();return current.lastStatus;},{timeout:90000,intervals:[500,1000,2000]}).toBe('success');const tasks=await(await request.get(`/api/agents/tasks/${id}`)).json();expect(JSON.stringify(tasks)).toContain('synthetic_cron_execution_ok');}
 finally{await request.delete(`/api/cron/jobs/${job.id}`);}
});

test('isolated provider CRUD and failed connectivity preserve existing model defaults',async({request})=>{
 const id=`synthetic_provider_${Date.now()}`;const before=await(await request.get('/api/settings/defaults')).json();const provider={id,name:'Synthetic unreachable provider',type:'openai',endpoint:'http://127.0.0.1:9/v1',apiKey:'synthetic-only-not-a-real-key',model:'synthetic-model',supportsToolUse:false,enabled:false};
 try{expect((await request.put(`/api/settings/providers/${id}`,{data:provider})).ok()).toBeTruthy();expect((await(await request.get(`/api/settings/providers/${id}`)).json()).enabled).toBe(false);const check=await request.post(`/api/settings/providers/${id}/test`,{timeout:30000});expect(check.ok()).toBeTruthy();expect((await check.json()).success).toBe(false);expect(await(await request.get('/api/settings/defaults')).json()).toEqual(before);}
 finally{await request.delete(`/api/settings/providers/${id}`);}
 expect((await request.get(`/api/settings/providers/${id}`)).status()).toBe(404);
});

test('settings saves expose remote apply confirmation rather than silently claiming success',async({request,page})=>{
  for(const path of ['/api/settings/agent','/api/settings/evolution','/api/settings/hooks']){const original=await(await request.get(path)).json();const saved=await request.put(path,{data:original});expect(saved.ok()).toBeTruthy();const result=await saved.json();expect(typeof result.applied).toBe('boolean');}
  await page.goto('/');await page.getByTitle('设置',{exact:true}).click();await expect(page.locator('body')).not.toContainText('Unexpected Application Error');
});

test('synthetic image media upload and original download round trip',async({request})=>{
  const id=await session(request,'media');const image=Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aWQ0AAAAASUVORK5CYII=','base64');
  const r=await request.post(`/api/sessions/${id}/media`,{multipart:{file:{name:'synthetic_pixel.png',mimeType:'image/png',buffer:image}}});expect(r.ok()).toBeTruthy();const media=await r.json();expect(media.mediaId).toBeTruthy();const original=await request.get(`/api/sessions/${id}/media/${media.mediaId}?type=original`);expect(original.ok()).toBeTruthy();expect((await original.body()).length).toBeGreaterThan(0);
});

test('real push_content tool card is preserved in browser after refresh',async({page,request})=>{
 const id=await session(request,'report_card');const r=await request.post('/api/agents/run-stream',{data:{sessionId:id,input:'You must call push_content to create one markdown card titled Synthetic verification report. Its markdown content must contain the exact marker synthetic_report_card_ok. Do not just print the markdown as a chat response. Do not ask questions. Finish after creating the card.'},timeout:120000});expect(r.ok()).toBeTruthy();const body=await r.text();expect(body).toContain('push_content');
 const messages=await(await request.get(`/api/sessions/${id}/messages`)).json();const assistant=[...messages].reverse().find((m:any)=>m.role==='assistant');const meta=typeof assistant.metadata==='string'?JSON.parse(assistant.metadata):assistant.metadata;expect(JSON.stringify(assistant.pushedContents??meta?.pushedContents)).toContain('synthetic_report_card_ok');
 await page.goto(`/#/sessions/${id}`);await expect(page.getByText('Synthetic verification report',{exact:false}).first()).toBeVisible();await page.reload();await expect(page.getByText('Synthetic verification report',{exact:false}).first()).toBeVisible();
});

test('real Java subagent execution produces persistent workflow or tool events',async({request})=>{
 test.setTimeout(180000);const id=await session(request,'subagent');const r=await request.post('/api/agents/run-stream',{data:{sessionId:id,input:'Use delegate_task to ask exactly one subagent to reply synthetic_subagent_ok. Wait for its result using task_output if needed, then report its exact answer. Do not ask the user questions.'},timeout:150000});expect(r.ok()).toBeTruthy();const body=await r.text();expect(body).toContain('delegate_task');expect(body).toContain('synthetic_subagent_ok');expect(body).toContain('"status":"completed"');const messages=await(await request.get(`/api/sessions/${id}/messages`)).json();const assistant=[...messages].reverse().find((m:any)=>m.role==='assistant');expect(JSON.stringify(assistant)).toContain('delegate_task');
});

test('unknown task and malformed controls reject without side effects',async({request})=>{
  expect((await request.post('/api/agents/run',{data:{}})).status()).toBe(400);
  expect((await request.post('/api/agents/run-stream',{data:{sessionId:'synthetic_missing',input:'test'}})).status()).toBe(404);
  for(const action of ['cancel','inject','message']){const r=await request.post(`/api/agents/${action}/synthetic_missing`,{data:{message:'synthetic',answer:'A'}});expect([400,404]).toContain(r.status());}
  expect((await request.get('/api/agents/stream/synthetic_missing')).status()).toBe(404);
});
