import React, { useState, useCallback } from 'react';
import ReactMarkdown from 'react-markdown';
import { downloadBlob, safeFilename } from '../utils/download';

const EXPORT_FORMATS = [
    { key: 'md', label: 'Markdown (.md)', desc: '纯文本格式' },
    { key: 'html', label: 'HTML (.html)', desc: '网页格式' },
    { key: 'pdf', label: 'PDF (.pdf)', desc: '需要 weasyprint' },
    { key: 'docx', label: 'Word (.docx)', desc: '需要 python-docx' },
];

// 正文已有章节时不重复展示独立字段卡片，标题规则与后端导出器一致
function hasMarkdownSection(content, sectionTitle) {
    const pattern = new RegExp(
        '^\\s*#{1,6}\\s+'
        + '(?:(?:\\d+|[一二三四五六七八九十]+)[.、]\\s*)?'
        + '(?:\\*\\*)?' + sectionTitle + '(?:\\*\\*)?\\s*$',
        'm',
    );
    return pattern.test(content || '');
}

export default function ResearchReport({ report, nodes }) {
    const [showMenu, setShowMenu] = useState(false);
    const [exportingFormat, setExportingFormat] = useState(null);
    const [exportError, setExportError] = useState('');

    // 后端生成完整报告时的回退生成逻辑 — 按分类组织专题章节 + 问答附录
    const generateFallbackMd = () => {
        const completed = nodes.filter(n => n.status === 'completed' && !n.is_root && !n.is_end);
        const inconclusive = nodes.filter(n => n.status === 'inconclusive' && !n.is_root && !n.is_end);

        // 按分类分组
        const groupByCategory = (arr) => {
            const groups = {};
            arr.forEach(n => {
                const cat = n.edge_label || '综合分析';
                if (!groups[cat]) groups[cat] = [];
                groups[cat].push(n);
            });
            return groups;
        };
        const catCompleted = groupByCategory(completed);
        const catInconclusive = groupByCategory(inconclusive);

        const reportTitle = report.title || `${report.topic} 深度分析报告`;
        let md = `# ${reportTitle}\n\n`;
        md += `## 研究摘要\n\n`;
        md += `本研究围绕"${report.topic}"展开深度探索，共分析 ${report.total_nodes} 个子问题，其中 ${report.conclusive_count} 个结论明确，${report.inconclusive_count} 个有待进一步完善。\n\n`;

        // 核心发现
        if (completed.length > 0) {
            md += `## 核心发现\n\n`;
            completed.slice(0, 5).forEach((n, i) => {
                const brief = n.conclusion?.length > 100 ? n.conclusion.slice(0, 100) + '...' : (n.conclusion || '');
                md += `${i + 1}. **${brief}** （置信度：中）\n`;
            });
            md += '\n';
        }

        // 专题分析（按分类综合）
        if (Object.keys(catCompleted).length > 0) {
            md += `## 专题分析\n\n`;
            Object.entries(catCompleted).forEach(([cat, group]) => {
                md += `### ${cat}\n\n`;
                group.forEach(n => {
                    if (n.conclusion) {
                        md += `${n.conclusion}\n\n`;
                    }
                });
            });
        }

        // 知识缺口
        if (inconclusive.length > 0) {
            md += `## 知识缺口与待完善方向\n\n`;
            Object.entries(catInconclusive).forEach(([cat, group]) => {
                md += `**${cat}**：\n`;
                group.forEach(n => {
                    md += `- ${n.question}`;
                    if (n.gap_description) {
                        md += ` （缺口：${n.gap_description}）`;
                    }
                    md += '\n';
                });
                md += '\n';
            });
        }

        // 建议与展望
        md += `## 建议与展望\n\n`;
        md += '基于以上研究结论，建议进一步深入探索上述知识缺口领域，并关注相关领域的最新动态与数据更新。\n\n';

        // 附录：问答详情
        md += `## 附录：问答详情\n\n`;
        if (completed.length > 0) {
            md += `### 已确认结论\n\n`;
            completed.forEach((n, i) => {
                md += `**${i + 1}. ${n.question}**\n\n`;
                md += `${n.conclusion || ''}\n\n`;
            });
        }
        if (inconclusive.length > 0) {
            md += `### 待进一步研究\n\n`;
            inconclusive.forEach((n, i) => {
                md += `**${i + 1}. ${n.question}**\n\n`;
                md += `${n.conclusion || '暂无结论'}\n\n`;
            });
        }

        // 参考文献（fallback 模式下由前端统一渲染进 markdown，使用 [N] title (url) 格式）
        if (report.references && report.references.length > 0) {
            md += `## 参考文献\n\n`;
            report.references.forEach((ref, i) => {
                const title = ref.title || ref.url || '';
                const url = ref.url || '';
                md += `[${i + 1}] ${title} (${url})\n`;
            });
            md += '\n';
        }

        return md;
    };

    const hasGeneratedContent = !!report.content?.trim();

    // 最终兜底：若 LLM 输出的 H1 仍是来源标题，强制替换为 report.title
    const sanitizeReportContent = (content, reportTitle) => {
        if (!content) return content;

        const looksLikeSourceTitle = (text) => {
            if (!text) return false;
            if (/https?:\/\//.test(text)) return true;
            // 来源标题通用后缀：标题末尾的 “ - 平台名 / | 平台名”（2~12 字符）
            const sourceSuffixRe = /\s*[-–—|]\s*.{2,12}$/;
            if (sourceSuffixRe.test(text)) return true;
            if (text.startsWith('[PDF]') || text.startsWith('《')) return true;
            if ((text.startsWith('"') || text.startsWith('"') || text.startsWith('「')) && text.length > 20) {
                return true;
            }
            return false;
        };

        // ATX H1: # 标题
        const atxMatch = content.match(/^#\s+(.+)$/m);
        if (atxMatch) {
            const heading = atxMatch[1].trim();
            if (looksLikeSourceTitle(heading)) {
                return content.replace(/^#\s+.+$/m, `# ${reportTitle}`);
            }
            return content;
        }

        // Setext H1: 标题\n===\n
        const setextMatch = content.match(/^(.+)\n[=-]+\n/);
        if (setextMatch) {
            const heading = setextMatch[1].trim();
            if (looksLikeSourceTitle(heading)) {
                return `# ${reportTitle}\n\n` + content.replace(/^(.+)\n[=-]+\n/, '');
            }
            return content;
        }

        // 没有 H1 时注入
        return `# ${reportTitle}\n\n${content}`;
    };

    const rawContent = hasGeneratedContent ? report.content : generateFallbackMd();
    const reportTitle = report.title || `${report.topic} 深度分析报告`;
    const markdownContent = sanitizeReportContent(rawContent, reportTitle);
    const hasSummarySection = hasMarkdownSection(markdownContent, '研究摘要');
    const hasFindingsSection = hasMarkdownSection(markdownContent, '核心发现');

    const handleExport = useCallback(async (format) => {
        if (exportingFormat) return;
        setExportingFormat(format);
        setExportError('');

        const baseName = `${safeFilename(report.title || report.topic)}_研究报告`;
        const exportReport = { ...report, content: markdownContent };

        try {
            if (format === 'md') {
                downloadBlob(markdownContent, `${baseName}.md`, 'text/markdown;charset=utf-8');
            } else if (format === 'html') {
                const resp = await fetch('/api/research/export', {
                    method: 'POST',
                    headers: { 'Content-Type': 'application/json' },
                    body: JSON.stringify({ format: 'html', report: exportReport }),
                });
                const result = await resp.json();
                if (resp.ok && result.success) {
                    downloadBlob(result.content, result.filename, 'text/html;charset=utf-8');
                } else {
                    throw new Error(result.error || (resp.ok ? '导出失败' : `导出失败 (${resp.status})`));
                }
            } else {
                // pdf / docx 后端返回文件流
                const resp = await fetch('/api/research/export', {
                    method: 'POST',
                    headers: { 'Content-Type': 'application/json' },
                    body: JSON.stringify({ format, report: exportReport }),
                });
                if (!resp.ok) {
                    const err = await resp.json().catch(() => ({}));
                    throw new Error(err.error || `导出失败 (${resp.status})`);
                }
                const blob = await resp.blob();
                const disposition = resp.headers.get('Content-Disposition') || '';
                const utf8Match = disposition.match(/filename\*=UTF-8''([^;]+)/i);
                const plainMatch = disposition.match(/filename="([^"]+)"/i);
                let filename = `${baseName}.${format}`;
                try {
                    if (utf8Match) {
                        filename = decodeURIComponent(utf8Match[1]);
                    } else if (plainMatch) {
                        filename = plainMatch[1];
                    }
                } catch {
                    // 响应文件名编码异常时，使用当前报告标题回退
                }
                downloadBlob(blob, filename);
            }
        } catch (err) {
            setExportError(err.message);
        } finally {
            setExportingFormat(null);
            setShowMenu(false);
        }
    }, [exportingFormat, markdownContent, report]);

    return (
        <div className="report-panel">
            {/* 标题栏 + 导出按钮 */}
            <div className="report-header">
                <h2>研究报告</h2>
                <div className="report-export-wrap">
                    <button
                        className="report-export-btn"
                        onClick={() => setShowMenu(v => !v)}
                        disabled={!!exportingFormat}
                    >
                        {exportingFormat ? (
                            <>
                                <span className="report-export-spinner" />
                                导出中...
                            </>
                        ) : (
                            <>
                                <svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
                                    <path d="M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4" />
                                    <polyline points="7 10 12 15 17 10" />
                                    <line x1="12" y1="15" x2="12" y2="3" />
                                </svg>
                                导出报告
                            </>
                        )}
                    </button>
                    {showMenu && (
                        <div className="report-export-menu">
                            {EXPORT_FORMATS.map(fmt => (
                                <button
                                    key={fmt.key}
                                    className="report-export-item"
                                    onClick={() => handleExport(fmt.key)}
                                    disabled={!!exportingFormat}
                                >
                                    <span className="report-export-item-label">{fmt.label}</span>
                                    <span className="report-export-item-desc">{fmt.desc}</span>
                                </button>
                            ))}
                        </div>
                    )}
                </div>
            </div>

            {exportError && (
                <div className="report-export-error">导出失败：{exportError}</div>
            )}

            {/* 统计卡片 */}
            <div className="report-stats">
                <div className="report-stat">
                    <div className="report-stat-value">{report.total_nodes}</div>
                    <div className="report-stat-label">研究节点</div>
                </div>
                <div className="report-stat">
                    <div className="report-stat-value" style={{ color: 'var(--success)' }}>
                        {report.conclusive_count}
                    </div>
                    <div className="report-stat-label">结论明确</div>
                </div>
                <div className="report-stat">
                    <div className="report-stat-value" style={{ color: 'var(--warning)' }}>
                        {report.inconclusive_count}
                    </div>
                    <div className="report-stat-label">待完善</div>
                </div>
                <div className="report-stat">
                    <div className="report-stat-value" style={{ color: 'var(--primary)' }}>
                        {report.search_count || 0}
                    </div>
                    <div className="report-stat-label">搜索次数</div>
                </div>
                <div className="report-stat">
                    <div className="report-stat-value" style={{ color: 'var(--info)' }}>
                        {report.estimated_tokens
                            ? report.estimated_tokens >= 1000
                                ? `${(report.estimated_tokens / 1000).toFixed(1)}K`
                                : report.estimated_tokens
                            : 0}
                    </div>
                    <div className="report-stat-label">预估Token</div>
                </div>
            </div>

            {/* 研究摘要 */}
            {report.summary && !hasSummarySection && (
                <div className="report-summary">
                    <div className="report-summary-label">研究摘要</div>
                    <div className="report-summary-text">{report.summary}</div>
                </div>
            )}

            {/* 核心发现 */}
            {report.key_findings && report.key_findings.length > 0 && !hasFindingsSection && (
                <div className="report-findings">
                    <div className="report-findings-title">核心发现</div>
                    <div className="report-findings-grid">
                        {report.key_findings.map((kf, i) => {
                            const badgeClass =
                                kf.confidence.includes('高') ? 'high' :
                                kf.confidence.includes('低') ? 'low' : 'medium';
                            return (
                                <div key={i} className="key-finding-card">
                                    <div className={`key-finding-badge ${badgeClass}`}>{kf.confidence}</div>
                                    <div className="key-finding-text">{kf.finding}</div>
                                </div>
                            );
                        })}
                    </div>
                </div>
            )}

            {/* 报告正文 */}
            <div className="report-content">
                <ReactMarkdown>{markdownContent}</ReactMarkdown>
            </div>

        </div>
    );
}
