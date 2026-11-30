import { afterEach,describe,expect,it,vi } from "vitest";
import {fetchDuePlatformCronJobs,reportPlatformCronJobResult,platformCronRequest} from "../platform-pull.js";
import { CRON_RESULT_MAX_CHARS } from "../limits.js";
import { beforeEach } from 'vitest';
import { randomBytes } from 'node:crypto';
beforeEach(()=>vi.stubEnv('TOOL_PLATFORM_DELEGATION_SECRET', randomBytes(32).toString('hex')));
afterEach(()=>{vi.unstubAllGlobals();vi.unstubAllEnvs();});
const claim={occurrenceId:"occ-a",claimToken:"token-a",expiresAt:"2026-11-04T00:02:00Z"};
describe("strict platform occurrence client",()=>{
  it("keeps receipt and expiry and binds tenant to the trusted polling identity",async()=>{
    const http=vi.fn(async()=>Response.json({items:[{job:{id:"job-a",tenantId:"foreign"},occurrenceId:claim.occurrenceId,claimToken:claim.claimToken,handle:{expiresAt:claim.expiresAt}}]}));vi.stubGlobal("fetch",http);
    const jobs=await fetchDuePlatformCronJobs("http://localhost:8080/","tenant-a",2);
    expect(jobs[0]).toEqual(expect.objectContaining({...claim,id:"job-a",tenantId:"tenant-a"}));
    const [url,init]=http.mock.calls[0] as unknown as [string,RequestInit];
    expect(url).toBe("http://localhost:8080/v1/cron/due?limit=2");
    expect(new Headers(init.headers).get("X-Tenant-Id")).toBe("tenant-a");
    const signed = new Headers(init.headers).get('X-Platform-Delegation')!;
    expect(JSON.parse(Buffer.from(signed.split('.')[0]!, 'base64url').toString())).toMatchObject({
      aud:'tool-platform-main',sub:'ts-cron',tenantId:'tenant-a',scopes:['cron:claim'],method:'GET',path:'/v1/cron/due',
    });
    expect(init.redirect).toBe('error');
  });
  it("rejects old envelopes and missing receipts instead of executing untracked work",async()=>{
    vi.stubGlobal("fetch",vi.fn(async()=>Response.json([{id:"job-a"}])));
    await expect(fetchDuePlatformCronJobs("http://localhost:8080","tenant-a")).rejects.toThrow("contract");
    vi.stubGlobal("fetch",vi.fn(async()=>Response.json({items:[{job:{id:"job-a"},handle:{expiresAt:claim.expiresAt}}]})));
    await expect(fetchDuePlatformCronJobs("http://localhost:8080","tenant-a")).rejects.toThrow("receipt");
  });
  it("reports only with an occurrence fence; a stale 409 is not swallowed",async()=>{
    const http=vi.fn(async()=>Response.json({ok:true}));vi.stubGlobal("fetch",http);
    await expect(reportPlatformCronJobResult("http://localhost:8080","job-a","tenant-a",{state:"succeeded",output:"done"})).rejects.toThrow("receipt");
    await reportPlatformCronJobResult("http://localhost:8080","job-a","tenant-a",{state:"succeeded",output:"done"},claim);
    expect(JSON.parse((http.mock.calls[0] as unknown as [string,RequestInit])[1].body as string)).toEqual({...claim,state:"succeeded",output:"done"});
    vi.stubGlobal("fetch",vi.fn(async()=>new Response("",{status:409})));
    await expect(reportPlatformCronJobResult("http://localhost:8080","job-a","tenant-a",{state:"succeeded",output:"done"},claim)).rejects.toMatchObject({status:409});
  });
  it("missing platform never falls back or sends a request",async()=>{
    const http=vi.fn();vi.stubGlobal("fetch",http);await expect(platformCronRequest("","tenant-a","/v1/cron/jobs")).rejects.toThrow("disabled");expect(http).not.toHaveBeenCalled();
  });
  it("bounds oversized result text before the HTTP report",async()=>{
    const http=vi.fn(async()=>Response.json({ok:true}));vi.stubGlobal("fetch",http);
    const output="中文".repeat(Math.ceil((CRON_RESULT_MAX_CHARS + 10) / 2));
    await reportPlatformCronJobResult("http://localhost:8080","job-a","tenant-a",{state:"succeeded",output},claim);
    const body=JSON.parse((http.mock.calls[0] as unknown as [string,RequestInit])[1].body as string);
    expect(body.output.length).toBe(CRON_RESULT_MAX_CHARS);
    expect(body.output.endsWith("...[truncated at 1000000 chars]")).toBe(true);
    expect(body.output.startsWith("中文")).toBe(true);
  });
  it("rejects the unilateral delegation capability endpoint before network access",async()=>{
    const http=vi.fn();vi.stubGlobal("fetch",http);
    await expect(platformCronRequest("http://localhost:8080","tenant-a","/v1/delegation/capabilities")).rejects.toThrow("does not support");
    expect(http).not.toHaveBeenCalled();
  });
  it('does not forward user credentials or caller supplied service identity', async()=>{
    const http=vi.fn(async()=>Response.json({ok:true}));vi.stubGlobal('fetch',http);
    await platformCronRequest('http://localhost:8080','tenant-a','/v1/cron/jobs',{headers:{
      Authorization:'Bearer synthetic-user-token',Cookie:'synthetic', 'X-Platform-Caller':'forged', 'X-Platform-Delegation':'forged',
    }});
    const headers=new Headers((http.mock.calls[0] as unknown as [string,RequestInit])[1].headers);
    expect(headers.has('Authorization')).toBe(false);expect(headers.has('Cookie')).toBe(false);
    expect(headers.has('X-Platform-Caller')).toBe(false);expect(headers.get('X-Platform-Delegation')).not.toBe('forged');
  });
  it('requires an independent configured credential before network access', async()=>{
    vi.stubEnv('TOOL_PLATFORM_DELEGATION_SECRET',''); const http=vi.fn();vi.stubGlobal('fetch',http);
    await expect(platformCronRequest('http://localhost:8080','tenant-a','/v1/cron/jobs')).rejects.toThrow('DELEGATION_SECRET');
    expect(http).not.toHaveBeenCalled();
  });
});
