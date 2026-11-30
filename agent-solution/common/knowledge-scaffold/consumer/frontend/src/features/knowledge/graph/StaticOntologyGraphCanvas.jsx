// Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
import { useId, useMemo, useState } from 'react';
import { X } from 'lucide-react';

import OntologyGraphCanvas from './OntologyGraphCanvas';
import { ontologyEdgeDetails } from './ontologyGraphLabels';
import { ontologyEdgePath } from './ontologyGraphLayout';

const edgeLabelTransform = ({ x, y, angle }) => `translate(${x}, ${y}) rotate(${angle})`;

function parallelLabelOffsets(edges) {
  const groups = new Map();
  edges.forEach((edge, index) => {
    const key = JSON.stringify([edge.source, edge.target]);
    if (!groups.has(key)) {
      groups.set(key, []);
    }
    groups.get(key).push(index);
  });
  return new Map([...groups.values()].flatMap((indexes) =>
    indexes.map((index, row) => [index, (row - (indexes.length - 1) / 2) * 22]),
  ));
}

function nodeNeighborhood(graph, selectedId) {
  const validIds = new Set(graph.nodes.map((node) => node.id));
  if (!validIds.has(selectedId)) {
    return null;
  }
  const nodeIds = new Set([selectedId]);
  const edgeIndexes = new Set();
  (graph.edges || []).forEach((edge, index) => {
    if ((edge.source === selectedId || edge.target === selectedId) &&
      validIds.has(edge.source) && validIds.has(edge.target)) {
      nodeIds.add(edge.source);
      nodeIds.add(edge.target);
      edgeIndexes.add(index);
    }
  });
  return { selectedId, nodeIds, edgeIndexes };
}

function StaticOntologyNode({ node, position, selection, onSelect }) {
  const operation = node.type === 'operation';
  const label = node.label || node.key || node.id;
  let state = selection ? 'muted' : 'idle';
  if (selection?.nodeIds.has(node.id)) {
    state = selection.selectedId === node.id ? 'selected' : 'related';
  }
  return (
    <g className="ontology-static-node" data-type={operation ? 'operation' : 'object'} data-node-id={node.id}
      data-state={state} transform={`translate(${position.x}, ${position.y})`} role="button"
      tabIndex={0} aria-pressed={state === 'selected'}
      aria-label={`${operation ? '操作' : '业务对象'}，${label}，查看关联节点与连线`}
      onClick={() => onSelect(node.id)}
      onKeyDown={(event) => {
        if (['Enter', ' '].includes(event.key)) {
          event.preventDefault();
          onSelect(node.id);
        }
      }}>
      <title>{[label, node.description].filter(Boolean).join(' · ')}</title>
      <circle className="ontology-static-node-target" r="18" />
      <circle className="ontology-static-node-focus" r="18" />
      {operation ? (
        <rect className="ontology-static-node-shape" x="-8" y="-8" width="16" height="16" transform="rotate(45)" />
      ) : (
        <circle className="ontology-static-node-shape" r="7" />
      )}
      <text className="ontology-static-node-label" y="-17">
        {Array.from(label).length > 14 ? `${Array.from(label).slice(0, 13).join('')}…` : label}
      </text>
    </g>
  );
}

function StaticOntologyEdgeLabel({ edge, index, geometry, visible, offset }) {
  const { label: relation, description } = ontologyEdgeDetails(edge);
  const width = Array.from(relation).reduce((total, character) =>
    total + (character.codePointAt(0) <= 0x7f ? 7 : 11), 16,
  );
  return (
    <g className="ontology-static-edge-label" data-edge-label-index={index} data-visible={visible}
      transform={edgeLabelTransform(geometry.label)} aria-hidden="true">
      <title>{description}</title>
      <g transform={`translate(0, ${offset})`}>
        <rect x={-width / 2} y="-10" width={width} height="20" rx="4" />
        <text dy=".35em">{relation}</text>
      </g>
    </g>
  );
}

function StaticOntologyScene({ graph, positions, markerId, selection, onSelect }) {
  const nodesById = useMemo(() => new Map(graph.nodes.map((node) => [node.id, node])), [graph.nodes]);
  const labelOffsets = useMemo(() => parallelLabelOffsets(graph.edges || []), [graph.edges]);
  return (
    <>
      {(graph.edges || []).map((edge, index) => {
        const source = positions.get(edge.source);
        const target = positions.get(edge.target);
        if (!source || !target) {
          return null;
        }
        const description = [
          `${nodesById.get(edge.source)?.label || edge.source} → ${nodesById.get(edge.target)?.label || edge.target}`,
          ontologyEdgeDetails(edge).description,
        ].filter(Boolean).join(' · ');
        const related = Boolean(selection?.edgeIndexes.has(index));
        const state = selection ? 'muted' : 'idle';
        const geometry = ontologyEdgePath(source, target);
        return (
          <g key={`${edge.source}:${edge.target}:${edge.type}:${index}`}>
            <path className="ontology-static-edge" data-state={related ? 'related' : state}
              data-edge-index={index} data-confidence={edge.confidence || 'explicit'} d={geometry.path}
              markerEnd={`url(#${markerId}${related ? '-selected' : ''})`} vectorEffect="non-scaling-stroke">
              <title>{description}</title>
            </path>
            <StaticOntologyEdgeLabel edge={edge} index={index} geometry={geometry}
              visible={related} offset={labelOffsets.get(index)} />
          </g>
        );
      })}
      {graph.nodes.map((node) => (
        <StaticOntologyNode key={node.id} node={node} position={positions.get(node.id)} selection={selection}
          onSelect={onSelect} />
      ))}
    </>
  );
}

export default function StaticOntologyGraphCanvas({ graph }) {
  const [selectedId, setSelectedId] = useState(null);
  const selection = useMemo(() => nodeNeighborhood(graph, selectedId), [graph, selectedId]);
  const selectedNode = selection && graph.nodes.find((node) => node.id === selectedId);
  const selectNode = (id) => setSelectedId((current) => current === id ? null : id);
  const clearSelection = () => setSelectedId(null);
  const markerId = `ontology-static-arrow-${useId().replace(/:/gu, '')}`;
  return (
    <OntologyGraphCanvas nodes={graph.nodes} className="ontology-static-canvas"
      label="静态本体结构图，可拖动平移"
      hint={selection ? '点击已选节点或空白处取消高亮 · 拖动平移' : '点击节点查看关联 · 拖动平移'}
      onBackgroundClick={clearSelection}
      overlay={selectedNode && (
        <div className="ontology-node-selection" aria-label="节点关联信息">
          <div role="status" aria-live="polite">
            <strong title={selectedNode.label || selectedNode.key || selectedNode.id}>
              {selectedNode.label || selectedNode.key || selectedNode.id}
            </strong>
            <small>{selection.nodeIds.size - 1} 个关联节点 · {selection.edgeIndexes.size} 条关系</small>
          </div>
          <button type="button" aria-label="取消节点选择" title="取消节点选择" onClick={clearSelection}>
            <X size={14} />
          </button>
        </div>
      )}>
      {({ positions }) => <>
        <defs>
          <marker id={markerId} viewBox="0 0 10 10" refX="9" refY="5" markerWidth="4" markerHeight="4" orient="auto">
            <path d="M 0 0 L 10 5 L 0 10 z" fill="currentColor" />
          </marker>
          <marker id={`${markerId}-selected`} viewBox="0 0 10 10" refX="9" refY="5"
            markerWidth="4" markerHeight="4" orient="auto">
            <path d="M 0 0 L 10 5 L 0 10 z" fill="var(--color-primary)" />
          </marker>
        </defs>
        <StaticOntologyScene graph={graph} positions={positions}
          markerId={markerId} selection={selection} onSelect={selectNode} />
      </>}
    </OntologyGraphCanvas>
  );
}
