import React, { useState, useCallback, useMemo, useEffect } from 'react';

const STATUS_CONFIG = {
    pending: { label: '等待中', color: '#94a3b8' },
    searching: { label: '搜索中', color: '#3b82f6' },
    analyzing: { label: '分析中', color: '#f59e0b' },
    completed: { label: '结论明确', color: '#059669' },
    inconclusive: { label: '结论待完善', color: '#d97706' },
    ended: { label: '未深入', color: '#9ca3af' },
};

/**
 * 右侧详情抽屉 —— 点击节点图标弹出
 */
export default function DetailDrawer({
    node,
    onClose,
    onNodeUpdate,
    nodes,
    onNodeSelect,
    taskId,
    taskStatus,
}) {
    const [isExploring, setIsExploring] = useState(false);
    const [exploreError, setExploreError] = useState('');
    // 记录展开的信息来源索引，默认全部折叠
    const [expandedSources, setExpandedSources] = useState(new Set());

    if (!node) return null;

    // 计算当前节点的父节点和直接子节点（排除虚拟结束节点）
    const parentNode = useMemo(() => {
        return nodes?.find(n => n.id === node.parent_id) || null;
    }, [nodes, node.parent_id]);

    const childNodes = useMemo(() => {
        return nodes?.filter(n => n.parent_id === node.id && !n.is_end) || [];
    }, [nodes, node.id]);

    // 切换节点后重置来源展开状态，避免旧状态残留
    useEffect(() => {
        setExpandedSources(new Set());
    }, [node.id]);

    const cfg = STATUS_CONFIG[node.status] || STATUS_CONFIG.pending;
    const isEnded = node.status === 'ended';
    const canExplore = Boolean(taskId) && ['completed', 'failed', 'cancelled'].includes(taskStatus);

    const handleExplore = useCallback(async () => {
        if (isExploring || !canExplore) return;
        setIsExploring(true);
        setExploreError('');
        const originalNode = { ...node };

        // 立即更新节点状态为 searching，给用户即时反馈
        if (onNodeUpdate) {
            onNodeUpdate(taskId, {
                id: node.id,
                status: 'searching',
                conclusion: '正在深入搜索中...',
            });
        }

        try {
            const resp = await fetch('/api/research/extend', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({
                    task_id: taskId,
                    node_id: node.id,
                    question: node.question,
                    depth: node.depth || 0,
                    parent_id: node.parent_id,
                    edge_label: node.edge_label || '',
                }),
            });

            const result = await resp.json().catch(() => ({}));
            if (!resp.ok) {
                const detail = typeof result.detail === 'string' ? result.detail : '';
                throw new Error(result.error || detail || `深入探索失败 (${resp.status})`);
            }
            if (!result.success || !result.node) {
                throw new Error(result.error || '深入探索失败');
            }
            onNodeUpdate?.(taskId, result.node);
        } catch (err) {
            setExploreError(err.message);
            // 恢复请求前的完整节点，避免覆盖原结论和来源
            onNodeUpdate?.(taskId, originalNode);
        } finally {
            setIsExploring(false);
        }
    }, [canExplore, isExploring, node, onNodeUpdate, taskId]);

    return (
        <>
            {/* 背景遮罩 */}
            <div className="detail-overlay" onClick={onClose} />

            {/* 右侧抽屉 */}
            <div className="detail-drawer">
                {/* 头部 */}
                <div className="detail-drawer-header">
                    <div className="detail-drawer-title">
                        <span
                            className="detail-status-dot"
                            style={{ background: cfg.color }}
                        />
                        <span>{cfg.label}</span>
                    </div>
                    <button className="detail-close-btn" onClick={onClose}>
                        &#10005;
                    </button>
                </div>

                {/* 问题 */}
                <div className="detail-question">{node.question}</div>

                {/* 深入探索按钮（仅对 ended 状态显示） */}
                {isEnded && (
                    <div className="detail-explore-section">
                        <button
                            className={`detail-explore-btn ${isExploring ? 'loading' : ''}`}
                            onClick={handleExplore}
                            disabled={isExploring || !canExplore}
                            title={canExplore ? '深入探索' : '任务完成后才能深入探索'}
                        >
                            {isExploring ? (
                                <>
                                    <span className="detail-explore-spinner" />
                                    搜索中...
                                </>
                            ) : (
                                '深入探索'
                            )}
                        </button>
                        {exploreError && (
                            <div className="detail-explore-error">{exploreError}</div>
                        )}
                    </div>
                )}

                {/* 内容区 */}
                <div className="detail-body">
                    {/* 结论 */}
                    {node.conclusion && (
                        <div className="detail-section">
                            <h4 className="detail-section-title">结论</h4>
                            <div className="detail-section-content">
                                {node.conclusion}
                            </div>
                        </div>
                    )}

                    {/* 知识缺口 */}
                    {node.knowledge_gap && node.gap_description && (
                        <div className="detail-section gap-section">
                            <h4 className="detail-section-title">知识缺口</h4>
                            <div className="detail-section-content">
                                {node.gap_description}
                            </div>
                        </div>
                    )}

                    {/* 信息来源 */}
                    {node.sources && node.sources.length > 0 && (
                        <div className="detail-section">
                            <h4 className="detail-section-title">
                                信息来源 ({node.sources.length})
                            </h4>
                            <div className="detail-sources">
                                {node.sources.map((src, i) => {
                                    const isExpanded = expandedSources.has(i);
                                    const snippet = src.snippet || '';
                                    const preview = snippet.length > 100
                                        ? snippet.slice(0, 100) + '...'
                                        : snippet;
                                    const hasMore = snippet.length > 100;

                                    return (
                                        <div key={i} className="detail-source-item">
                                            <div className="detail-source-title">
                                                [{i + 1}] {src.title}
                                            </div>
                                            {src.url && (
                                                <a
                                                    href={src.url}
                                                    target="_blank"
                                                    rel="noopener noreferrer"
                                                    className="detail-source-url"
                                                >
                                                    {src.url}
                                                </a>
                                            )}
                                            {snippet && (
                                                <div className="detail-source-snippet">
                                                    {isExpanded ? snippet : preview}
                                                </div>
                                            )}
                                            {(hasMore || isExpanded) && (
                                                <button
                                                    className="detail-source-toggle"
                                                    onClick={() => {
                                                        setExpandedSources(prev => {
                                                            const next = new Set(prev);
                                                            if (next.has(i)) {
                                                                next.delete(i);
                                                            } else {
                                                                next.add(i);
                                                            }
                                                            return next;
                                                        });
                                                    }}
                                                >
                                                    {isExpanded ? '收起' : '展开'}
                                                </button>
                                            )}
                                        </div>
                                    );
                                })}
                            </div>
                        </div>
                    )}

                    {/* 无内容提示 */}
                    {!node.conclusion && (!node.sources || node.sources.length === 0) && (
                        <div className="detail-empty">
                            该节点暂无详细分析结果
                        </div>
                    )}
                </div>

                {/* 节点导航：父节点 / 子节点 */}
                {(parentNode || childNodes.length > 0) && (
                    <div className="detail-nav">
                        {parentNode ? (
                            <div className="detail-nav-group">
                                <button
                                    className="detail-nav-btn"
                                    type="button"
                                    onClick={() => onNodeSelect(parentNode.id)}
                                >
                                    ↑ 父节点
                                </button>
                            </div>
                        ) : (
                            <div className="detail-nav-group" />
                        )}
                        {childNodes.length === 1 && (
                            <div className="detail-nav-group">
                                <button
                                    className="detail-nav-btn"
                                    type="button"
                                    onClick={() => onNodeSelect(childNodes[0].id)}
                                >
                                    ↓ {childNodes[0].edge_label || (childNodes[0].question?.slice(0, 20) + (childNodes[0].question?.length > 20 ? '...' : ''))}
                                </button>
                            </div>
                        )}
                        {childNodes.length > 1 && (
                            <div className="detail-nav-group">
                                <label className="detail-nav-label" htmlFor="child-node-select">子节点：</label>
                                <select
                                    id="child-node-select"
                                    key={node.id}
                                    className="detail-nav-select"
                                    defaultValue=""
                                    onChange={(e) => {
                                        const selectedId = e.target.value;
                                        if (selectedId) {
                                            onNodeSelect(selectedId);
                                        }
                                    }}
                                >
                                    <option value="" disabled>选择子节点</option>
                                    {childNodes.map(child => {
                                        const label = child.edge_label || (child.question?.slice(0, 20) + (child.question?.length > 20 ? '...' : ''));
                                        return (
                                            <option key={child.id} value={child.id}>
                                                {label}
                                            </option>
                                        );
                                    })}
                                </select>
                            </div>
                        )}
                    </div>
                )}
            </div>
        </>
    );
}
