// Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
import { useCallback, useEffect, useRef, useState } from 'react';

import useOntologyGraph from './useOntologyGraph';
import useGraphExpansion from './useGraphExpansion';
import StaticOntologyGraphCanvas from './StaticOntologyGraphCanvas';
import './ontologyGraphPanel.css';
import {
  EmptyState,
  SectionCard,
  StatusTag,
} from '../../../shared/ui/primitives';

// eslint-disable-next-line max-lines-per-function -- Preserve established boundary.
export default function OntologyGraphPanel({
  ontologyId,
  version,
}) {
  const { graph, loading, error, reload } = useOntologyGraph({ ontologyId, version });
  const { expanded: fullScreen, rootRef: shellRef, toggle: toggleFullScreen } = useGraphExpansion();
  const [resetStatus, setResetStatus] = useState('');
  const [viewRevision, setViewRevision] = useState(0);
  const resetTimerRef = useRef(null);

  useEffect(() => () => window.clearTimeout(resetTimerRef.current), []);

  const resetView = useCallback(() => {
    setViewRevision((revision) => revision + 1);
    window.clearTimeout(resetTimerRef.current);
    setResetStatus('本体图视图已重置');
    resetTimerRef.current = window.setTimeout(() => setResetStatus(''), 1200);
  }, []);

  if (loading) {
    return (
      <div className="kb-tab-body">
        <SectionCard>
          <div className="empty">图谱加载中…</div>
        </SectionCard>
      </div>
    );
  }
  if (error) {
    return (
      <div className="kb-tab-body">
        <SectionCard>
          <EmptyState
            title="本体图加载失败"
            description={error}
            action={
              <button className="btn" onClick={reload}>
                重试
              </button>
            }
          />
        </SectionCard>
      </div>
    );
  }
  if (!graph?.nodes?.length) {
    return (
      <div className="kb-tab-body">
        <SectionCard>
          <EmptyState
            title="暂无本体图节点"
            description="当前版本尚未生成对象或操作节点。"
          />
        </SectionCard>
      </div>
    );
  }

  return (
    <div
      ref={shellRef}
      className={`ontology-graph-panel ${fullScreen ? 'fullscreen' : ''}`}
      role={fullScreen ? 'dialog' : undefined}
      aria-modal={fullScreen || undefined}
      aria-label={fullScreen ? '全屏本体结构图' : undefined}
      tabIndex={fullScreen ? -1 : undefined}
    >
      <SectionCard
        title="本体结构图"
        description={`${graph.name || ontologyId} · ${graph.version || version || '当前版本'}`}
        actions={
          <div className="ontology-graph-toolbar">
            <StatusTag>{graph.stats?.operation_count || 0} 个操作</StatusTag>
            <StatusTag>{graph.stats?.object_count || 0} 个对象</StatusTag>
            <button type="button" className="btn" onClick={resetView}>
              重置视图
            </button>
            <button
              type="button"
              className="btn"
              aria-pressed={fullScreen}
              onClick={toggleFullScreen}
            >
              {fullScreen ? '退出全屏' : '全屏查看'}
            </button>
          </div>
        }
      >
        <div className="ontology-graph-legend" aria-label="本体图图例">
          <span>
            <i className="object" />
            业务对象 · 外圈
          </span>
          <span>
            <i className="operation" />
            操作 · 内圈
          </span>
          <span>
            <i className="edge" />
            本体关系
          </span>
          <span>静态结构 · 点击或按 Enter、空格查看节点关联</span>
          <span className="ontology-graph-help">
            “正文涉及”“文档链接”仅表示文档关联；具体业务关系按本体定义显示。
          </span>
        </div>
        <StaticOntologyGraphCanvas key={`${ontologyId}:${version}:${viewRevision}`} graph={graph} />
        <div
          className="ontology-graph-status"
          role="status"
          aria-live="polite"
        >
          {resetStatus}
        </div>
      </SectionCard>
    </div>
  );
}
