import React, { useState, useMemo } from 'react';

// 内联 SVG 图标组件
function SearchIcon({ size = 16 }) {
    return (
        <svg width={size} height={size} viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
            <circle cx="11" cy="11" r="8" />
            <path d="m21 21-4.3-4.3" />
        </svg>
    );
}

function PanelLeftIcon({ size = 16 }) {
    return (
        <svg width={size} height={size} viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
            <rect width="18" height="18" x="3" y="3" rx="2" />
            <path d="M9 3v18" />
        </svg>
    );
}

function PlusIcon({ size = 16 }) {
    return (
        <svg width={size} height={size} viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
            <path d="M5 12h14" />
            <path d="M12 5v14" />
        </svg>
    );
}

function CloseIcon({ size = 14 }) {
    return (
        <svg width={size} height={size} viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
            <path d="M18 6 6 18" />
            <path d="m6 6 12 12" />
        </svg>
    );
}

function TrashIcon({ size = 14 }) {
    return (
        <svg width={size} height={size} viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
            <path d="M3 6h18" />
            <path d="M19 6v14c0 1-1 2-2 2H7c-1 0-2-1-2-2V6" />
            <path d="M8 6V4c0-1 1-2 2-2h4c1 0 2 1 2 2v2" />
        </svg>
    );
}

/**
 * 解析时间字符串（兼容 SQLite UTC 格式和 ISO 本地时间格式）
 * @param {string} dateStr
 * @returns {Date}
 */
function parseTime(dateStr) {
    if (!dateStr) return new Date();
    // SQLite CURRENT_TIMESTAMP 格式: "YYYY-MM-DD HH:MM:SS" 为 UTC 时间
    if (/^\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}$/.test(dateStr)) {
        return new Date(dateStr.replace(' ', 'T') + 'Z');
    }
    // ISO 格式本地时间: "YYYY-MM-DDTHH:MM:SS..."
    return new Date(dateStr);
}

/**
 * 格式化相对时间
 * @param {string} dateStr
 * @returns {string}
 */
function formatRelativeTime(dateStr) {
    const date = parseTime(dateStr);
    const now = new Date();
    const diffMs = now - date;
    const diffDays = Math.floor(diffMs / (1000 * 60 * 60 * 24));

    if (diffDays === 0) {
        const diffHours = Math.floor(diffMs / (1000 * 60 * 60));
        if (diffHours === 0) {
            const diffMins = Math.floor(diffMs / (1000 * 60));
            return diffMins <= 1 ? '刚刚' : `${diffMins}分钟前`;
        }
        return `${diffHours}小时前`;
    }
    if (diffDays === 1) return '昨天';
    if (diffDays < 7) return `${diffDays}天前`;
    if (diffDays < 30) return `${Math.floor(diffDays / 7)}周前`;
    return date.toLocaleDateString();
}

/**
 * 按时间分组任务
 * @param {Array} tasks
 * @returns {Array<{label: string, tasks: Array}>}
 */
function groupTasksByTime(tasks) {
    const groups = [];
    const today = [];
    const yesterday = [];
    const week = [];
    const earlier = [];

    const now = new Date();
    const todayStart = new Date(now.getFullYear(), now.getMonth(), now.getDate());
    const yesterdayStart = new Date(todayStart - 86400000);
    const weekStart = new Date(todayStart - 86400000 * 7);

    tasks.forEach(task => {
        const d = parseTime(task.created_at);
        if (d >= todayStart) {
            today.push(task);
        } else if (d >= yesterdayStart) {
            yesterday.push(task);
        } else if (d >= weekStart) {
            week.push(task);
        } else {
            earlier.push(task);
        }
    });

    if (today.length) groups.push({ label: '今天', tasks: today });
    if (yesterday.length) groups.push({ label: '昨天', tasks: yesterday });
    if (week.length) groups.push({ label: '最近7天', tasks: week });
    if (earlier.length) groups.push({ label: '更早', tasks: earlier });

    return groups;
}

/**
 * 任务侧边栏 —— 可折叠的任务列表（参考主流 AI 对话产品风格）
 */
export default function TaskSidebar({
    tasks,
    activeTaskId,
    collapsed,
    onToggle,
    onSelectTask,
    onNewTask,
    onDeleteTask,
    error,
}) {
    const [searchQuery, setSearchQuery] = useState('');
    const [showSearch, setShowSearch] = useState(false);

    // 过滤任务
    const filteredTasks = useMemo(() => {
        if (!searchQuery.trim()) return tasks;
        const q = searchQuery.toLowerCase();
        return tasks.filter(t => t.topic.toLowerCase().includes(q));
    }, [tasks, searchQuery]);

    const groupedTasks = useMemo(() => groupTasksByTime(filteredTasks), [filteredTasks]);

    return (
        <aside className={`sidebar ${collapsed ? 'collapsed' : ''}`}>
            <div className="sidebar-header">
                {!collapsed && <span className="sidebar-title">研究任务</span>}
                <div className="sidebar-header-actions">
                    {!collapsed && (
                        <button
                            className="sidebar-icon-btn"
                            onClick={() => setShowSearch(!showSearch)}
                            title="搜索历史"
                        >
                            <SearchIcon size={16} />
                        </button>
                    )}
                    <button
                        className="sidebar-icon-btn"
                        onClick={onToggle}
                        title={collapsed ? '展开' : '折叠'}
                    >
                        <PanelLeftIcon size={16} />
                    </button>
                </div>
            </div>

            {!collapsed && (
                <>
                    {/* 搜索框 */}
                    {showSearch && (
                        <div className="sidebar-search">
                            <SearchIcon size={14} />
                            <input
                                type="text"
                                placeholder="搜索历史话题..."
                                value={searchQuery}
                                onChange={e => setSearchQuery(e.target.value)}
                                autoFocus
                            />
                            {searchQuery && (
                                <button
                                    className="sidebar-search-clear"
                                    onClick={() => setSearchQuery('')}
                                >
                                    <CloseIcon size={12} />
                                </button>
                            )}
                        </div>
                    )}

                    {/* 新建研究 */}
                    <div className="sidebar-actions">
                        <button className="new-task-btn" onClick={onNewTask}>
                            <PlusIcon size={16} />
                            <span>新建研究</span>
                        </button>
                    </div>

                    {/* 任务列表 */}
                    {error && (
                        <div className="task-error" role="alert">{error}</div>
                    )}
                    <div className="task-list">
                        {filteredTasks.length === 0 && (
                            <div className="task-empty">
                                {searchQuery ? '未找到匹配的任务' : '暂无历史任务'}
                            </div>
                        )}

                        {groupedTasks.map(group => (
                            <div key={group.label} className="task-group">
                                <div className="task-group-label">{group.label}</div>
                                {group.tasks.map(task => (
                                    <div
                                        key={task.id}
                                        className={`task-item ${task.id === activeTaskId ? 'active' : ''}`}
                                        onClick={() => onSelectTask(task.id)}
                                    >
                                        <div className="task-topic">{task.topic}</div>
                                        <div className="task-meta">
                                            <span className={`status-badge status-${task.status}`}>
                                                {task.status === 'running' && '运行中'}
                                                {task.status === 'completed' && '已完成'}
                                                {task.status === 'failed' && '失败'}
                                                {task.status === 'cancelled' && '已取消'}
                                            </span>
                                            <span className="task-time">
                                                {formatRelativeTime(task.created_at)}
                                            </span>
                                        </div>
                                        <button
                                            className="task-delete-btn"
                                            title="删除任务"
                                            onClick={(e) => {
                                                e.stopPropagation();
                                                onDeleteTask(task.id);
                                            }}
                                        >
                                            <TrashIcon size={14} />
                                        </button>
                                    </div>
                                ))}
                            </div>
                        ))}
                    </div>
                </>
            )}
        </aside>
    );
}
