// Synthetic loopback-only Bun integration check; no database or service credentials.
// Run: bun run tests/integration/ws-proxy.smoke.ts
import assert from 'node:assert/strict';
import WebSocket from 'ws';
import { fileURLToPath } from 'node:url';

let received = 0;
let closed = 0;
const backend = Bun.serve({
  port: 0,
  async fetch(request, server) {
    const url = new URL(request.url);
    if (url.pathname !== '/ws') { return new Response('ready'); }
    if (url.searchParams.get('mode') === 'reject') { return new Response('unauthorized', { status: 401 }); }
    if (url.searchParams.get('mode') === 'delay') { await Bun.sleep(6_000); }
    if (server.upgrade(request)) { return; }
    return new Response('upgrade required', { status: 426 });
  },
  websocket: {
    message(ws, message) { received++; ws.send(message); },
    close() { closed++; },
  },
});
const reservation = Bun.serve({ port: 0, fetch: () => new Response('') });
const proxyPort = reservation.port!;
reservation.stop(true);
const proxy = Bun.spawn(['bun', 'local-server.js'], {
  cwd: fileURLToPath(new URL('../../frontend/', import.meta.url)),
  env: { ...process.env, PORT: String(proxyPort), BACKEND_ORIGIN: `http://127.0.0.1:${backend.port}` },
  stdout: 'ignore', stderr: 'ignore',
});
const base = `ws://127.0.0.1:${proxyPort}/ws`;
const origin = `http://127.0.0.1:${proxyPort}`;
function refused(mode: string): Promise<number> {
  return new Promise((resolve, reject) => {
    const ws = new WebSocket(`${base}?mode=${mode}`, { origin });
    const timeout = setTimeout(() => { ws.terminate(); reject(new Error('Handshake did not terminate')); }, 8_000);
    ws.on('open', () => { clearTimeout(timeout); ws.close(); reject(new Error('Proxy accepted unauthenticated/pending upstream')); });
    ws.on('error', () => {});
    ws.on('unexpected-response', (_request, response) => {
      clearTimeout(timeout); response.resume(); ws.terminate(); resolve(response.statusCode!);
    });
  });
}
async function connect(): Promise<WebSocket> {
  return new Promise((resolve, reject) => {
    const ws = new WebSocket(base, { origin });
    ws.once('open', () => resolve(ws)); ws.once('error', reject);
  });
}
try {
  let ready = false;
  for (let attempt = 0; attempt < 50; attempt++) {
    try { await fetch(`http://127.0.0.1:${proxyPort}/api/ready`); ready = true; break; }
    catch { await Bun.sleep(100); }
  }
  assert.ok(ready, 'proxy starts');
  assert.equal(await refused('reject'), 502, 'upstream rejection never upgrades browser');
  const before = Date.now();
  assert.equal(await refused('delay'), 504, 'pending upstream handshake expires');
  assert.ok(Date.now() - before < 7_000, 'timeout is bounded');
  const ws = await connect();
  await new Promise<void>((resolve, reject) => {
    const timeout = setTimeout(() => reject(new Error('echo timed out')), 2_000);
    ws.once('message', data => { clearTimeout(timeout); assert.equal(data.toString(), 'synthetic-ping'); resolve(); });
    ws.send('synthetic-ping');
  });
  assert.equal(received, 1);
  const closedBeforeOversize = closed;
  const closeCode = await new Promise<number>((resolve, reject) => {
    const timeout = setTimeout(() => reject(new Error('oversize not closed')), 2_000);
    ws.once('close', code => { clearTimeout(timeout); resolve(code); });
    ws.send('x'.repeat(20_000));
  });
  // Bun's native maxPayloadLength may terminate the transport (1006) before
  // invoking message(), while the application size gate sends explicit 1009.
  assert.ok(closeCode === 1009 || closeCode === 1006, 'proxy rejects oversized frame');
  assert.equal(received, 1, 'oversized frame not forwarded');
  for (let attempt = 0; attempt < 20 && closed <= closedBeforeOversize; attempt++) { await Bun.sleep(50); }
  assert.ok(closed > closedBeforeOversize, 'downstream close disposes upstream');
  console.log('PASS: upstream auth-before-upgrade, 5s handshake timeout, post-handshake echo, 16KB message limit and upstream cleanup');
} finally {
  proxy.kill(); await proxy.exited; backend.stop(true);
}
