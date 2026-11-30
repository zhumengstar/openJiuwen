// Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
import test from 'node:test';
import assert from 'node:assert/strict';
import {
  stripFrontmatter, resolveKnowledgeLink, summarizeKnowledgeFiles, isViewableKnowledgeFile,
} from './knowledgeDocument.js';
test('frontmatter strips only a closed leading block across LF, CRLF and BOM', () => {
  for (const newline of ['\n', '\r\n']) {
    for (const bom of ['', '\uFEFF']) {
      const input = `${bom}---${newline}title: sample${newline}---${newline}# Body`;
      assert.equal(stripFrontmatter(input), '# Body');
      assert.ok(input.includes('title: sample'));
    }
  }
});
test('body dividers and unclosed metadata are preserved', () => {
  for (const input of ['# Body\n---\nText', '---\ntitle: sample\n# Body']) {
    assert.equal(stripFrontmatter(input), input);
  }
});
test('relative links stay within the current knowledge package', () => {
  assert.equal(resolveKnowledgeLink('./equipment.md', 'objects/index.md'), 'objects/equipment.md');
  assert.equal(resolveKnowledgeLink('../operations/inspection.md', 'objects/index.md'), 'operations/inspection.md');
  assert.equal(resolveKnowledgeLink('./%E8%AE%BE%E5%A4%87.md', 'objects/index.md'), 'objects/设备.md');
});
test('external URLs and paths escaping the package are not internal navigation', () => {
  for (const href of ['../../secret.md', '/root.md', '//example.com', 'https://example.com',
    'javascript:alert(1)', '%2froot.md', '%5cfile.md', '%zz', '#section']) {
    assert.equal(resolveKnowledgeLink(href, 'objects/index.md'), null);
  }
});
test('overview counts files recursively without counting directories', () => {
  assert.equal(summarizeKnowledgeFiles([{ type: 'dir', children: [{ type: 'file' }] }, { type: 'file' }]), 2);
});

test('document navigation accepts only previewable files in the selected tree', () => {
  const tree = [{
    path: 'objects', type: 'dir', children: [
      { path: 'objects/example.md', type: 'file', viewable: true },
      { path: 'objects/archive.zip', type: 'file', viewable: false },
    ]
  }];
  assert.equal(isViewableKnowledgeFile(tree, 'objects/example.md'), true);
  for (const path of ['objects', 'objects/archive.zip', 'objects/missing.md']) {
    assert.equal(isViewableKnowledgeFile(tree, path), false);
  }
});
