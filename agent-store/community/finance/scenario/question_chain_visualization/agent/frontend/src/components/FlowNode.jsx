import React, { useCallback } from 'react';
import { Handle, Position } from '@xyflow/react';

const STATUS_CONFIG = {
    pending: { label: '等待中', color: '#94a3b8', bg: '#f1f5f9', border: '#e2e8f0' },
    searching: { label: '搜索中', color: '#3b82f6', bg: '#eff6ff', border: '#bfdbfe' },
    analyzing: { label: '分析中', color: '#f59e0b', bg: '#fffbeb', border: '#fde68a' },
    completed: { label: '结论明确', color: '#059669', bg: '#ecfdf5', border: '#a7f3d0' },
    inconclusive: { label: '结论待完善', color: '#d97706', bg: '#fffbeb', border: '#fde68a' },
    ended: { label: '未深入', color: '#9ca3af', bg: '#f9fafb', border: '#d1d5db' },
};

// 与 backend/research_graph.py 中 ANALYSIS_FAILED_CONCLUSION 保持一致
const ANALYSIS_FAILED_CONCLUSION = '该问题当前无法完成分析，已自动标记为待完善。';

const ROOT_CONFIG = {
    label: '开始',
    color: '#059669',
    bg: '#ecfdf5',
    border: '#a7f3d0',
};

const END_CONFIG = {
    label: '最终回答',
    color: '#1570EF',
    bg: '#eff6ff',
    border: '#bfdbfe',
};

/**
 * React Flow 自定义节点 —— 卡片 + 右上角详情按钮 / 结束节点蓝色对勾
 */
export default function FlowNode({ data, id }) {
    const isRoot = data.is_root;
    const isEnd = data.is_end;
    const isSelected = data.selected;
    const isExpanded = data.expanded;
    let cfg;
    if (isRoot) {
        cfg = ROOT_CONFIG;
    } else if (isEnd) {
        cfg = END_CONFIG;
    } else {
        cfg = STATUS_CONFIG[data.status] || STATUS_CONFIG.pending;
    }

    // 分析失败节点（LLM 调用异常后降级）做特殊标识
    const isAnalysisFailed = data.status === 'inconclusive' && data.conclusion === ANALYSIS_FAILED_CONCLUSION;
    if (isAnalysisFailed) {
        cfg = { ...cfg, label: '分析失败' };
    }

    const toggleExpand = useCallback((e) => {
        e.stopPropagation();
        if (data.onNodeExpand) {
            data.onNodeExpand(id);
        }
    }, [data, id]);

    const openDetail = useCallback((e) => {
        e.stopPropagation();
        if (data.onOpenDetail) {
            data.onOpenDetail(id);
        }
    }, [data, id]);

    const handleExplore = useCallback((e) => {
        e.stopPropagation();
        if (data.onExplore) {
            data.onExplore(id);
        }
    }, [data, id]);

    const borderStyle = isRoot || isEnd
        ? { borderTop: `4px solid ${cfg.color}`, background: cfg.bg }
        : { borderLeft: `4px solid ${cfg.color}`, background: cfg.bg };

    // 截断结论摘要，避免节点高度过度膨胀
    const summaryText = data.conclusion && data.conclusion.length > 100
        ? `${data.conclusion.slice(0, 100)}...`
        : data.conclusion;

    return (
        <div
            className={`flow-node ${isRoot ? 'flow-node-root' : ''} ${isEnd ? 'flow-node-end' : ''} ${isSelected ? 'flow-node-selected' : ''} ${isExpanded ? 'flow-node-expanded' : ''}`}
            style={borderStyle}
            onClick={toggleExpand}
        >
            {/* 输入连接点（左侧） */}
            {!isRoot && <Handle type="target" position={Position.Left} style={{ opacity: 0 }} />}

            {/* 头部：状态标签 + 右上角操作区 */}
            <div className="flow-node-header">
                <div className="flow-node-header-left">
                    <span
                        className="flow-node-status-dot"
                        style={{ background: cfg.color }}
                    />
                    <span className="flow-node-status-label" style={{ color: cfg.color }}>
                        {cfg.label}
                    </span>
                </div>

                {/* 结束节点：蓝色对勾图标 */}
                {isEnd && (
                    <span className="flow-node-finish-icon">
                        <svg width="18" height="18" viewBox="0 0 24 24" fill="none">
                            <circle cx="12" cy="12" r="12" fill="#1570EF" />
                            <path d="M7 12l3 3 7-7" stroke="#fff" strokeWidth="2.5" strokeLinecap="round" strokeLinejoin="round" />
                        </svg>
                    </span>
                )}

                {/* 普通节点：详情按钮 */}
                {!isRoot && !isEnd && (
                    <button
                        className="flow-node-detail-btn"
                        onClick={openDetail}
                        title="查看详情"
                    >
                        <svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
                            <rect x="3" y="3" width="18" height="18" rx="2" />
                            <line x1="8" y1="12" x2="16" y2="12" />
                            <line x1="8" y1="8" x2="12" y2="8" />
                            <line x1="8" y1="16" x2="14" y2="16" />
                        </svg>
                    </button>
                )}
            </div>

            {/* 问题标题 */}
            <div className="flow-node-title">{data.question}</div>

            {/* 普通节点展开后的结论摘要 */}
            {!isRoot && !isEnd && isExpanded && summaryText && (
                <div className="flow-node-summary">{summaryText}</div>
            )}

            {/* 结束节点：查看报告链接 */}
            {isEnd && data.conclusion && (
                <div className="flow-node-end-summary">{data.conclusion}</div>
            )}

            {/* 输出连接点（右侧） */}
            {!isEnd && <Handle type="source" position={Position.Right} style={{ opacity: 0 }} />}
        </div>
    );
}
