// Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import test from 'node:test';
import { fileURLToPath } from 'node:url';

const currentDir = dirname(fileURLToPath(import.meta.url));
const source = readFileSync(join(currentDir, 'ConversationView.jsx'), 'utf8');
const styles = readFileSync(join(currentDir, '../chat.css'), 'utf8');

test('user messages expose a copy action for the original question text', () => {
  assert.match(
    source,
    /<div className="user-message-actions">[\s\S]*<CopyButton text=\{message\.content\} label="复制问题" \/>/,
  );
});

test('question copy action is aligned with the user message metadata', () => {
  assert.match(
    styles,
    /\.mwr \.msg\.u \.user-message-actions\s*\{[^}]*display:\s*flex[^}]*justify-content:\s*flex-end/,
  );
});

test('finished turns expose a markdown export next to copy, carrying the question and the whole turn', () => {
  assert.match(
    source,
    /<CopyButton text=\{answerText\} label="复制回答" \/>\s*<ExportMarkdownButton\s+question=\{question\?\.content \|\| ''\}\s+turn=\{turn\}\s+sessionId=\{sessionId\}/,
  );
  assert.match(source, /question=\{findTurnQuestion\(messages, index\)\}/);
});

test('answer blocks stay separate Markdown blocks when copied', () => {
  assert.match(
    source,
    /\.filter\(\(block\) => block\.kind === 'content'\)\s*\.map\(\(block\) => block\.text\)[\s\S]{0,200}\.join\('\\n\\n'\)/,
  );
});
