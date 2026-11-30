/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

import { AsyncLocalStorage } from 'node:async_hooks';

/** 两种端点共用执行与断言记录；场景本身仍按各自 mock 的协议断言。 */
export function createSuite({ mode, endpoint, catalog, prepare, log = console.log }) {
    const session = new AsyncLocalStorage();
    const prefix = mode.toLowerCase();
    const scenarios = catalog.map(item => ({ ...item, id: `${prefix}/${item.id}`, mode,
        run: () => item.run(item.id) }));
    function check(id, condition, message) {
        const current = session.getStore();
        if (!current) { throw new Error('assertion outside a verification run'); }
        if (!condition) { current.failed++; }
        log(`${condition ? '[ok]' : '[fail]'} ${prefix}/${id}: ${message}`);
        current.emit({ kind: 'CHECK', scenarioId: `${prefix}/${id}`, mode, ok: Boolean(condition), message });
    }
    async function execute(ids, emit) {
        const selected = selectScenarios(scenarios, ids);
        const bucket = { failed: 0, emit };
        emit({ kind: 'SUITE_START', mode, message: `${mode} · ${endpoint}` });
        return session.run(bucket, async () => {
            try {
                await prepare();
            } catch (error) {
                const message = `${mode} 环境检查失败（${endpoint}）：${error.message ?? error}`;
                for (const item of selected) {
                    emit({ kind: 'CHECK', scenarioId: item.id, mode, ok: false, message });
                    emit({ kind: 'SCENARIO_END', scenarioId: item.id, mode, ok: false, blocked: true, message });
                }
                emit({ kind: 'SUITE_END', mode, ok: false, message });
                return 1;
            }
            for (const item of selected) {
                emit({ kind: 'SCENARIO_START', scenarioId: item.id, mode, message: item.title });
                const before = bucket.failed;
                try {
                    await item.run();
                } catch (error) {
                    check(item.id.slice(prefix.length + 1), false, `场景异常：${error.stack ?? error}`);
                }
                const ok = before === bucket.failed;
                emit({ kind: 'SCENARIO_END', scenarioId: item.id, mode, ok, message: ok ? '通过' : '失败' });
            }
            const ok = bucket.failed === 0;
            emit({ kind: 'SUITE_END', mode, ok, message: ok ? `${mode} 全部通过` : `${mode} ${bucket.failed} 条断言失败` });
            return ok ? 0 : 1;
        });
    }
    return { mode, endpoint, catalog: scenarios, check, execute };
}

export function selectScenarios(catalog, ids) {
    const wanted = ids.length ? [...new Set(ids)] : catalog.map(item => item.id);
    const unknown = wanted.filter(id => !catalog.some(item => item.id === id));
    if (unknown.length) { throw new Error(`未知场景：${unknown.join(', ')}`); }
    return catalog.filter(item => wanted.includes(item.id));
}

/** 全局只有一个测试批次；某一端失败不跳过另一端。 */
export async function runSuites(suites, ids, emit) {
    const selected = selectScenarios(suites.flatMap(suite => suite.catalog), ids);
    emit({ kind: 'RUN_START', scenarioIds: selected.map(item => item.id), message: `开始 ${selected.length} 个场景` });
    const results = [];
    for (const suite of suites) {
        const suiteIds = selected.filter(item => item.mode === suite.mode).map(item => item.id);
        if (!suiteIds.length) { continue; }
        try {
            results.push({ mode: suite.mode, ok: await suite.execute(suiteIds, emit) === 0 });
        } catch (error) {
            const message = `${suite.mode} 执行异常：${error.message ?? error}`;
            for (const id of suiteIds) {
                emit({ kind: 'CHECK', scenarioId: id, mode: suite.mode, ok: false, message });
                emit({ kind: 'SCENARIO_END', scenarioId: id, mode: suite.mode, ok: false, message });
            }
            emit({ kind: 'SUITE_END', mode: suite.mode, ok: false, message });
            results.push({ mode: suite.mode, ok: false });
        }
    }
    const ok = results.every(result => result.ok);
    emit({ kind: 'RUN_END', ok, results, message: results.map(result => `${result.mode} ${result.ok ? '通过' : '失败'}`).join(' · ') });
    return ok ? 0 : 1;
}
