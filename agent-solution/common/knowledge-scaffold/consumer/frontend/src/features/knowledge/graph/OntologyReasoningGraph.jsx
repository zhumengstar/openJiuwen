// Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
import { useMemo, useState } from 'react';
import { AlertCircle, LoaderCircle, Maximize2, Minimize2, Network, Pause, Play, Radio, RotateCcw } from 'lucide-react';

import {
  buildConversationGraphReasoningSteps, isGraphTurnLive, prepareGraphReasoningTurns, resolveGraphReasoningSelection,
} from './graphRuntime';
import { buildReasoningFrame } from './reasoningGraphModel';
import useOntologyGraph from './useOntologyGraph';
import useReasoningPlayback from './useReasoningPlayback';
import useGraphExpansion from './useGraphExpansion';
import ReasoningGraphCanvas from './ReasoningGraphCanvas';
import './ontologyReasoningGraph.css';

function GraphPlaceholder({ loading, error, ontologyId, reload }) {
  let title = '等待本体上下文';
  let description = '选择知识包，或等待智能体访问本体后，在这里查看节点联动。';
  if (loading) {
    title = '正在加载本体图谱';
    description = '即将展示当前知识包的实体、操作与关系。';
  } else if (error) {
    title = '本体图谱加载失败';
    description = error;
  } else if (ontologyId) {
    title = '当前知识包暂无本体节点';
    description = '知识包中的对象和操作定义会显示在这里。';
  }
  const Icon = loading ? LoaderCircle : Network;
  return (
    <div className="reasoning-placeholder" role={error ? 'alert' : 'status'}>
      <Icon size={32} />
      <strong>{title}</strong>
      <p>{description}</p>
      {error && <button type="button" className="btn" onClick={reload}>重新加载</button>}
    </div>
  );
}

function ReasoningLegend() {
  return (
    <div className="reasoning-legend" aria-label="本体图谱图例">
      <span><i className="reasoning-legend-object" />实体</span>
      <span><i className="reasoning-legend-operation" />操作</span>
      <span><i className="reasoning-legend-relation" />本体关系</span>
      <span><i className="reasoning-legend-path" />已访问节点间关系</span>
      <span><i className="reasoning-legend-inferred" />推断关系</span>
      <span><i className="reasoning-legend-current" />当前节点</span>
    </div>
  );
}

function NodeDetails({ node, steps, frame }) {
  if (!node) {
    return <div className="reasoning-node-empty">点击图中节点，查看本体定义与访问情况</div>;
  }
  const visits = steps.filter((step) => step.nodeIds.includes(node.id)).length;
  return (
    <section className="reasoning-node-detail" aria-label="节点详情">
      <div>
        <span>{node.type === 'operation' ? '操作' : '实体'}</span>
        <strong>{node.label || node.key}</strong>
        <small>{frame.visitedNodes.has(node.id) ? `累计访问 ${visits} 次` : '当前进度未访问'}</small>
      </div>
      {node.description && <p>{node.description}</p>}
      {node.source && <code>{node.source}</code>}
    </section>
  );
}

function PlaybackControls({ playback, live, total }) {
  const canPause = playback.playing || (playback.following && live);
  const label = canPause ? '暂停联动' : '播放回放';
  return (
    <div className="reasoning-playback">
      <div className="reasoning-playback-actions">
        <button type="button" aria-label={label} title={label} disabled={!total}
          onClick={canPause ? playback.pause : playback.play}>
          {canPause ? <Pause size={14} /> : <Play size={14} />}
        </button>
        <button type="button" aria-label="从头回放" title="从头回放" disabled={!total} onClick={playback.replay}>
          <RotateCcw size={14} />
        </button>
        <span>步骤 {total ? playback.cursor + 1 : 0} / {total}</span>
        {!playback.following && (
          <button type="button" className="reasoning-follow" onClick={playback.follow}>
            <Radio size={12} />跟随实时
          </button>
        )}
      </div>
      <input type="range" min="0" max={Math.max(0, total - 1)} value={Math.max(0, playback.cursor)}
        aria-label="推理回放进度" disabled={!total} onChange={(event) => playback.seek(Number(event.target.value))} />
    </div>
  );
}

function CurrentReasoningStep({ frame, playback, nodesById }) {
  const currentLabels = (frame.current?.nodeIds || []).map((id) => nodesById.get(id)?.label).filter(Boolean);
  const progress = `${playback.cursor + 1}/${playback.steps.length}`;
  const label = frame.current ?
    `第 ${frame.current.turnNumber} 轮 · ${frame.current.label} · ${progress}` :
    '本体推理';
  return (
    <div className="reasoning-current" data-error={Boolean(frame.current?.error)} aria-live="polite">
      {frame.current?.error ? <AlertCircle size={18} /> : <Network size={18} />}
      <div>
        <small>{label}</small>
        <strong title={currentLabels.join('、')}>{currentLabels.join('、') || '等待本轮访问对象或操作'}</strong>
      </div>
    </div>
  );
}

const playbackStatus = (playback, live, turnNumber) => {
  if (!playback.following) {
    return playback.playing ? '正在回放' : '回放已暂停';
  }
  if (!playback.steps.length) {
    return '等待本体访问';
  }
  if (playback.steps.at(-1).turnNumber !== turnNumber) {
    return live ? '等待本轮本体访问' : '沿用会话图谱';
  }
  return live ? '实时联动' : '本轮已结束';
};

function ReasoningGraphScene({ graph, turn, steps, turnNumber, active }) {
  const { expanded, rootRef, toggle } = useGraphExpansion();
  const playback = useReasoningPlayback(steps, active);
  const [selectedId, setSelectedId] = useState('');
  const frame = useMemo(
    () => buildReasoningFrame(graph, playback.steps, playback.cursor),
    [graph, playback.steps, playback.cursor],
  );
  const nodesById = useMemo(() => new Map(graph.nodes.map((node) => [node.id, node])), [graph.nodes]);
  const selectedNode = nodesById.get(selectedId || frame.current?.nodeIds[0]);
  const live = isGraphTurnLive(turn);
  const status = playbackStatus(playback, live, turnNumber);
  const operationCount = graph.nodes.filter((node) => node.type === 'operation').length;
  return (
    <div className={`reasoning-graph ${expanded ? 'is-expanded' : ''}`} ref={rootRef}
      role={expanded ? 'dialog' : 'region'} aria-label="本体推理图谱" aria-modal={expanded || undefined} tabIndex={-1}>
      <div className="reasoning-header">
        <div><strong>{graph.name || '本体图谱'}</strong>
          <span>会话累计 · 第 {turnNumber || 1} 轮 · {graph.version || '当前版本'}</span>
        </div>
        <button type="button" aria-label={expanded ? '退出全屏图谱' : '全屏查看图谱'} onClick={toggle}>
          {expanded ? <Minimize2 size={15} /> : <Maximize2 size={15} />}
        </button>
      </div>
      <div className="reasoning-stats">
        <span><b>{operationCount}</b> 操作</span>
        <span><b>{graph.nodes.length - operationCount}</b> 实体</span>
        <span className="reasoning-visited-count"><b>{frame.visitedNodes.size}</b> 已访问</span>
        <span className="reasoning-status" data-live={playback.following && live}><i />{status}</span>
      </div>
      <CurrentReasoningStep frame={frame} playback={playback} nodesById={nodesById} />
      <ReasoningGraphCanvas graph={graph} frame={frame} selectedId={selectedNode?.id} onSelect={setSelectedId}
        animated={active && (playback.playing || (playback.following && frame.current?.live))} />
      <ReasoningLegend />
      <div className="reasoning-steps" aria-label="本体访问步骤">
        {playback.steps.slice(Math.max(0, playback.cursor - 2), playback.cursor + 3).map((step, offset) => {
          const index = Math.max(0, playback.cursor - 2) + offset;
          const names = step.nodeIds.map((id) => nodesById.get(id)?.label || id).join('、');
          return (
            <button type="button" key={step.key} title={`${step.label}：${names}`}
              aria-label={`步骤 ${index + 1}：${names}`} aria-current={index === playback.cursor ? 'step' : undefined}
              onClick={() => playback.seek(index)}>
              <b>{String(index + 1).padStart(2, '0')}</b><span>第 {step.turnNumber} 轮 · {names}</span>
            </button>
          );
        })}
      </div>
      <PlaybackControls playback={playback} live={live} total={playback.steps.length} />
      <NodeDetails node={selectedNode} steps={playback.steps.slice(0, playback.cursor + 1)} frame={frame} />
    </div>
  );
}

export default function OntologyReasoningGraph({
  ontologyId = '', version = '', turns = [], scopeKey = '', active = true,
}) {
  const preparedTurns = useMemo(() => prepareGraphReasoningTurns(turns), [turns]);
  const selection = useMemo(
    () => resolveGraphReasoningSelection(preparedTurns, { ontologyId, version }),
    [preparedTurns, ontologyId, version],
  );
  const { graph, loading, error, reload } = useOntologyGraph(selection, scopeKey);
  const steps = useMemo(
    () => buildConversationGraphReasoningSteps(graph, preparedTurns, selection.ontologyId),
    [graph, preparedTurns, selection.ontologyId],
  );
  if (!graph?.nodes.length) {
    return <GraphPlaceholder loading={loading} error={error} ontologyId={selection.ontologyId} reload={reload} />;
  }
  return (
    <ReasoningGraphScene key={`${scopeKey}:${selection.ontologyId}:${graph.version}`}
      graph={graph} turn={turns.at(-1)} steps={steps} turnNumber={turns.length} active={active} />
  );
}
