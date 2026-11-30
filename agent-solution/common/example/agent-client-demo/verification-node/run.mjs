/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

import path from 'node:path';
import { pathToFileURL } from 'node:url';
import runtime from './suites/runtime.mjs';
import gateway from './suites/gateway.mjs';
import { runSuites } from './harness.mjs';
import { startBoard } from './board.mjs';

export const suites = [runtime, gateway];
export const catalog = suites.flatMap(suite => suite.catalog);
export const targets = suites.map(({ mode, endpoint }) => ({ mode, endpoint }));
export const execute = (ids, emit) => runSuites(suites, ids, emit);

if (process.argv[1] && pathToFileURL(path.resolve(process.argv[1])).href === import.meta.url) {
    try {
        if (process.argv.includes('--cli')) {
            const mode = process.argv.find(arg => arg.startsWith('--mode='))?.slice(7) ?? 'all';
            if (!['all', 'runtime', 'gateway'].includes(mode)) { throw new Error('--mode 必须是 all / runtime / gateway'); }
            const ids = catalog.filter(item => mode === 'all' || item.mode.toLowerCase() === mode).map(item => item.id);
            process.exitCode = await execute(ids, event => {
                if (['RUN_START', 'SUITE_START', 'SUITE_END', 'RUN_END'].includes(event.kind)) { console.log(event.message); }
            });
        } else {
            await startBoard({ port: Number(process.env.UI_PORT ?? 19093), catalog, targets, execute });
        }
    } catch (error) {
        console.error(error.message ?? error);
        process.exitCode = 2;
    }
}
