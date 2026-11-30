import {test,expect} from '@playwright/test';
const origin='http://127.0.0.1:21002';
let fixtures:any[]=[];
test.beforeAll(async({request})=>{fixtures=await(await request.get(origin+'/__e2e/fixtures')).json();});
test.afterAll(async({request})=>{await request.post(origin+'/__e2e/cleanup');});
test('real JWT authentication rejects absent and invalid credentials',async({request})=>{
 for(const headers of [{},{Authorization:'Bearer synthetic_invalid_token'}]){const r=await request.get(origin+'/api/sessions',{headers});expect(r.status()).toBe(401);}
});
test('each authenticated tenant can read only its own session and task',async({request})=>{
 for(const own of fixtures){const other=fixtures.find(f=>f.label!==own.label);const headers={Authorization:'Bearer '+own.token};
  const task=await request.get(origin+`/api/agents/task/${own.taskId}`,{headers});expect(task.status()).toBe(200);expect((await task.json()).output).toBe(`synthetic_owner_${own.label}`);
  for(const path of [`/api/sessions/${other.sessionId}`,`/api/sessions/${other.sessionId}/messages`,`/api/agents/task/${other.taskId}`,`/api/agents/stream/${other.taskId}`])expect((await request.get(origin+path,{headers})).status(),path).toBe(404);
  const list=await(await request.get(origin+`/api/agents/tasks/${other.sessionId}`,{headers})).json();expect(list).toEqual([]);
  const spoofed=await request.get(origin+`/api/agents/stream/${other.taskId}`,{headers:{...headers,'x-da-auth-user':JSON.stringify({id:'synthetic_spoof',orgId:other.tenantId,source:'hub'})}});expect(spoofed.status()).toBe(404);
 }
});
test('cached SSE replay and all task controls enforce the JWT tenant',async({request})=>{
 for(const own of fixtures){const other=fixtures.find(f=>f.label!==own.label);const headers={Authorization:'Bearer '+own.token};
  const replay=await request.get(origin+`/api/agents/stream/${own.taskId}`,{headers});expect(replay.status()).toBe(200);expect(await replay.text()).toContain(`synthetic_owner_${own.label}`);
  for(const action of ['cancel','inject','message']){const r=await request.post(origin+`/api/agents/${action}/${other.taskId}`,{headers,data:{message:'synthetic',answer:'A'}});expect(r.status(),action).toBe(404);}
 }
});
test('two real authenticated browsers cannot display another tenant message',async({browser})=>{
 for(const own of fixtures){const other=fixtures.find(f=>f.label!==own.label);const context=await browser.newContext({baseURL:origin,extraHTTPHeaders:{Authorization:'Bearer '+own.token}});
  try{await context.addInitScript(token=>localStorage.setItem('da_access_token',token),own.token);const page=await context.newPage();await page.goto(`/#/sessions/${own.sessionId}`);await expect(page.locator('main')).toContainText(`synthetic_owner_${own.label}`,{timeout:20000});await page.goto(`/#/sessions/${other.sessionId}`);await expect(page.locator('main')).not.toContainText(`synthetic_owner_${other.label}`);}
  finally{await context.close();}
 }
});
