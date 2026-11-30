// Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import test from 'node:test';
import { fileURLToPath } from 'node:url';

const currentDir = dirname(fileURLToPath(import.meta.url));
const source = readFileSync(join(currentDir, 'RunActions.jsx'), 'utf8');

test('escape in the export dialog is claimed before the pending interaction composer sees it', () => {
  // The composer cancels the awaiting run on any Escape that is not already
  // handled; the dialog has to mark it handled from inside the React tree.
  assert.match(
    source,
    /className="chat-export-action"\s+onKeyDown=\{\(event\) => \{[\s\S]*?if \(draft && event\.key === 'Escape'\) \{\s*event\.preventDefault\(\);/,
  );
});

test('export dialog is portalled out of the status line it is triggered from', () => {
  assert.match(source, /container: rootRef\.current\?\.closest\('\.mwr'\) \|\| document\.body/);
  assert.match(source, /createPortal\(\s*<ExportFileNameDialog[\s\S]*?draft\.container,\s*\)/);
});
