import {test,expect} from '@playwright/test';
const base='http://127.0.0.1:21004';
for(const mode of ['unavailable','malformed','truncated','idle','tool']){
 test(`controlled Java ${mode} failure closes the stream and preserves service availability`,async({request})=>{
  const created=await request.post(base+'/api/sessions',{data:{title:`synthetic fault ${mode}`}});expect(created.ok()).toBeTruthy();const session=await created.json();
  try{const r=await request.post(base+'/api/agents/run-stream',{data:{sessionId:session.id,input:`synthetic_fault_${mode}`},timeout:10000});expect(r.ok()).toBeTruthy();const text=await r.text();expect(text).toContain('event: error');expect(text).toContain('"status":"failed"');expect((await request.get(base+'/api/health')).ok()).toBeTruthy();if(mode==='unavailable'){const counts=await(await request.get(base+'/__e2e/calls')).json();expect(counts.synthetic_fault_unavailable).toBe(1);}}
  finally{await request.delete(base+`/api/sessions/${session.id}`);}
 });
}
test('heartbeats keep a stream alive longer than its idle timeout in a real browser',async({browser,request})=>{
 const created=await request.post(base+'/api/sessions',{data:{title:'synthetic heartbeat'}});const session=await created.json();const context=await browser.newContext({baseURL:base});
 try{const page=await context.newPage();await page.goto(`/#/sessions/${session.id}`);await page.locator('textarea').first().fill('synthetic_heartbeat');await page.locator('textarea').first().press('Enter');await expect(page.locator('main')).toContainText('synthetic_heartbeat_ok',{timeout:10000});await page.reload();await expect(page.locator('main')).toContainText('synthetic_heartbeat_ok');}
 finally{await context.close();await request.delete(base+`/api/sessions/${session.id}`);}
});

test('controlled permission dialog preserves descriptive options and exact toolCallId',async({browser,request})=>{
 const created=await request.post(base+'/api/sessions',{data:{title:'synthetic permission'}});const session=await created.json();const context=await browser.newContext({baseURL:base});
 try{const page=await context.newPage();await page.goto(`/#/sessions/${session.id}`);await page.locator('textarea').first().fill('synthetic_permission');await page.locator('textarea').first().press('Enter');await expect(page.getByRole('button',{name:/Deny synthetic action/})).toHaveAttribute('title','Do not run it');await page.getByRole('button',{name:/Deny synthetic action/}).click();await page.getByRole('button',{name:'Send',exact:true}).click();await expect(page.locator('main')).toContainText('synthetic_permission_answer_ok',{timeout:10000});await page.reload();await expect(page.locator('main')).toContainText('synthetic_permission_answer_ok');}
 finally{await context.close();await request.delete(base+`/api/sessions/${session.id}`);}
});
