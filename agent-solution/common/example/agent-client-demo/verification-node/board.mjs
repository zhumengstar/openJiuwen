/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

import http from 'node:http';
import fs from 'node:fs';
import { selectScenarios } from './harness.mjs';

const files = { '/': ['index.html', 'text/html'], '/index.html': ['index.html', 'text/html'],
    '/app.js': ['app.js', 'text/javascript'], '/app.css': ['app.css', 'text/css'] };

function json(res, status, body) {
    res.writeHead(status, { 'Content-Type': 'application/json; charset=utf-8', 'Cache-Control': 'no-store' });
    res.end(JSON.stringify(body));
}

/** 一个批次、两个端点；结果只存内存，刷新页面或 SSE 重连时恢复当前批次。 */
export async function startBoard({ port, catalog, targets, execute }) {
    let state = { running: false, runId: 0, events: [] };
    const clients = new Set();
    const send = (res, name, body) => res.write(`event: ${name}\ndata: ${JSON.stringify(body)}\n\n`);
    const broadcast = (name, body) => {
        for (const res of clients) { send(res, name, body); }
    };
    const server = http.createServer((req, res) => {
        const url = new URL(req.url ?? '/', 'http://127.0.0.1');
        const asset = Object.hasOwn(files, url.pathname) ? files[url.pathname] : undefined;
        if (req.method === 'GET' && asset) {
            res.writeHead(200, { 'Content-Type': `${asset[1]}; charset=utf-8`, 'Cache-Control': 'no-cache' });
            res.end(fs.readFileSync(new URL(`./web/${asset[0]}`, import.meta.url)));
        } else if (req.method === 'GET' && url.pathname === '/api/scenarios') {
            json(res, 200, { targets, scenarios: catalog.map(({ run, ...item }) => item) });
        } else if (req.method === 'GET' && url.pathname === '/api/status') {
            json(res, 200, state);
        } else if (req.method === 'GET' && url.pathname === '/api/events') {
            res.writeHead(200, { 'Content-Type': 'text/event-stream; charset=utf-8',
                'Cache-Control': 'no-cache', Connection: 'keep-alive' });
            clients.add(res);
            send(res, 'state', state);
            res.on('close', () => clients.delete(res));
            res.on('error', () => clients.delete(res));
        } else if (req.method === 'POST' && url.pathname === '/api/run') {
            if (state.running) {
                json(res, 409, { accepted: false, message: '已有测试正在运行，请等待本批次结束。' });
                return;
            }
            let selected;
            try {
                const mode = url.searchParams.get('mode') ?? 'all';
                if (!['all', 'runtime', 'gateway'].includes(mode)) { throw new Error('未知端点模式'); }
                const ids = (url.searchParams.get('ids') ?? '').split(',').filter(Boolean);
                selected = selectScenarios(catalog, ids).filter(item => mode === 'all' || item.mode.toLowerCase() === mode);
                if (!selected.length) { throw new Error('没有可执行的场景'); }
            } catch (error) {
                json(res, 400, { accepted: false, message: error.message });
                return;
            }
            state = { running: true, runId: state.runId + 1, events: [] };
            const publish = event => {
                const envelope = { runId: state.runId, seq: state.events.length + 1, event };
                state.events.push(envelope);
                broadcast('progress', envelope);
            };
            json(res, 202, { accepted: true, runId: state.runId });
            broadcast('state', state);
            Promise.resolve().then(() => execute(selected.map(item => item.id), publish))
                .catch(error => publish({ kind: 'RUN_END', ok: false, message: error.message ?? String(error) }))
                .finally(() => {
                    state.running = false;
                    broadcast('state', state);
                });
        } else {
            json(res, 404, { message: 'not found' });
        }
    });
    const heartbeat = setInterval(() => broadcast('ping', {}), 15000);
    heartbeat.unref();
    server.on('close', () => clearInterval(heartbeat));
    await new Promise((resolve, reject) => {
        server.once('error', reject);
        server.listen(port, '127.0.0.1', resolve);
    }).catch(error => { clearInterval(heartbeat); throw error; });
    console.log(`Agent-Client 统一验证看板：http://127.0.0.1:${server.address().port}/`);
    return server;
}
