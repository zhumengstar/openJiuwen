import { test } from 'node:test';
import assert from 'node:assert/strict';
import { createSuite, runSuites } from '../harness.mjs';
import { startBoard } from '../board.mjs';

test('one unavailable endpoint does not prevent testing the other; IDs and final result stay distinct', async () => {
    const events = [];
    const runtime = createSuite({ mode: 'RUNTIME', endpoint: 'http://offline', prepare: async () => { throw Error('offline'); },
        catalog: [{ id: 'same', run() { throw Error('must not run'); } }], log() {} });
    let executed = 0;
    const gateway = createSuite({ mode: 'GATEWAY', endpoint: 'http://working', prepare: async () => {},
        catalog: [{ id: 'same', run(id) { executed++; gateway.check(id, true, 'SDK works'); } }], log() {} });
    assert.equal(await runSuites([runtime, gateway], [], event => events.push(event)), 1);
    assert.equal(executed, 1);
    assert.deepEqual(events.filter(e => e.kind === 'SCENARIO_END').map(e => [e.scenarioId, e.ok]),
        [['runtime/same', false], ['gateway/same', true]]);
    assert.equal(events.filter(e => e.kind === 'RUN_END').length, 1);
    assert.equal(events.at(-1).ok, false);
    assert.equal(await runSuites([runtime, gateway], ['gateway/same'], () => {}), 0);
    await assert.rejects(() => runSuites([runtime, gateway], ['missing'], () => {}), /未知场景/);
});

test('board validates selection, serializes batches and restores completed results to a new SSE connection', async () => {
    let release;
    const pending = new Promise(resolve => { release = resolve; });
    const calls = [];
    const catalog = [{ id: 'runtime/a', mode: 'RUNTIME', title: 'A' }, { id: 'gateway/b', mode: 'GATEWAY', title: 'B' }];
    const server = await startBoard({ port: 0, catalog, targets: [], execute: async (ids, emit) => {
        calls.push(ids);
        emit({ kind: 'RUN_START', scenarioIds: ids });
        await pending;
        emit({ kind: 'CHECK', scenarioId: ids[0], ok: true, message: 'ok' });
        emit({ kind: 'SCENARIO_END', scenarioId: ids[0], ok: true });
        emit({ kind: 'RUN_END', ok: true, message: 'passed' });
    } });
    const url = `http://127.0.0.1:${server.address().port}`;
    const signal = new AbortController();
    try {
        assert.equal((await fetch(url)).status, 200);
        assert.equal((await fetch(`${url}/api/run?ids=bad`, { method: 'POST' })).status, 400);
        assert.equal((await fetch(`${url}/api/run?mode=bad`, { method: 'POST' })).status, 400);
        assert.equal((await fetch(`${url}/api/run?mode=gateway&ids=runtime/a`, { method: 'POST' })).status, 400);
        assert.equal(calls.length, 0);
        assert.equal((await fetch(`${url}/api/run?mode=gateway`, { method: 'POST' })).status, 202);
        assert.equal((await fetch(`${url}/api/run`, { method: 'POST' })).status, 409);
        assert.deepEqual(calls, [['gateway/b']]);
        release();
        let state;
        for (let i = 0; i < 20; i++) {
            state = await (await fetch(`${url}/api/status`)).json();
            if (!state.running) break;
            await new Promise(resolve => setTimeout(resolve, 10));
        }
        assert.equal(state.running, false);
        assert.equal(state.events.at(-1).event.kind, 'RUN_END');
        const stream = await fetch(`${url}/api/events`, { signal: signal.signal });
        const reader = stream.body.getReader();
        const text = new TextDecoder().decode((await reader.read()).value);
        assert.match(text, /event: state/);
        assert.match(text, /gateway\/b/);
        assert.match(text, /RUN_END/);
        await reader.cancel();
    } finally {
        release(); signal.abort(); server.closeAllConnections();
        await new Promise(resolve => server.close(resolve));
    }
});
