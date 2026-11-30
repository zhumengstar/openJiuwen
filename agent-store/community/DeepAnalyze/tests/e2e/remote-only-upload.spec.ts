import {test,expect} from '@playwright/test';

test('browser uploads and processes a synthetic document without a TS agent runtime',async({page,request})=>{
  test.setTimeout(240000);
  const created=await request.post('/api/knowledge/kbs',{data:{name:'synthetic remote parity upload'}});
  expect(created.ok()).toBeTruthy();
  const kb=await created.json();
  try{
    await page.goto(`/#/knowledge/${kb.id}`);
    const input=page.locator('input[type=file]').first();
    await expect(input).toBeAttached();
    const uploaded=page.waitForResponse(r=>r.url().includes(`/api/knowledge/kbs/${kb.id}/upload`)&&r.request().method()==='POST');
    await input.setInputFiles({name:'synthetic_parity.txt',mimeType:'text/plain',buffer:Buffer.from('Synthetic verification document. The synthetic project has three phases: prepare, execute, and verify. The verification marker is synthetic_upload_ok. No real business data is included.')});
    const response=await uploaded;expect(response.ok()).toBeTruthy();
    await expect(page.getByText('synthetic_parity.txt',{exact:false}).first()).toBeVisible();
    await expect.poll(async()=>{
      const listing=await(await request.get(`/api/knowledge/kbs/${kb.id}/documents`)).json();
      return listing.documents?.[0]?.status;
    },{timeout:180000,intervals:[1000,2000,5000]}).toBe('ready');
    await page.reload();
    await expect(page.getByText('synthetic_parity.txt',{exact:false}).first()).toBeVisible();
  }finally{await request.delete(`/api/knowledge/kbs/${kb.id}`);}
});
