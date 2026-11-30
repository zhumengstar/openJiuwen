import { test, expect } from '@playwright/test';
import fs from 'node:fs';
import path from 'node:path';
import {execFileSync} from 'node:child_process';

const root = process.env.WEBUI_TEST_ROOT;
const receivedFrames = new WeakMap();
test.beforeEach(async ({page}) => {
  const frames=[];
  receivedFrames.set(page,frames);
  page.on('websocket',ws=>ws.on('framereceived',({payload})=>{
    try { frames.push(JSON.parse(payload.toString())); } catch {}
  }));
  const skip = page.getByTestId('model-setup-guide-skip');
  await page.addLocatorHandler(skip,async()=>{ await skip.click(); });
  await page.goto('/');
  await page.getByTestId('chat-panel-input').waitFor();
});
test.afterEach(async({page,request},info)=>{
  await info.attach('received-protocol',{body:JSON.stringify(receivedFrames.get(page)),contentType:'application/json'});
  await info.attach('fixture-model-requests',{body:await (await request.get('http://127.0.0.1:18394/requests')).body(),contentType:'application/json'});
});
async function rpc(page, method, params = {}) {
  return page.evaluate(async ({method,params}) => {
    const {webRequest} = await import('/src/services/webClient.ts');
    return webRequest(method,params);
  },{method,params});
}
function capture(page) {
  const events=[];
  page.on('websocket', ws => ws.on('framereceived',({payload})=> {
    try { const frame=JSON.parse(payload.toString());if(frame.type==='event')events.push(frame); } catch {}
  }));
  return events;
}

test('model JSON import persists, selects default, and survives refresh without exposing key', async ({page}) => {
  const modelName=`fixture-${Date.now()}`;
  await page.getByTestId('session-sidebar-nav-item').filter({hasText:'设置'}).click();
  await page.getByTestId('settings-nav-button').filter({hasText:'模型'}).click();
  await page.getByTestId('settings-models-import-input').setInputFiles({name:'model.json',mimeType:'application/json',
    buffer:Buffer.from(JSON.stringify([`initial-${Date.now()}`,modelName].map(name=>({
      MODEL_NAME:name,API_BASE:'http://127.0.0.1:18394/v1',
      API_KEY:'local-import-secret',MODEL_PROVIDER:'OpenAI'}))))});
  await expect(page.getByTestId('settings-models-card-title').filter({hasText:modelName})).toBeVisible();
  const card=page.getByTestId('settings-models-card').filter({hasText:modelName});
  await card.getByTestId('settings-models-card-set-primary-btn').click();
  const confirm=page.getByRole('dialog').getByRole('button',{name:/确认|确定|Confirm/});
  if(await confirm.isVisible())await confirm.click();
  await expect.poll(async()=> (await rpc(page,'models.list')).active_model).toBe(modelName);
  await page.reload();
  const response=await rpc(page,'models.list');
  expect(response.active_model).toBe(modelName);
  expect(JSON.stringify(response)).not.toContain('local-import-secret');
});

test('real Core tool loop streams events and restores file history in the correct project', async ({page,request}, info) => {
  test.skip(!root,'Set WEBUI_TEST_ROOT to an isolated temporary directory');
  const projectDir=fs.mkdtempSync(path.join(root,'project-'));
  const project=await rpc(page,'project.create',{name:path.basename(projectDir),project_dir:projectDir,work_mode:'work'});
  const session=await rpc(page,'session.create',{create_token:crypto.randomUUID(),mode:'agent',work_mode:'work',
    project_id:project.project_id,project_dir:projectDir});
  const events=capture(page);
  await page.goto(`/chat/${session.session_id}`);
  await page.getByTestId('chat-panel-input').fill('fixture:write');
  await page.getByTestId('chat-panel-input-send').click();
  await expect.poll(()=>events.filter(e=>e.event==='chat.final').length,{timeout:60000}).toBe(1);
  const calls=events.filter(e=>e.event==='chat.tool_call');
  const results=events.filter(e=>e.event==='chat.tool_result');
  expect(calls.map(e=>e.payload.tool_call_id)).toEqual(['call-write','call-read']);
  expect(results.map(e=>e.payload.tool_call_id)).toEqual(['call-write','call-read']);
  expect(results.every(e=>e.payload.success)).toBe(true);
  const streamEvents=events.filter(e=>e.payload?.stream_id && Number.isInteger(e.payload.seq));
  expect(streamEvents.length).toBeGreaterThan(3);
  const sequences=streamEvents.map(e=>e.payload.seq);
  expect(sequences).toEqual([...sequences].sort((a,b)=>a-b));
  expect(new Set(sequences).size).toBe(sequences.length);
  expect(fs.readFileSync(path.join(projectDir,'fixture.md'),'utf8')).toBe('LOCAL_FILE_OK');
  expect(events.some(e=>e.event==='chat.reasoning')).toBe(true);
  const modelRequests=await (await request.get('http://127.0.0.1:18394/requests')).json();
  const actual=modelRequests.filter(r=>r.messages?.some(m=>JSON.stringify(m.content).includes(projectDir)));
  expect(actual.length).toBeGreaterThanOrEqual(3);
  expect(actual[0].tools.some(t=>t.function.name==='write_file')).toBe(true);
  expect(actual.some(r=>r.messages.some(m=>m.role==='tool'&&m.tool_call_id==='call-write'))).toBe(true);
  expect(actual.at(-1).model).toBe((await rpc(page,'models.list')).active_model);
  await page.reload();
  await expect(page.getByText('LOCAL_FILE_OK').first()).toBeVisible({timeout:15000});
  await info.attach('event-summary',{body:JSON.stringify(events.map(e=>({event:e.event,id:e.payload?.tool_call_id}))),contentType:'application/json'});
});

test('initial HTTP contracts are real Java responses and Vite cannot read an unbound file', async ({request}) => {
  expect((await (await request.get('/api/capabilities')).json()).backend).toBe('java');
  expect((await (await request.get('/api/v1/auth/status')).json()).islogin).toBe(false);
  expect((await (await request.get('/api/application-plugins')).json()).plugins).toEqual([]);
  expect((await request.get('/file-api/file-content?path=/etc/passwd')).status()).toBe(403);
});

test('server directory picker creates and selects an existing backend directory',async({page})=>{
  test.skip(!root,'Set WEBUI_TEST_ROOT to an isolated temporary directory');
  const parent=fs.mkdtempSync(path.join(root,'data','agent','workspace','directory-'));
  await page.evaluate(async path=>{
    const {openServerDirectoryPicker}=await import('/src/features/workspace/openServerDirectoryPicker.tsx');
    window.directorySelection=openServerDirectoryPicker(path);
  },parent);
  await expect(page.getByTestId('workspace-directory-picker')).toBeVisible();
  await page.getByTestId('workspace-directory-new-name').fill('project with spaces');
  await page.getByTestId('workspace-directory-create').click();
  await expect.poll(()=>fs.existsSync(path.join(parent,'project with spaces'))).toBe(true);
  await expect(page.getByTestId('workspace-directory-select')).toBeEnabled();
  await page.getByTestId('workspace-directory-select').click();
  const selection=await page.evaluate(()=>window.directorySelection);
  expect(selection.ok).toBe(true);
  expect(selection.path).toBe(path.join(parent,'project with spaces'));
});

test('stop closes a live streamed generation before its normal final chunk',async({page})=>{
  const session=await rpc(page,'session.create',{create_token:crypto.randomUUID(),mode:'agent',work_mode:'work'});
  const events=capture(page);
  await page.goto(`/chat/${session.session_id}`);
  await page.getByTestId('chat-panel-input').fill('fixture:slow');
  await page.getByTestId('chat-panel-input-send').click();
  await expect.poll(()=>events.some(e=>e.event==='chat.delta')).toBe(true);
  await expect(page.getByTestId('chat-panel-input-send')).toHaveAttribute('data-variant','stop');
  await page.getByTestId('chat-panel-input-send').click();
  await expect.poll(()=>events.filter(e=>e.event==='chat.final').length).toBe(1);
  expect(events.find(e=>e.event==='chat.final').payload.cancelled).toBe(true);
});

test('default permission profile asks before executing a project command',async({page,request},info)=>{
  test.skip(!root,'Set WEBUI_TEST_ROOT to an isolated temporary directory');
  await rpc(page,'config.set',{permissions_profile:'default'});
  expect((await rpc(page,'config.get')).permissions_enabled).toBe('true');
  const projectDir=fs.mkdtempSync(path.join(root,'approval-'));
  const project=await rpc(page,'project.create',{name:path.basename(projectDir),project_dir:projectDir,work_mode:'work'});
  const session=await rpc(page,'session.create',{create_token:crypto.randomUUID(),mode:'agent',work_mode:'work',project_id:project.project_id,project_dir:projectDir});
  const events=capture(page);
  await page.goto(`/chat/${session.session_id}`);
  await page.getByTestId('chat-panel-input').fill('fixture:command');
  await page.getByTestId('chat-panel-input-send').click();
  await expect(page.getByTestId('interaction-slot-auth-prompt')).toBeVisible({timeout:15000});
  expect(fs.existsSync(path.join(projectDir,'approval.txt'))).toBe(false);
  await page.screenshot({path:path.join(root,'command-approval.png')});
  await page.getByTestId('interaction-slot-auth-action-button').filter({hasText:/允许|Allow/}).click();
  await expect.poll(()=>fs.existsSync(path.join(projectDir,'approval.txt')),{timeout:15000}).toBe(true);
  expect(fs.readFileSync(path.join(projectDir,'approval.txt'),'utf8')).toBe('LOCAL_APPROVED');
  await expect.poll(()=>events.some(e=>e.event==='chat.final'),{timeout:15000}).toBe(true);
  expect(events.filter(e=>e.event==='chat.tool_result'&&e.payload.tool_call_id==='command-one')).toHaveLength(1);
  const modelRequests=await (await request.get('http://127.0.0.1:18394/requests')).json();
  expect(modelRequests.some(r=>r.messages?.some(m=>m.role==='tool'&&m.tool_call_id==='command-one'))).toBe(true);
  await info.attach('approval-events',{body:JSON.stringify(events.map(e=>({event:e.event,id:e.payload?.tool_call_id}))),contentType:'application/json'});
});

test('rejecting an approval preserves an explicit failed tool result without side effects',async({page,request})=>{
  test.skip(!root,'Set WEBUI_TEST_ROOT to an isolated temporary directory');
  await rpc(page,'config.set',{permissions_profile:'default'});
  const projectDir=fs.mkdtempSync(path.join(root,'rejected-'));
  const project=await rpc(page,'project.create',{name:path.basename(projectDir),project_dir:projectDir,work_mode:'work'});
  const session=await rpc(page,'session.create',{create_token:crypto.randomUUID(),mode:'agent',work_mode:'work',project_id:project.project_id,project_dir:projectDir});
  const events=capture(page);
  await page.goto(`/chat/${session.session_id}`);
  await page.getByTestId('chat-panel-input').fill('fixture:command');
  await page.getByTestId('chat-panel-input-send').click();
  await expect(page.getByTestId('interaction-slot-auth-prompt')).toBeVisible();
  await page.locator('[data-testid="interaction-slot-auth-action-button"][data-variant="reject"]').click();
  await expect.poll(()=>events.some(e=>e.event==='chat.final'),{timeout:15000}).toBe(true);
  expect(fs.existsSync(path.join(projectDir,'approval.txt'))).toBe(false);
  const result=events.find(e=>e.event==='chat.tool_result'&&e.payload.tool_call_id==='command-one');
  expect(result?.payload.success).toBe(false);
  const modelRequests=await (await request.get('http://127.0.0.1:18394/requests')).json();
  expect(modelRequests.some(r=>r.messages?.some(m=>m.role==='tool'&&m.content.includes('PERMISSION_DENIED')))).toBe(true);
});

test('Team Code approval resumes its member through Gateway without a second chat turn', async ({page}, info) => {
  test.skip(!root, 'Set WEBUI_TEST_ROOT to an isolated temporary directory');
  await rpc(page, 'config.set', {permissions_profile: 'default'});
  const projectDir = fs.mkdtempSync(path.join(root, 'team-code-approval-'));
  execFileSync('git', ['init', '-q', projectDir]);
  const project = await rpc(page, 'project.create', {
    name: path.basename(projectDir), project_dir: projectDir, work_mode: 'code',
  });
  const session = await rpc(page, 'session.create', {
    create_token: crypto.randomUUID(), mode: 'team', work_mode: 'code',
    project_id: project.project_id, project_dir: projectDir,
  });
  const events = capture(page);
  await page.goto(`/chat/${session.session_id}`);
  await page.getByTestId('chat-panel-input').fill('fixture:command');
  await page.getByTestId('chat-panel-input-send').click();
  await expect(page.getByTestId('interaction-slot-auth-prompt')).toBeVisible({timeout: 15000});
  expect(fs.existsSync(path.join(projectDir, 'approval.txt'))).toBe(false);
  const approval = events.find(event => event.event === 'chat.ask_user_question');
  expect(approval.payload.member_id).toBeTruthy();
  expect(approval.payload.questions[0].card_id).toBeTruthy();
  await page.getByTestId('interaction-slot-auth-head').click();
  await expect(page.getByTestId('interaction-slot-auth-prompt')).toContainText('LOCAL_APPROVED');
  await page.screenshot({path: path.join(root, 'team-code-approval.png')});
  await page.getByTestId('interaction-slot-auth-action-button').filter({hasText: /允许|Allow/}).click();
  await expect.poll(() => events.some(event => event.event === 'runtime.accepted'), {timeout: 15000}).toBe(true);
  await expect.poll(() => events.filter(event => event.event === 'chat.final').length, {timeout: 15000}).toBe(1);
  await expect(page.getByTestId('interaction-slot-auth-prompt')).not.toBeVisible();
  expect(fs.readFileSync(path.join(projectDir, 'approval.txt'), 'utf8')).toBe('LOCAL_APPROVED');
  expect(events.filter(event => event.event === 'chat.tool_result' && event.payload.success)).toHaveLength(1);
  await info.attach('team-code-approval-events', {body: JSON.stringify(events), contentType: 'application/json'});
});

for(const [kind,code] of [['success','LOCAL_SEARCH_RESULT'],['jina','LOCAL_SEARCH_RESULT'],['bing','LOCAL_SEARCH_RESULT'],['empty','SEARCH_NO_RESULTS'],['network','SEARCH_NETWORK_ERROR'],['limited','SEARCH_RATE_LIMITED']]) {
  test(`search ${kind} preserves actual tool status through Core and WebSocket`,async({page,request})=>{
    const session=await rpc(page,'session.create',{create_token:crypto.randomUUID(),mode:'agent',work_mode:'work'});
    const events=capture(page);
    await page.goto(`/chat/${session.session_id}`);
    await page.getByTestId('chat-panel-input').fill(`fixture:search ${kind}`);
    await page.getByTestId('chat-panel-input-send').click();
    await expect.poll(()=>events.some(e=>e.event==='chat.final'),{timeout:30000}).toBe(true);
    const result=events.find(e=>e.event==='chat.tool_result'&&e.payload.tool_call_id===`search-${kind}`);
    expect(result?.payload.success).toBe(['success','jina','bing'].includes(kind));
    expect(JSON.stringify(result?.payload)).toContain(code);
    if(kind==='jina'||kind==='bing'){
      const output=typeof result.payload.result==='string'?JSON.parse(result.payload.result):result.payload.result;
      const engines=kind==='jina'?['duckduckgo','duckduckgo-jina']:['duckduckgo','duckduckgo-jina','bing'];
      expect(output.engine).toBe(engines.at(-1));
      expect(output.attempts.map(attempt=>attempt.engine)).toEqual(engines);
    }
    const requests=await (await request.get('http://127.0.0.1:18394/requests')).json();
    expect(requests.some(r=>r.messages?.some(m=>m.role==='tool'&&m.tool_call_id===`search-${kind}`&&m.content.includes(code)))).toBe(true);
    await expect(page.getByText(`LOCAL_SEARCH_${kind.toUpperCase()}_COMPLETE`).first()).toBeVisible();
  });
}

for (const mode of ['agent','team']) {
  test(`${mode} Code execution persists actual project diff and survives refresh`,async({page},info)=>{
    test.skip(!root,'Set WEBUI_TEST_ROOT to an isolated temporary directory');
    await page.getByRole('button',{name:'工作',exact:true}).click();
    await page.getByText('Code',{exact:true}).click();
    const projectDir=fs.mkdtempSync(path.join(root,`code-${mode}-`));
    execFileSync('git',['init','-b','main',projectDir]);
    execFileSync('git',['-C',projectDir,'-c','user.name=Fixture','-c','user.email=fixture@localhost','commit','--allow-empty','-m','fixture baseline']);
    const project=await rpc(page,'project.create',{name:path.basename(projectDir),project_dir:projectDir,work_mode:'code'});
    const session=await rpc(page,'session.create',{create_token:crypto.randomUUID(),mode,work_mode:'code',project_id:project.project_id,project_dir:projectDir});
    const events=capture(page);
    await page.goto(`/chat/${session.session_id}`);
    await page.getByTestId('chat-panel-input').fill(mode==='team'?'fixture:team':'fixture:write');
    await page.getByTestId('chat-panel-input-send').click();
    await expect.poll(()=>events.some(e=>e.event==='chat.final'),{timeout:60000}).toBe(true);
    const diff=await rpc(page,'project.git.diff_status',{project_id:project.project_id,session_id:session.session_id,include_files:true,include_hunks:true});
    await info.attach('project-diff',{body:JSON.stringify(diff),contentType:'application/json'});
    expect(JSON.stringify(diff)).toContain(mode==='team'?'member.md':'fixture.md');
    if(mode==='team') {
      expect(fs.readFileSync(path.join(projectDir,'member.md'),'utf8')).toBe('LOCAL_FILE_OK');
      const snapshot=await rpc(page,'team.snapshot',{session_id:session.session_id});
      await info.attach('team-snapshot',{body:JSON.stringify(snapshot),contentType:'application/json'});
      expect(JSON.stringify(snapshot.members)).toContain('fixture-worker');
      expect(snapshot.members_source).toBe('db');
      expect(JSON.stringify(snapshot.tasks)).toContain('Fixture file task');
      await page.reload();
      await expect(page.getByTestId('tool-panel-team-members-pane').getByText(/fixture-worker/).first()).toBeVisible();
      const finalCount=events.filter(e=>e.event==='chat.final').length;
      await page.getByTestId('chat-panel-input').fill('fixture:verify-member');
      await page.getByTestId('chat-panel-input-send').click();
      await expect.poll(()=>events.filter(e=>e.event==='chat.final').length,{timeout:60000}).toBeGreaterThan(finalCount);
      const verification=events.find(e=>e.event==='chat.tool_result'&&e.payload?.tool_call_id==='leader-verify');
      expect(verification?.payload.success).toBe(true);
      expect(JSON.stringify(verification?.payload)).toContain('LOCAL_FILE_OK');
    } else {
      expect(fs.readFileSync(path.join(projectDir,'fixture.md'),'utf8')).toBe('LOCAL_FILE_OK');
      await page.reload();
      await expect(page.getByText('LOCAL_FILE_OK').first()).toBeVisible();
      await expect(page.getByTestId('code-mode-changes-card').first()).toBeVisible();
      // At this viewport the upstream floating sidebar overlaps card actions.
      await page.getByTestId('chat-panel-header-expand-toggle').click();
      await page.getByTestId('code-mode-changes-card-action').first().click();
      await expect.poll(()=>fs.existsSync(path.join(projectDir,'fixture.md'))).toBe(false);
      await page.getByTestId('code-mode-changes-card-action').first().click();
      await expect.poll(()=>fs.existsSync(path.join(projectDir,'fixture.md'))).toBe(true);
    }
    await page.screenshot({path:path.join(root,`${mode}-code.png`),fullPage:true});
  });
}
