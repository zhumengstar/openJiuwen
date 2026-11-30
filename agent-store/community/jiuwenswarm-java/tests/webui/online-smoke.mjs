import {chromium,expect} from '@playwright/test';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';

if(process.env.RUN_ONLINE_ACCEPTANCE!=='1')throw new Error('Explicitly set RUN_ONLINE_ACCEPTANCE=1; uses the saved model and public search');
const root=fs.mkdtempSync(path.join(os.tmpdir(),'swarm-online-acceptance-'));
const browser=await chromium.launch();
try{
  const page=await browser.newPage({viewport:{width:1440,height:1000}});
  const skip=page.getByTestId('model-setup-guide-skip');
  await page.addLocatorHandler(skip,async()=>{await skip.click();});
  const events=[];
  page.on('websocket',ws=>ws.on('framereceived',({payload})=>{
    try{const event=JSON.parse(payload.toString());if(event.type==='event')events.push(event);}catch{}
  }));
  await page.goto(process.env.WEBUI_TEST_URL??'http://127.0.0.1:5174');
  await page.getByTestId('chat-panel-input').waitFor();
  const rpc=(method,params={})=>page.evaluate(async({method,params})=>{
    const {webRequest}=await import('/src/services/webClient.ts');return webRequest(method,params);
  },{method,params});
  const model=(await rpc('models.list')).active_model;
  const project=await rpc('project.create',{name:path.basename(root),project_dir:root,work_mode:'work'});
  const session=await rpc('session.create',{create_token:crypto.randomUUID(),mode:'agent',work_mode:'work',project_id:project.project_id,project_dir:root});
  console.log(JSON.stringify({phase:'configured',model,root,session:session.session_id}));
  await page.goto(`${process.env.WEBUI_TEST_URL??'http://127.0.0.1:5174'}/chat/${session.session_id}`);
  async function turn(prompt){
    const offset=events.length;
    await page.getByTestId('chat-panel-input').fill(prompt);
    await page.getByTestId('chat-panel-input-send').click();
    try{await expect.poll(()=>events.slice(offset).some(e=>e.event==='chat.final'),{timeout:120000}).toBe(true);}
    catch(error){await rpc('chat.interrupt',{session_id:session.session_id});throw error;}
    return events.slice(offset);
  }
  const fileEvents=await turn('执行最小文件工具验收。仅在当前项目中，用 write_file 创建 online-proof.txt，内容严格为 ONLINE_FILE_OK，再用 read_file 读取该文件。不要运行命令，不要修改其他文件，最后简短报告实际结果。');
  const disk=fs.existsSync(path.join(root,'online-proof.txt'))&&fs.readFileSync(path.join(root,'online-proof.txt'),'utf8').trim()==='ONLINE_FILE_OK';
  const searchEvents=await turn('执行一次联网搜索验收：必须调用 web_free_search，搜索 openJiuwen GitCode 官方仓库，最多两条结果。不要用 web_fetch_webpage 替代，不要执行命令。若接口不可用，如实说明。');
  await page.screenshot({path:path.join(root,'online-webui.png'),fullPage:true});
  const summarize=items=>items.filter(e=>['chat.tool_call','chat.tool_result','chat.error','chat.final'].includes(e.event)).map(e=>({
    event:e.event,id:e.payload?.tool_call_id,name:e.payload?.name??e.payload?.tool_name,
    success:e.payload?.success,result:e.event==='chat.tool_result'?e.payload?.result:undefined,
  }));
  const report={root,model,session:session.session_id,diskVerified:disk,fileEvents:summarize(fileEvents),searchEvents:summarize(searchEvents)};
  fs.writeFileSync(path.join(root,'report.json'),JSON.stringify(report,null,2));
  console.log(JSON.stringify(report,null,2));
}finally{await browser.close();}
