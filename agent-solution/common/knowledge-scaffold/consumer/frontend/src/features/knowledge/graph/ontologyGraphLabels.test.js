// Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
import assert from 'node:assert/strict';
import test from 'node:test';

import { ontologyEdgeDetails, ontologyEdgeLabel } from './ontologyGraphLabels.js';

test('generated document links do not imply operation calls or object usage', () => {
  for (const type of ['calls', 'uses_object', 'object_reference']) {
    const details = ontologyEdgeDetails({ type, origin: 'document_link', confidence: 'explicit' });
    assert.equal(details.label, '文档链接');
    assert.match(details.description, /不表示运行调用.*未说明输入、输出/u);
  }
});

test('text matches explain missing business semantics for both operation and object documents', () => {
  for (const type of ['mentions_object', 'object_reference']) {
    const details = ontologyEdgeDetails({ type, origin: 'text_match', confidence: 'inferred' });
    assert.equal(details.label, '正文涉及');
    assert.match(details.description, /正文.*名称.*尚未定义具体的业务关系/u);
  }
});

test('relation types and confidence do not substitute for an explicit origin', () => {
  for (const type of ['mentions', 'mentions_object', 'references', 'object_reference']) {
    assert.equal(ontologyEdgeLabel({ type, confidence: 'inferred' }), '关联');
    assert.equal(ontologyEdgeLabel({ type, confidence: 'explicit' }), '关联');
    assert.equal(ontologyEdgeLabel({ type, origin: 'unknown' }), '关联');
  }
});

test('declared relation names and explicitly declared calls retain their ontology meanings', () => {
  assert.equal(ontologyEdgeLabel({ type: 'uses_object', label: '审核依据' }), '审核依据');
  assert.equal(
    ontologyEdgeLabel({ type: 'uses_object', label: 'uses_object', origin: 'ontology_definition' }),
    '使用对象',
  );
  assert.equal(ontologyEdgeLabel({ type: 'calls', origin: 'ontology_definition' }), '调用');
  assert.equal(ontologyEdgeLabel({ type: 'uses', origin: 'ontology_definition' }), '使用');
  assert.equal(ontologyEdgeLabel({ type: 'custom_relation' }), 'custom_relation');
});

test('unattributed generic edges describe associations without guessing their source', () => {
  assert.equal(ontologyEdgeLabel({ type: 'calls' }), '关联');
  assert.equal(ontologyEdgeLabel({ type: 'uses_object', confidence: 'explicit' }), '关联');
  assert.match(ontologyEdgeDetails({ type: 'references' }).description, /未提供具体业务关系/u);
});
