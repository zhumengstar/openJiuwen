// Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
import { useId } from 'react';

import OntologyGraphCanvas from './OntologyGraphCanvas';
import { ontologyEdgeLabel } from './ontologyGraphLabels';
import { ontologyEdgePath } from './ontologyGraphLayout';

const shortLabel = (label) => {
  const characters = Array.from(label || '');
  return characters.length > 16 ? `${characters.slice(0, 15).join('')}…` : label;
};

function ReasoningActionLabel({ action, active, visible = true, x = 0, y = 0, angle = 0, className }) {
  const width = Array.from(action.label).length * 14 + 18;
  return (
    <g className={`reasoning-action-label ${className}`}
      data-emphasized={active} data-visible={visible || active} data-error={action.error}
      transform={`translate(${x}, ${y}) rotate(${angle})`} aria-hidden="true">
      <rect x={-width / 2} y="-12" width={width} height="24" rx="5" />
      <text>{action.label}</text>
    </g>
  );
}

function ReasoningEdge({ edge, positions, markerId, animated, showLabel }) {
  const source = positions.get(edge.source);
  const target = positions.get(edge.target);
  if (!source || !target) {
    return null;
  }
  const geometry = ontologyEdgePath(source, target);
  const state = edge.active ? 'active' : 'idle';
  const passiveState = edge.connected ? 'related' : 'unvisited';
  const relation = ontologyEdgeLabel(edge);
  let description = `本体关系：${relation}`;
  if (edge.action) {
    description = `${edge.action.label} · ${description}`;
  } else if (edge.connected) {
    description = `两端节点已访问 · ${description}`;
  }
  return (
    <g
      className="reasoning-edge"
      data-state={edge.visited ? state : passiveState}
      data-emphasized={edge.connected && edge.relatedToCurrent}
      data-confidence={edge.confidence || 'explicit'}
      aria-hidden="true"
    >
      <title>{description}</title>
      <path d={geometry.path} markerEnd={edge.visited || edge.connected ? `url(#${markerId})` : undefined} />
      {edge.active && animated && <path className="reasoning-edge-flow" d={geometry.path} />}
      <path className="reasoning-edge-target" d={geometry.path} />
      {edge.action && (
        <ReasoningActionLabel key={edge.action.key} action={edge.action} active={edge.active}
          visible={showLabel} className="reasoning-edge-label"
          x={geometry.label.x} y={geometry.label.y} angle={geometry.label.angle} />
      )}
    </g>
  );
}

function ReasoningNode({ node, position, frame, selected, showLabel, onSelect }) {
  const active = frame.activeNodes.has(node.id);
  const visited = frame.visitedNodes.has(node.id);
  const operation = node.type === 'operation';
  const action = frame.nodeActions.get(node.id);
  let state = visited ? 'visited' : 'idle';
  if (active) {
    state = frame.current?.error ? 'error' : 'active';
  }
  const label = node.label || node.key || node.id;
  const statusLabel = { idle: '未访问', visited: '已访问', active: '当前访问', error: '访问失败' }[state];
  const description = [label, statusLabel, action?.label].filter(Boolean).join(' · ');
  return (
    <g
      className="reasoning-node"
      data-state={state}
      data-type={operation ? 'operation' : 'object'}
      data-selected={selected}
      data-node-id={node.id}
      transform={`translate(${position.x}, ${position.y})`}
      role="button"
      tabIndex={0}
      aria-label={`${operation ? '操作' : '实体'}，${description}`}
      aria-pressed={selected}
      onClick={() => onSelect(node.id)}
      onKeyDown={(event) => {
        if (['Enter', ' '].includes(event.key)) {
          event.preventDefault();
          onSelect(node.id);
        }
      }}
    >
      <title>{description}</title>
      <circle className="reasoning-node-target" r="19" />
      <circle className="reasoning-node-halo" r="21" />
      {operation ? (
        <rect className="reasoning-node-shape" x="-8" y="-8" width="16" height="16" transform="rotate(45)" />
      ) : (
        <circle className="reasoning-node-shape" r={active ? 10 : 7} />
      )}
      <text key={`name:${operation ? frame.current?.key : node.id}`}
        className={`reasoning-node-label${operation ? ' reasoning-transient-label' : ''}`}
        data-emphasized={operation && active} data-visible={showLabel || visited} y="-19">
        {shortLabel(label)}
      </text>
      {action && (
        <ReasoningActionLabel key={`action:${action.key}`} action={action}
          active={active && action.key === frame.current?.key}
          className="reasoning-node-action" y={-53} />
      )}
    </g>
  );
}

export default function ReasoningGraphCanvas({ graph, frame, animated, selectedId, onSelect }) {
  const markerId = `reasoning-arrow-${useId().replace(/:/gu, '')}`;
  return (
    <OntologyGraphCanvas nodes={graph.nodes} className="reasoning-canvas" animated={animated}
      label="本体推理联动图，可拖动平移" hint="拖动平移 · 点击节点查看详情">
      {({ positions, zoom }) => <>
        <defs>
          <marker id={markerId} viewBox="0 0 10 10" refX="9" refY="5" markerWidth="5" markerHeight="5" orient="auto">
            <path d="M 0 0 L 10 5 L 0 10 z" fill="currentColor" />
          </marker>
        </defs>
        {frame.edges.map((edge) => (
          <ReasoningEdge key={edge.key} edge={edge} positions={positions} markerId={markerId}
            animated={animated} showLabel={zoom > 1.25 || frame.activeNodes.size < 4} />
        ))}
        {graph.nodes.map((node) => (
          <ReasoningNode key={node.id} node={node} position={positions.get(node.id)} frame={frame}
            selected={selectedId === node.id} showLabel={graph.nodes.length <= 28 || zoom > 1.5} onSelect={onSelect} />
        ))}
      </>}
    </OntologyGraphCanvas>
  );
}
