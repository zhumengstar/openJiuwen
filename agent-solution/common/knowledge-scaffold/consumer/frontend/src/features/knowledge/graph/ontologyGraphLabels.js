// Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
const RELATION_LABELS = {
  calls: '调用',
  uses: '使用',
  uses_object: '使用对象',
  mentions: '提及',
  mentions_object: '提及对象',
  references: '引用',
  object_reference: '对象引用',
  related: '关联',
};

const GENERIC_LABELS = new Set([...Object.keys(RELATION_LABELS), ...Object.values(RELATION_LABELS)]);

const textAssociation = {
  label: '正文涉及',
  description: '来源文档正文出现了目标节点的名称，尚未定义具体的业务关系。',
};
const documentLink = {
  label: '文档链接',
  description: '来源文档链接到目标节点；该链接本身不表示运行调用，也未说明输入、输出等业务角色。',
};

export const ontologyEdgeDetails = (edge) => {
  const label = edge.label?.trim() || edge.type || '';
  if (edge.label?.trim() && !GENERIC_LABELS.has(edge.label.trim())) {
    return { label, description: `图谱定义的关系：${label}。` };
  }
  if (edge.origin === 'ontology_definition') {
    const defined = Object.hasOwn(RELATION_LABELS, label) ? RELATION_LABELS[label] : label || '关联';
    return { label: defined, description: `本体中明确声明的关系：${defined}。` };
  }
  if (edge.origin === 'document_link') {
    return documentLink;
  }
  if (edge.origin === 'text_match') {
    return textAssociation;
  }
  if (GENERIC_LABELS.has(label)) {
    return {
      label: '关联',
      description: '图谱记录了节点关联，但未提供具体业务关系或文档关联依据。',
    };
  }
  return { label: label || '关联', description: label ? `图谱定义的关系：${label}。` : '具体业务关系尚未定义。' };
};

export const ontologyEdgeLabel = (edge) => ontologyEdgeDetails(edge).label;
