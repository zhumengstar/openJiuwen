import React, { useState } from 'react';

const STATUS_LABEL = {
    pending: '等待中',
    searching: '搜索中...',
    analyzing: '分析中...',
    completed: '结论明确',
    inconclusive: '结论待完善',
    ended: '未深入',
};

export default function ChainNodeCard({ node }) {
    const [expanded, setExpanded] = useState(false);

    const toggle = () => setExpanded((v) => !v);

    return (
        <div
            className={`chain-node ${expanded ? 'expanded' : ''}`}
            onClick={toggle}
            role="button"
            tabIndex={0}
            onKeyDown={(e) => e.key === 'Enter' && toggle()}
        >
            {/* 头部：状态 + 问题 + 标签 */}
            <div className="chain-node-header">
                <span className={`chain-node-status status-${node.status}`} />
                <span className="chain-node-question">{node.question}</span>
                {node.status === 'completed' && (
                    <span className="chain-node-badge badge-completed">结论明确</span>
                )}
                {node.status === 'inconclusive' && (
                    <span className="chain-node-badge badge-inconclusive">结论待完善</span>
                )}
            </div>

            {/* 状态标签 */}
            <div style={{ fontSize: '11px', color: 'var(--text-secondary)' }}>
                {STATUS_LABEL[node.status] || node.status}
            </div>

            {/* 展开内容：结论 */}
            {node.conclusion && (
                <div className="chain-node-conclusion">
                    <strong>结论：</strong>{node.conclusion}
                </div>
            )}

            {/* 知识缺口标注 */}
            {node.knowledge_gap && node.gap_description && (
                <div className="gap-mark">
                    <strong>⚠ 知识缺口：</strong>{node.gap_description}
                </div>
            )}

            {/* 展开内容：来源 */}
            {node.sources && node.sources.length > 0 && (
                <div className="chain-node-sources">
                    <div style={{
                        fontSize: '12px',
                        fontWeight: 600,
                        marginBottom: '6px',
                        color: 'var(--text-secondary)',
                    }}>
                        信息来源 ({node.sources.length})
                    </div>
                    {node.sources.map((src, i) => (
                        <div className="source-item" key={i}>
                            <span style={{ color: 'var(--text-secondary)' }}>[{i + 1}]</span>
                            <div>
                                <div style={{ fontWeight: 500 }}>{src.title}</div>
                                {src.url && (
                                    <a href={src.url} target="_blank" rel="noopener noreferrer"
                                        onClick={(e) => e.stopPropagation()}>
                                        {src.url.length > 60 ? src.url.slice(0, 60) + '...' : src.url}
                                    </a>
                                )}
                                {src.snippet && (
                                    <div style={{ color: 'var(--text-secondary)', marginTop: '2px' }}>
                                        {src.snippet}
                                    </div>
                                )}
                            </div>
                        </div>
                    ))}
                </div>
            )}
        </div>
    );
}