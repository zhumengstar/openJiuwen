/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

import { readdirSync, readFileSync, statSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';

const dist = fileURLToPath(new URL('../dist', import.meta.url));
writeFileSync(join(dist, 'cjs', 'package.json'), '{\n  "type": "commonjs"\n}\n');
writeFileSync(join(dist, 'esm', 'package.json'), '{\n  "type": "module"\n}\n');

const FORBIDDEN = /(?:from\s+|require\(\s*|import\(\s*)['"](?:node:)?(fs|http|https|net|tls|buffer|process|crypto|stream|path|os|child_process|worker_threads)['"]/;

function scan(dir) {
    for (const name of readdirSync(dir)) {
        const file = join(dir, name);
        if (statSync(file).isDirectory()) {
            scan(file);
        } else if (file.endsWith('.js')) {
            const match = FORBIDDEN.exec(readFileSync(file, 'utf8'));
            if (match) {
                throw new Error(`Node built-in module '${match[1]}' referenced from ${file}`);
            }
        } else {
            continue;
        }
    }
}

scan(dist);
