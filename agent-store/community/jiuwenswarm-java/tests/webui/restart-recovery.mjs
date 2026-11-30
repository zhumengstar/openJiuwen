import {chromium,expect} from '@playwright/test';
import fs from 'node:fs';
import path from 'node:path';
import assert from 'node:assert/strict';

const root=process.env.WEBUI_TEST_ROOT;
if(!root)throw new Error('Set WEBUI_TEST_ROOT to a completed browser acceptance directory');
const sessionsRoot=path.join(root,'data','agent','sessions');
const sessions=fs.readdirSync(sessionsRoot).flatMap(name=>{
  const file=path.join(sessionsRoot,name,'metadata.json');
  return fs.existsSync(file)?[JSON.parse(fs.readFileSync(file,'utf8'))]:[];
});
// The approval regression also creates a Team Code session; select the member-task fixture explicitly.
const team=sessions.find(s=>s.mode==='team'&&s.work_mode==='code'
  &&path.basename(s.project_dir??'').startsWith('code-team-'));
const agent=sessions.find(s=>s.mode==='agent'&&s.work_mode==='code'
  &&path.basename(s.project_dir??'').startsWith('code-agent-'));
assert.ok(team&&agent);
const browser=await chromium.launch();
try{
  const page=await browser.newPage({viewport:{width:1440,height:1000}});
  const events=[];
  page.on('websocket',ws=>ws.on('framereceived',({payload})=>{
    try{events.push(JSON.parse(payload.toString()));}catch{}
  }));
  const base=process.env.WEBUI_TEST_URL??'http://127.0.0.1:5274';
  await page.goto(base);
  await page.getByTestId('chat-panel-input').waitFor();
  const rpc=(method,params={})=>page.evaluate(async({method,params})=>{
    const {webRequest}=await import('/src/services/webClient.ts');return webRequest(method,params);
  },{method,params});
  const models=await rpc('models.list');
  assert.equal(models.active_model,agent.model);
  await page.getByRole('button',{name:'工作',exact:true}).click();
  await page.getByText('Code',{exact:true}).click();
  await page.goto(`${base}/chat/${team.session_id}`);
  await expect(page.getByTestId('tool-panel-team-members-pane').getByText(/fixture-worker/).first()).toBeVisible();
  const snapshot=await rpc('team.snapshot',{session_id:team.session_id});
  assert.equal(snapshot.members_source,'db');
  assert.match(JSON.stringify(snapshot.tasks),/Fixture file task/);
  assert.equal(fs.readFileSync(path.join(team.project_dir,'member.md'),'utf8'),'LOCAL_FILE_OK');
  await expect(page.getByTestId('chat-panel-input-send')).not.toHaveAttribute('data-variant','stop',{timeout:10000});
  await page.screenshot({path:path.join(root,'team-after-server-restart.png'),fullPage:true});
  await page.goto(`${base}/chat/${agent.session_id}`);
  await expect(page.getByText('LOCAL_FILE_OK').first()).toBeVisible();
  await expect(page.getByTestId('code-mode-changes-card').first()).toBeVisible();
  const requestOffset=(await (await fetch('http://127.0.0.1:18394/requests')).json()).length;
  await page.getByTestId('chat-panel-input').fill('fixture:resume-context');
  await page.getByTestId('chat-panel-input-send').click();
  await expect.poll(()=>events.some(e=>e.event==='chat.final'&&e.payload?.session_id===agent.session_id),{timeout:15000}).toBe(true);
  const requests=await (await fetch('http://127.0.0.1:18394/requests')).json();
  const resumedRequests=requests.slice(requestOffset);
  assert.ok(resumedRequests.some(r=>r.messages?.some(m=>m.role==='tool'&&m.content.includes('LOCAL_FILE_OK'))));
  assert.ok(resumedRequests.some(r=>r.messages?.some(m=>m.role==='assistant'&&m.tool_calls?.length)));
  await page.screenshot({path:path.join(root,'agent-after-server-restart.png'),fullPage:true});
  console.log(JSON.stringify({status:'passed',model:models.active_model,team:team.session_id,agent:agent.session_id}));
}finally{await browser.close();}
