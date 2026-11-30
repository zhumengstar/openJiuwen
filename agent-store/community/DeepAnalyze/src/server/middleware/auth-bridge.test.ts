import {describe,it,expect} from 'vitest';
import {Hono} from 'hono';
import {authBridge,delegationHeaders} from './auth-bridge.js';

describe('authenticated sub-application delegation',()=>{
  function app(user?: Record<string,string>){
    const child=new Hono<{Variables:{user:Record<string,string>}}>();child.use('*',authBridge);child.get('/',c=>c.json({user:c.get('user')??null}));
    const root=new Hono<{Variables:{user:Record<string,string>}}>();root.use('*',async(c,next)=>{if(user)c.set('user',user);await next();});
    root.get('/',c=>child.fetch(new Request(c.req.url,{headers:delegationHeaders(c)})));
    return root;
  }
  it('forwards verified identity while replacing a forged internal header',async()=>{
    const verified={id:'synthetic_user_a',orgId:'synthetic_org_a',source:'hub'};
    const r=await app(verified).request('/',{headers:{'x-da-auth-user':JSON.stringify({orgId:'synthetic_org_b'})}});
    expect((await r.json()).user).toEqual(verified);
  });
  it('removes forged identity when there is no authenticated parent',async()=>{
    const r=await app().request('/',{headers:{'x-da-auth-user':JSON.stringify({orgId:'synthetic_org_b'})}});
    expect((await r.json()).user).toBeNull();
  });
  it('preserves Unicode names through the HTTP header boundary',async()=>{
    const verified={id:'synthetic_user',orgId:'synthetic_org',name:'合成用户 🌱'};
    const r=await app(verified).request('/');
    expect(r.status).toBe(200);
    expect((await r.json()).user).toEqual(verified);
  });
});
