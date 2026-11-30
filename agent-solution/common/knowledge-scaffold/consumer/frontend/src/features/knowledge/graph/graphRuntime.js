// Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
const TOOL_KINDS = new Set(['tool', 'business_data', 'web_search']);
const NODE_COLLECTIONS = ['nodes', 'hits'];
const RELATION_COLLECTIONS = ['edges', 'relationships'];
const TOOL_ACTIONS = {
  ontology_context: { field: 'key', label: '读取本体' },
  ontology_evidence_search: { label: '检索本体证据' },
  business_data_search: { field: 'entity', type: 'object', label: '查询数据' },
  execute_script: { field: 'operation_key', type: 'operation', label: '执行计算' },
};
const RESOURCE_ACTION_LABELS = { object: '读取实体', operation: '读取操作' };

const stringValue = (value) => (value == null ? '' : String(value).trim());
const aliasValue = (value) => stringValue(value).replace(/\\/gu, '/');

const structuredValue = (value) =>
  value && typeof value === 'object' && !Array.isArray(value) ? value : {};

const selectionFrom = (value) => ({
  ontologyId: stringValue(value?.ontology_id),
  version: stringValue(value?.ontology_version || value?.context_meta?.ontology_version),
});

const nodeTypeForResource = (value) =>
  value === 'object' || value === 'operation' ? value : '';

const buildNodeIndex = (nodes = []) => {
  const aliases = new Map();
  const nodesById = new Map();
  nodes.forEach((node) => {
    nodesById.set(node.id, node);
    const source = aliasValue(node.source);
    const candidates = [node.id, node.key, node.label, source, source.split('/').at(-1)];
    candidates.map(aliasValue).filter(Boolean).forEach((alias) => {
      if (!aliases.has(alias)) {
        aliases.set(alias, new Set());
      }
      aliases.get(alias).add(node.id);
    });
  });
  return { aliases, nodesById };
};

const resolveCandidate = (value, index, type = '') => {
  const candidate = aliasValue(value);
  const matches = index.nodesById.has(candidate) ?
    [candidate] : [...(index.aliases.get(candidate) || [])];
  const filtered = matches.filter((id) => !type || index.nodesById.get(id)?.type === type);
  return filtered.length === 1 ? filtered : [];
};

const referenceTargets = (reference, index) => {
  if (typeof reference === 'string') {
    return resolveCandidate(reference, index);
  }
  if (!reference || typeof reference !== 'object') {
    return [];
  }
  const resource = reference.resource || reference.type;
  const type = nodeTypeForResource(resource);
  if (resource && !type) {
    return [];
  }
  if (!reference.id && !type) {
    return [];
  }
  return resolveCandidate(reference.id ?? reference.key ?? reference.source_path, index, type);
};

const outputReferences = (output, index) => {
  const rootReference = output.resource ? output : null;
  const nodeIds = new Set(referenceTargets(rootReference, index));
  const relations = [];
  NODE_COLLECTIONS.forEach((field) => {
    const references = Array.isArray(output[field]) ? output[field] : [];
    references.forEach((reference) => referenceTargets(reference, index).forEach((id) => nodeIds.add(id)));
  });
  RELATION_COLLECTIONS.forEach((field) => {
    const records = Array.isArray(output[field]) ? output[field] : [];
    records.forEach((record) => {
      if (!record || typeof record !== 'object') {
        return;
      }
      const sources = referenceTargets(record.source, index);
      const targets = referenceTargets(record.target, index);
      if (sources.length === 1 && targets.length === 1 && sources[0] !== targets[0]) {
        relations.push({
          source: sources[0], target: targets[0],
          type: stringValue(record.type),
        });
        nodeIds.add(sources[0]);
        nodeIds.add(targets[0]);
      }
    });
  });
  return { nodeIds, relations };
};

const unitSelection = ({ input, output }) => {
  const requested = selectionFrom(input);
  const projected = selectionFrom(output);
  const ontologyId = requested.ontologyId || projected.ontologyId;
  return {
    ontologyId,
    version: requested.version || (projected.ontologyId === ontologyId ? projected.version : ''),
  };
};

const toolUnit = (value, turn, position, scope) => ({
  value,
  input: structuredValue(value.input),
  output: structuredValue(value.parsedOutput),
  toolName: stringValue(value.toolName),
  key: `${turn.runId || ''}:${scope}:${value.toolCallId || value.key || position}`,
  timestamp: Number.isFinite(value.startedAt) ? value.startedAt : null,
  sourceOrder: Number.isFinite(value.sourceOrder) ? value.sourceOrder : null,
  position,
});

/** Read only the canonical conversation model; hydration belongs to the chat adapters. */
const collectTurnUnits = (turn) => {
  const units = new Map();
  const visit = (block, scope = '') => {
    if (TOOL_KINDS.has(block.kind)) {
      const unit = toolUnit(block, turn, units.size, scope);
      const previous = units.get(unit.key);
      units.set(unit.key, {
        ...unit,
        position: previous?.position ?? unit.position,
        timestamp: previous?.timestamp ?? unit.timestamp,
        sourceOrder: previous?.sourceOrder ?? unit.sourceOrder,
      });
    }
    const group = block.group || (block.subtype === 'group' ? block : null);
    group?.children?.forEach((child, childIndex) => {
      const childScope = child.key || `${scope}:${childIndex}`;
      child.items?.forEach((item) => visit(item, childScope));
    });
  };
  (turn?.blocks || []).forEach((block) => visit(block));
  return [...units.values()];
};

const orderUnits = (units) => {
  const hasSharedOrder = units.every((unit) => unit.sourceOrder !== null);
  return units.sort((left, right) => {
    const sourceOrder = hasSharedOrder ? left.sourceOrder - right.sourceOrder : 0;
    const timestampOrder = (left.timestamp ?? Infinity) - (right.timestamp ?? Infinity);
    return sourceOrder || timestampOrder || left.position - right.position;
  });
};

/** Normalize and order calls once so package selection and replay share the same history. */
export const prepareGraphReasoningTurns = (turns = []) => turns.map((turn) => ({
  turn,
  units: orderUnits(collectTurnUnits(turn)).map((unit) => ({ ...unit, selection: unitSelection(unit) })),
}));

export const isGraphTurnLive = (turn) =>
  !turn?.terminal && ['running', 'queued'].includes(turn?.status);

export const graphEdgeIdentity = (edge, index = 0) =>
  [edge?.source || '', edge?.target || '', edge?.type || edge?.label || 'related', index].join('::');

export const resolveGraphReasoningSelection = (preparedTurns = [], preferred = {}) => {
  const selections = preparedTurns.flatMap(({ units }) => units.map((unit) => unit.selection))
    .filter((selection) => selection.ontologyId);
  const ontologyId = stringValue(preferred.ontologyId) || selections.at(-1)?.ontologyId || '';
  const matching = [...selections].reverse().find((selection) =>
    selection.ontologyId === ontologyId && selection.version,
  );
  return { ontologyId, version: stringValue(preferred.version) || matching?.version || '' };
};

const toolAction = ({ toolName, input }, index) => {
  const action = Object.hasOwn(TOOL_ACTIONS, toolName) ? TOOL_ACTIONS[toolName] : { label: '访问本体' };
  const type = action.type || nodeTypeForResource(input.resource);
  const key = action.field ? input[action.field] : undefined;
  let nodeIds = [];
  if (toolName === 'ontology_context') {
    nodeIds = type ? resolveCandidate(key, index, type) : [];
  } else if (action.field) {
    nodeIds = resolveCandidate(key, index, type);
  }
  return { type, label: action.label, requested: Boolean(key), nodeIds };
};

const reasoningStepForUnit = (unit, turn, index) => {
  const references = outputReferences(unit.output, index);
  const action = toolAction(unit, index);
  const actionNodeIds = action.requested ? action.nodeIds : [...references.nodeIds].filter((id) =>
    !action.type || index.nodesById.get(id)?.type === action.type,
  );
  const types = new Set(actionNodeIds.map((id) => index.nodesById.get(id)?.type));
  const resource = action.type || (types.size === 1 ? [...types][0] : '');
  const label = unit.toolName === 'ontology_context' ? RESOURCE_ACTION_LABELS[resource] || action.label : action.label;
  const nodeIds = [...new Set([
    ...actionNodeIds, ...references.relations.flatMap((relation) => [relation.source, relation.target]),
  ])];
  return {
    key: unit.key,
    toolName: unit.toolName,
    resource,
    label,
    nodeIds,
    actionNodeIds,
    relations: references.relations,
    timestamp: unit.timestamp,
    live: unit.value.status === 'running' && isGraphTurnLive(turn),
    error: unit.value.status === 'error' || Boolean(unit.value.error),
  };
};

const stepsForTurn = (graph, { turn, units }, ontologyId, index) => {
  const packageIds = new Set(units.map((unit) => unit.selection.ontologyId).filter(Boolean));
  let inheritedId = ontologyId;
  if (packageIds.size) {
    inheritedId = packageIds.size === 1 ? [...packageIds][0] : '';
  }
  const scopedUnits = units.filter(({ selection }) =>
    !ontologyId || (selection.ontologyId || inheritedId) === ontologyId,
  );
  const versions = new Set(scopedUnits.map((unit) => unit.selection.version).filter(Boolean));
  return scopedUnits.filter(({ selection }) => {
    if (!graph?.version) {
      return true;
    }
    if (selection.version) {
      return selection.version === graph.version;
    }
    // Unversioned calls can inherit a snapshot only when the turn's version is unambiguous.
    return !versions.size || (versions.size === 1 && versions.has(graph.version));
  }).map((unit) => reasoningStepForUnit(unit, turn, index)).filter((step) => step.nodeIds.length);
};

/** Keep a session-wide replay while isolating each turn's tool identities and package scope. */
export const buildConversationGraphReasoningSteps = (graph, preparedTurns = [], ontologyId = '') => {
  const index = buildNodeIndex(graph?.nodes);
  return preparedTurns.flatMap((prepared, position) => {
    const { turn } = prepared;
    const turnKey = turn.key || turn.runId || String(position);
    return stepsForTurn(graph, prepared, ontologyId, index).map((step) => ({
      ...step,
      key: `${turnKey}:${step.key}`,
      turnNumber: position + 1,
      live: position === preparedTurns.length - 1 && step.live,
    }));
  });
};
