import fs from 'node:fs';
import path from 'node:path';
import http from 'node:http';
import https from 'node:https';
import net from 'node:net';
import {execFileSync} from 'node:child_process';

// Test-only TLS proxy. No request can leave this process for an external destination.
const [root,javaHome]=process.argv.slice(2);
if(!root||!javaHome)throw new Error('Usage: search-proxy-fixture.mjs TEMP_ROOT JAVA_HOME');
const dir=path.join(root,'search-fixture');
fs.mkdirSync(dir,{mode:0o700});
const key=path.join(dir,'key.pem'),cert=path.join(dir,'cert.pem');
execFileSync('openssl',['req','-x509','-newkey','rsa:2048','-nodes','-keyout',key,'-out',cert,
  '-days','1','-subj','/CN=duckduckgo.com','-addext','subjectAltName=DNS:duckduckgo.com,DNS:html.duckduckgo.com,DNS:r.jina.ai,DNS:www.bing.com'],{stdio:'ignore'});
execFileSync(path.join(javaHome,'bin','keytool'),['-importcert','-noprompt','-alias','fixture','-file',cert,
  '-keystore',path.join(dir,'truststore.p12'),'-storetype','PKCS12','-storepass','fixture-only'],{stdio:'ignore'});
fs.writeFileSync(path.join(dir,'hosts'),'127.0.0.1 localhost\n93.184.216.34 duckduckgo.com html.duckduckgo.com r.jina.ai www.bing.com\n');
const upstream=https.createServer({key:fs.readFileSync(key),cert:fs.readFileSync(cert)},(req,res)=>{
  const query=new URL(req.url,'https://duckduckgo.com').searchParams.get('q')??'';
  const host=req.headers.host?.split(':')[0];
  if(query.includes('jina')||query.includes('bing')){
    const success=(query.includes('jina')&&host==='r.jina.ai')||(query.includes('bing')&&host==='www.bing.com');
    const body=host==='r.jina.ai'?'[LOCAL_SEARCH_RESULT](https://example.org/fixture)'
      :'<h2><a href="https://example.org/fixture">LOCAL_SEARCH_RESULT</a></h2><p>Fixture.</p>';
    res.writeHead(success?200:202,{'Content-Type':'text/plain'}).end(success?body:'challenge-form');
    return;
  }
  const status=query.includes('network')?503:query.includes('limited')?429:200;
  const body=query.includes('empty')?'No results found':status===200
    ?'<a class="result__a" href="https://example.org/fixture">LOCAL_SEARCH_RESULT</a><a class="result__snippet">Local-only search fixture.</a>'
    :'Fixture service unavailable';
  res.writeHead(status,{'Content-Type':'text/html'}).end(body);
});
await new Promise(resolve=>upstream.listen(0,'127.0.0.1',resolve));
const proxy=http.createServer((req,res)=>res.writeHead(403).end());
proxy.on('connect',(req,socket,head)=>{
  if(!['duckduckgo.com:443','html.duckduckgo.com:443','r.jina.ai:443','www.bing.com:443'].includes(req.url)){socket.end('HTTP/1.1 403 Forbidden\r\n\r\n');return;}
  const target=net.connect(upstream.address().port,'127.0.0.1',()=>{
    socket.write('HTTP/1.1 200 Connection Established\r\n\r\n');
    if(head.length)target.write(head);
    target.pipe(socket);socket.pipe(target);
  });
  target.on('error',()=>socket.destroy());socket.on('error',()=>target.destroy());
  socket.on('close',()=>target.destroy());
});
await new Promise(resolve=>proxy.listen(18395,'127.0.0.1',resolve));
console.log('Local-only search proxy ready');
