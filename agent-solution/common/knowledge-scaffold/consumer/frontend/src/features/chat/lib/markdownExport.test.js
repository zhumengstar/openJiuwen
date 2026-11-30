// Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
import assert from 'node:assert/strict';
import test from 'node:test';

import {
  downloadMarkdownFile,
  markdownBaseNameLength,
  normalizeMarkdownFileName,
  saveMarkdownWithPicker,
  suggestMarkdownFileName,
  supportsSaveFilePicker,
} from './markdownExport.js';

const STARTED_AT = new Date(2026, 9, 20, 9, 5, 7);

test('suggested file name uses the first question line and a sortable timestamp', () => {
  assert.equal(
    suggestMarkdownFileName({ question: '\n  库存/订单: 对比?\n第二行', at: STARTED_AT }),
    '库存 订单 对比-20261020-090507.md',
  );
  assert.equal(
    suggestMarkdownFileName({ question: '', at: STARTED_AT }),
    '问答导出-20261020-090507.md',
  );
  assert.equal(
    suggestMarkdownFileName({ question: '甲'.repeat(50), at: STARTED_AT }),
    `${'甲'.repeat(30)}-20261020-090507.md`,
  );
});

test('file names are made safe for common desktop file systems', () => {
  assert.equal(normalizeMarkdownFileName('报告'), '报告.md');
  assert.equal(normalizeMarkdownFileName('报告.MD'), '报告.md');
  assert.equal(normalizeMarkdownFileName('报告.markdown'), '报告.markdown');
  assert.equal(normalizeMarkdownFileName('报告.txt'), '报告.txt.md');
  assert.equal(normalizeMarkdownFileName('a<b>c:d"e/f\\g|h?i*j'), 'a b c d e f g h i j.md');
  assert.equal(normalizeMarkdownFileName('tab\there\u0000'), 'tab here.md');
  assert.equal(normalizeMarkdownFileName('  ..隐藏.. '), '隐藏.md');
  assert.equal(normalizeMarkdownFileName('   '), '问答导出.md');
  assert.equal(normalizeMarkdownFileName('.md'), '问答导出.md');
  assert.equal(normalizeMarkdownFileName('???'), '问答导出.md');
  assert.equal(normalizeMarkdownFileName('CON'), 'CON_.md');
  assert.equal(normalizeMarkdownFileName('lpt1.md'), 'lpt1_.md');
  assert.equal(normalizeMarkdownFileName('😀'.repeat(100)), `${'😀'.repeat(80)}.md`);
});

test('base name length excludes the markdown extension for selection', () => {
  assert.equal(markdownBaseNameLength('报告.md'), 2);
  assert.equal(markdownBaseNameLength('报告.markdown'), 2);
  assert.equal(markdownBaseNameLength('报告'), 2);
});

test('save picker is only used when exposed in a secure context', () => {
  const picker = async () => {};
  assert.equal(supportsSaveFilePicker({ showSaveFilePicker: picker, isSecureContext: true }), true);
  assert.equal(supportsSaveFilePicker({ showSaveFilePicker: picker, isSecureContext: false }), false);
  assert.equal(supportsSaveFilePicker({ isSecureContext: true }), false);
  assert.equal(supportsSaveFilePicker(null), false);
});

test('save picker writes the markdown to the chosen file', async () => {
  const written = [];
  let pickerOptions = null;
  const result = await saveMarkdownWithPicker(async () => '# 内容', '问答.md', {
    windowRef: {
      showSaveFilePicker: async (options) => {
        pickerOptions = options;
        return {
          name: '改过的名字.md',
          createWritable: async () => ({
            write: async (value) => written.push(value),
            close: async () => written.push('<closed>'),
          }),
        };
      },
    },
  });

  assert.deepEqual(result, { status: 'saved', fileName: '改过的名字.md', error: '' });
  assert.deepEqual(written, ['# 内容', '<closed>']);
  assert.equal(pickerOptions.suggestedName, '问答.md');
  assert.equal(pickerOptions.id, 'chat-markdown-export');
  assert.deepEqual(pickerOptions.types[0].accept, { 'text/markdown': ['.md', '.markdown'] });
});

test('content is produced only after a file is chosen, and a failure is reported as such', async () => {
  const steps = [];
  let aborted = false;
  const result = await saveMarkdownWithPicker(
    async () => {
      steps.push('produce');
      throw new Error('fetch failed');
    },
    '问答.md',
    {
      windowRef: {
        showSaveFilePicker: async () => {
          steps.push('picker');
          return {
            name: '问答.md',
            createWritable: async () => ({
              write: async () => steps.push('write'),
              close: async () => {},
              abort: async () => {
                aborted = true;
              },
            }),
          };
        },
      },
    },
  );

  assert.deepEqual(steps, ['picker', 'produce']);
  assert.deepEqual(result, { status: 'error', fileName: '问答.md', error: '导出内容生成失败，请重试' });
  assert.equal(aborted, false, 'no writable is opened before the content exists');
});

test('cancelling the save picker is not an error', async () => {
  const result = await saveMarkdownWithPicker(async () => '# 内容', '问答.md', {
    windowRef: {
      showSaveFilePicker: async () => {
        throw new DOMException('cancelled', 'AbortError');
      },
    },
  });

  assert.deepEqual(result, { status: 'cancelled', fileName: '', error: '' });
});

test('a rejected save picker asks the caller to fall back to download', async () => {
  const result = await saveMarkdownWithPicker(async () => '# 内容', '问答.md', {
    windowRef: {
      showSaveFilePicker: async () => {
        throw new DOMException('blocked', 'SecurityError');
      },
    },
  });

  assert.equal(result.status, 'unavailable');
});

test('a failed write is reported and the partial file is aborted', async () => {
  let aborted = false;
  const result = await saveMarkdownWithPicker(async () => '# 内容', '问答.md', {
    windowRef: {
      showSaveFilePicker: async () => ({
        name: '问答.md',
        createWritable: async () => ({
          write: async () => {
            throw new DOMException('denied', 'NotAllowedError');
          },
          close: async () => {},
          abort: async () => {
            aborted = true;
          },
        }),
      }),
    },
  });

  assert.equal(result.status, 'error');
  assert.equal(result.fileName, '问答.md');
  assert.match(result.error, /写入失败/);
  assert.equal(aborted, true);
});

test('download fallback saves a markdown blob under the chosen name and cleans up', () => {
  const body = {
    child: null,
    appendChild(node) {
      this.child = node;
      node.parentNode = this;
    },
    removeChild(node) {
      this.child = null;
      node.parentNode = null;
    },
  };
  const link = {
    clicked: false,
    click() {
      this.clicked = true;
    },
  };
  const scheduled = [];
  const revoked = [];
  let blobInput = null;
  class FakeBlob {
    constructor(parts, options) {
      blobInput = { parts, options };
    }
  }

  const result = downloadMarkdownFile('# 内容', '我的问答.md', {
    documentRef: { body, createElement: () => link },
    urlApi: {
      createObjectURL: () => 'blob:example',
      revokeObjectURL: (url) => revoked.push(url),
    },
    BlobRef: FakeBlob,
    schedule: (callback) => scheduled.push(callback),
  });

  assert.deepEqual(result, { ok: true, error: '' });
  assert.equal(link.clicked, true);
  assert.equal(link.download, '我的问答.md');
  assert.equal(link.href, 'blob:example');
  assert.deepEqual(blobInput, {
    parts: ['# 内容'],
    options: { type: 'text/markdown;charset=utf-8' },
  });
  assert.equal(body.child, null);
  assert.deepEqual(revoked, []);
  scheduled.forEach((callback) => callback());
  assert.deepEqual(revoked, ['blob:example']);
});

test('download fallback reports unsupported environments', () => {
  assert.deepEqual(downloadMarkdownFile('# 内容', 'a.md', { documentRef: null }), {
    ok: false,
    error: '当前浏览器不支持文件下载',
  });
});
