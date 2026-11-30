// Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
import { graphEdgeIdentity } from './graphRuntime.js';

const endpointKey = ({ source, target }) => JSON.stringify([source, target]);

const indexEdges = (edges) => {
  const index = new Map();
  edges.forEach((edge) => {
    const key = endpointKey(edge);
    if (!index.has(key)) {
      index.set(key, []);
    }
    index.get(key).push(edge);
  });
  return index;
};

const recordedEdges = (index, relation) => {
  const candidates = index.get(endpointKey(relation)) || [];
  if (relation.type) {
    return candidates.filter((edge) => edge.type === relation.type);
  }
  return candidates.length === 1 ? candidates : [];
};

export const buildReasoningFrame = (graph, steps = [], cursor = steps.length - 1) => {
  const visibleSteps = steps.slice(0, Math.max(0, cursor + 1));
  const current = visibleSteps.at(-1) || null;
  const activeNodes = new Set(current?.nodeIds || []);
  const visitedNodes = new Set(visibleSteps.flatMap((step) => step.nodeIds));
  const nodeActions = new Map();
  const edges = (graph?.edges || []).map((edge, index) => ({
    ...edge,
    key: graphEdgeIdentity(edge, index),
    connected: visitedNodes.has(edge.source) && visitedNodes.has(edge.target),
    relatedToCurrent: activeNodes.has(edge.source) || activeNodes.has(edge.target),
    visited: false,
    active: false,
    action: null,
  }));
  const edgeIndex = indexEdges(edges);
  visibleSteps.forEach((step) => {
    const action = { key: step.key, label: step.label || '访问本体', error: Boolean(step.error) };
    (step.actionNodeIds || []).forEach((id) => nodeActions.set(id, action));
    (step.relations || []).forEach((relation) => {
      recordedEdges(edgeIndex, relation).forEach((edge) => {
        edge.visited = true;
        edge.active = step === current;
        edge.action = action;
      });
    });
  });
  return {
    current, activeNodes, visitedNodes, nodeActions, edges,
  };
};
