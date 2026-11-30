import React, { useState, useCallback, useRef, useEffect } from 'react';
import SearchInput from './components/SearchInput';
import ProblemChain from './components/ProblemChain';
import ResearchReport from './components/ResearchReport';
import TaskSidebar from './components/TaskSidebar';
import useSSE from './hooks/useSSE';

async function fetchJson(url, options) {
    const resp = await fetch(url, options);
    const data = await resp.json().catch(() => ({}));
    if (!resp.ok) {
        const detail = typeof data.detail === 'string' ? data.detail : '';
        throw new Error(data.error || detail || `请求失败 (${resp.status})`);
    }
    return data;
}

function parseJsonField(value, fallback) {
    if (!value) return fallback;
    try {
        return JSON.parse(value);
    } catch {
        return fallback;
    }
}

export default function App() {
    const [sessionId, setSessionId] = useState(null);
    const [nodes, setNodes] = useState([]);
    const [report, setReport] = useState(null);
    const [activeTaskStatus, setActiveTaskStatus] = useState(null);
    const [progressMsg, setProgressMsg] = useState('');
    const [progressStage, setProgressStage] = useState('');
    const [showTavilyModal, setShowTavilyModal] = useState(false);

    const [tasks, setTasks] = useState([]);
    const [activeTaskId, setActiveTaskId] = useState(null);
    const [sidebarCollapsed, setSidebarCollapsed] = useState(false);
    const [taskError, setTaskError] = useState('');
    const [backendDown, setBackendDown] = useState(false);
    const searchInputRef = useRef(null);

    // 每个任务独立保存视图和运行状态，避免单快照互相覆盖
    const taskByIdRef = useRef(new Map());
    const sessionTaskMapRef = useRef(new Map());
    const activeTaskIdRef = useRef(null);
    const navigationSeqRef = useRef(0);
    const tasksRequestSeqRef = useRef(0);
    const loadTaskRef = useRef(null);
    const isResearching = activeTaskStatus === 'running';

    const updateTaskCache = useCallback((taskId, updates) => {
        const existing = taskByIdRef.current.get(taskId) || {
            taskId,
            sessionId: null,
            topic: '',
            status: 'running',
            nodes: [],
            report: null,
            progressMsg: '',
            progressStage: '',
        };
        const merged = { ...existing, ...updates };
        taskByIdRef.current.set(taskId, merged);
        return merged;
    }, []);

    const applyTaskView = useCallback((task) => {
        activeTaskIdRef.current = task.taskId;
        setActiveTaskId(task.taskId);
        setSessionId(task.sessionId || null);
        setActiveTaskStatus(task.status || null);
        setNodes(task.nodes || []);
        setReport(task.report || null);
        setProgressMsg(task.progressMsg || '');
        setProgressStage(task.progressStage || '');
    }, []);

    const refreshTasks = useCallback(async () => {
        const requestSeq = ++tasksRequestSeqRef.current;
        try {
            const data = await fetchJson('/api/tasks');
            if (!Array.isArray(data)) {
                throw new Error('任务列表响应格式异常');
            }
            // 较旧列表响应不得覆盖新启动、删除或完成后的列表
            if (requestSeq === tasksRequestSeqRef.current) {
                setTasks(data);
            }
        } catch (err) {
            if (requestSeq === tasksRequestSeqRef.current) {
                setTaskError(`加载任务列表失败：${err.message}`);
            }
        }
    }, []);

    useEffect(() => {
        refreshTasks();
    }, [refreshTasks]);

    // 后端可用性探测：未连通时每 3 秒重试，恢复后自动清除提示
    useEffect(() => {
        let cancelled = false;
        let timer = null;

        const check = async () => {
            try {
                await fetchJson('/api/health');
                if (!cancelled) setBackendDown(false);
            } catch {
                if (cancelled) return;
                setBackendDown(true);
                timer = setTimeout(check, 3000);
            }
        };

        check();
        return () => {
            cancelled = true;
            if (timer) clearTimeout(timer);
        };
    }, []);

    // 合并节点更新：按 id 去重并保留 sources 等字段不被空值覆盖
    const mergeNodeUpdate = useCallback((prev, data) => {
        const existing = prev.find(n => n.id === data.id);
        if (existing && existing.sources?.length > 0 && !data.sources) {
            data = { ...data, sources: existing.sources };
        }
        const merged = existing ? { ...existing, ...data } : data;
        const filtered = prev.filter(n => n.id !== data.id);
        return [...filtered, merged];
    }, []);

    // SSE 只更新事件所属任务；当前视图匹配时才同步画布
    const handleEvent = useCallback((eventType, data, meta = {}) => {
        const eventSessionId = meta.sessionId;

        // 连接级事件不依赖任务映射，后端未启动时也能提示用户
        if (eventType === 'sse_open') {
            setTaskError(prev => (
                prev.startsWith('与研究服务连接中断') ? '' : prev
            ));
            return;
        }
        if (eventType === 'sse_error') {
            setTaskError('与研究服务连接中断，正在重试…');
            return;
        }
        if (eventType === 'sse_failed') {
            const failedTaskId = sessionTaskMapRef.current.get(eventSessionId);
            if (failedTaskId) {
                updateTaskCache(failedTaskId, { status: 'failed', sessionId: null });
                sessionTaskMapRef.current.delete(eventSessionId);
                if (activeTaskIdRef.current === failedTaskId) {
                    setActiveTaskStatus('failed');
                    setSessionId(null);
                }
            }
            setTaskError('无法连接研究服务，请确认后端已启动后重试。');
            refreshTasks();
            return;
        }

        const taskId = data.task_id || sessionTaskMapRef.current.get(eventSessionId);
        if (!taskId) return;

        const cached = taskByIdRef.current.get(taskId) || { nodes: [] };
        const isCurrentTask = activeTaskIdRef.current === taskId;

        switch (eventType) {
            case 'node_update': {
                const nextNodes = mergeNodeUpdate(cached.nodes || [], data);
                updateTaskCache(taskId, { nodes: nextNodes });
                if (isCurrentTask) {
                    setNodes(prev => mergeNodeUpdate(prev, data));
                }
                break;
            }
            case 'progress':
                updateTaskCache(taskId, {
                    progressMsg: data.message,
                    progressStage: data.stage,
                });
                if (isCurrentTask) {
                    setProgressMsg(data.message);
                    setProgressStage(data.stage);
                }
                break;
            case 'report':
                updateTaskCache(taskId, { report: data });
                if (isCurrentTask) {
                    setReport(data);
                }
                break;
            case 'error':
                updateTaskCache(taskId, { progressMsg: `错误：${data.message}` });
                if (isCurrentTask) {
                    setProgressMsg(`错误：${data.message}`);
                }
                break;
            case 'done': {
                const status = data.status || 'completed';
                updateTaskCache(taskId, {
                    status,
                    sessionId: null,
                    persisted: data.persisted !== false,
                });
                sessionTaskMapRef.current.delete(eventSessionId);
                if (isCurrentTask) {
                    setActiveTaskStatus(status);
                    setSessionId(null);
                }
                if (data.persisted === false) {
                    setTaskError('任务结果保存失败，当前内容仅保留在页面缓存中。');
                }
                refreshTasks();
                break;
            }
            case 'session_not_found':
                // session 可能已在后台完成后清理，按任务 ID 回源数据库终态
                sessionTaskMapRef.current.delete(eventSessionId);
                updateTaskCache(taskId, { sessionId: null });
                if (isCurrentTask) {
                    loadTaskRef.current?.(taskId);
                } else {
                    refreshTasks();
                }
                break;
            case 'tavily_key_error':
                if (isCurrentTask) {
                    setShowTavilyModal(true);
                    setProgressMsg(data.message);
                }
                break;
        }
    }, [mergeNodeUpdate, refreshTasks, updateTaskCache]);

    const { connect, disconnect } = useSSE(handleEvent);

    useEffect(() => () => disconnect(), [disconnect]);

    // 点击任务：仅接受最后一次导航的响应，终态始终以数据库为准
    const loadTask = useCallback(async (taskId) => {
        const navigationSeq = ++navigationSeqRef.current;
        setTaskError('');
        try {
            const task = await fetchJson(`/api/tasks/${taskId}`);
            if (navigationSeq !== navigationSeqRef.current) return;

            disconnect();
            const cached = taskByIdRef.current.get(taskId) || {};
            // SSE 终态可能先于旧的数据库 running 响应到达，较新的缓存终态优先
            const cacheHasTerminal = task.status === 'running' && cached.status && cached.status !== 'running';
            const status = cacheHasTerminal ? cached.status : task.status;
            const isRunning = status === 'running';
            const useCachedView = isRunning || cacheHasTerminal;
            const dbNodes = parseJsonField(task.nodes_json, []);
            const dbReport = parseJsonField(task.report_json, null);
            const uniqueNodes = Array.from(new Map(dbNodes.map(n => [n.id, n])).values());
            const loaded = {
                taskId,
                sessionId: isRunning ? cached.sessionId || null : null,
                topic: task.topic,
                status,
                nodes: useCachedView && cached.nodes?.length ? cached.nodes : uniqueNodes,
                report: useCachedView && cached.report ? cached.report : dbReport,
                progressMsg: useCachedView
                    ? cached.progressMsg || task.progress_message || ''
                    : task.progress_message || '',
                progressStage: useCachedView ? cached.progressStage || '' : '',
            };
            taskByIdRef.current.set(taskId, loaded);
            applyTaskView(loaded);
            if (isRunning && loaded.sessionId) {
                connect(loaded.sessionId);
            } else if (isRunning) {
                setProgressMsg('任务仍在运行，实时连接不可用，请稍后刷新任务状态。');
            }
        } catch (err) {
            if (navigationSeq === navigationSeqRef.current) {
                setTaskError(`加载任务失败：${err.message}`);
            }
        }
    }, [applyTaskView, connect, disconnect]);
    loadTaskRef.current = loadTask;

    // 新建研究页面不取消后台任务，任务缓存仍可通过列表恢复
    const createNewTask = useCallback(() => {
        navigationSeqRef.current += 1;
        disconnect();
        activeTaskIdRef.current = null;
        setActiveTaskId(null);
        setSessionId(null);
        setActiveTaskStatus(null);
        setNodes([]);
        setReport(null);
        setProgressMsg('');
        setProgressStage('');
        setTaskError('');
    }, [disconnect]);

    const handleDeleteTask = useCallback(async (taskId) => {
        setTaskError('');
        tasksRequestSeqRef.current += 1;
        try {
            await fetchJson(`/api/tasks/${taskId}`, { method: 'DELETE' });
            // 删除完成后再次使删除期间发起的旧列表快照失效
            tasksRequestSeqRef.current += 1;
            setTasks(prev => prev.filter(t => t.id !== taskId));
            const cached = taskByIdRef.current.get(taskId);
            if (cached?.sessionId) {
                sessionTaskMapRef.current.delete(cached.sessionId);
            }
            taskByIdRef.current.delete(taskId);
            if (activeTaskIdRef.current === taskId) {
                createNewTask();
            }
        } catch (err) {
            setTaskError(`删除任务失败：${err.message}`);
        }
    }, [createNewTask]);

    // 深入探索按请求时的 taskId 更新，避免响应到达后写入其他任务
    const updateNode = useCallback((taskId, updatedNode) => {
        if (!taskId) return;
        const cached = taskByIdRef.current.get(taskId) || { nodes: [] };
        const nextNodes = mergeNodeUpdate(cached.nodes || [], updatedNode);
        updateTaskCache(taskId, { nodes: nextNodes });
        if (activeTaskIdRef.current === taskId) {
            setNodes(prev => mergeNodeUpdate(prev, updatedNode));
        }
    }, [mergeNodeUpdate, updateTaskCache]);

    const startResearch = async (topic, config) => {
        const navigationSeq = ++navigationSeqRef.current;
        disconnect();
        activeTaskIdRef.current = null;
        setActiveTaskId(null);
        setSessionId(null);
        setActiveTaskStatus('running');
        setNodes([]);
        setReport(null);
        setProgressMsg('正在启动研究...');
        setProgressStage('');
        setTaskError('');

        try {
            const data = await fetchJson('/api/research/start', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({
                    topic,
                    max_depth: config.max_depth,
                    max_iterations: config.max_iterations,
                    search_scope: config.search_scope,
                }),
            });
            if (!data.session_id || !data.task_id) {
                throw new Error('启动接口未返回有效任务标识');
            }

            const newTask = {
                taskId: data.task_id,
                sessionId: data.session_id,
                topic,
                status: 'running',
                nodes: [],
                report: null,
                progressMsg: '研究任务已启动',
                progressStage: 'init',
            };
            taskByIdRef.current.set(data.task_id, newTask);
            sessionTaskMapRef.current.set(data.session_id, data.task_id);

            // 用户在启动期间已切换页面时，仅登记后台任务，不抢占当前连接
            if (navigationSeq === navigationSeqRef.current) {
                applyTaskView(newTask);
                connect(data.session_id);
            }
            refreshTasks();
        } catch (err) {
            if (navigationSeq === navigationSeqRef.current) {
                setActiveTaskStatus(null);
                setProgressMsg('');
                setTaskError(`启动失败：${err.message}`);
            }
        }
    };

    return (
        <div className="app-layout">
            <TaskSidebar
                tasks={tasks}
                activeTaskId={activeTaskId}
                collapsed={sidebarCollapsed}
                onToggle={() => setSidebarCollapsed(!sidebarCollapsed)}
                onSelectTask={loadTask}
                onNewTask={createNewTask}
                onDeleteTask={handleDeleteTask}
                error={taskError}
            />

            <main className={`main-content ${sidebarCollapsed ? 'expanded' : ''}`}>
                <header className="app-header">
                    <h1>深度研究 — 问题链</h1>
                    <p>基于 openJiuwen 的多步推理·实时搜索·知识缺口识别</p>
                </header>

                {backendDown && (
                    <div className="backend-alert" role="alert">
                        后端服务未连接（127.0.0.1:8000），请先启动后端；连接恢复后会自动刷新。
                    </div>
                )}

                <SearchInput
                    ref={searchInputRef}
                    onSubmit={startResearch}
                    disabled={isResearching}
                />

                {isResearching && (
                    <div className="progress-bar-container">
                        <div
                            className="progress-bar-fill"
                            style={{
                                width: progressStage === 'report'
                                    ? '100%'
                                    : progressStage === 'complete'
                                        ? '90%'
                                        : `${Math.min(nodes.length * 15, 80)}%`,
                            }}
                        />
                        <div className="progress-text">{progressMsg}</div>
                    </div>
                )}

                <ProblemChain
                    nodes={nodes}
                    taskId={activeTaskId}
                    taskStatus={activeTaskStatus}
                    onNodeUpdate={updateNode}
                />

                {report && <ResearchReport report={report} nodes={nodes} />}

                {showTavilyModal && (
                    <div className="modal-overlay" onClick={() => setShowTavilyModal(false)}>
                        <div className="modal-content" onClick={(e) => e.stopPropagation()}>
                            <div className="modal-title">Tavily API Key 异常</div>
                            <div className="modal-body">
                                Tavily API Key 已连续出错 5 次，请检查配置。
                                <br />
                                当前将使用其他搜索引擎继续完成研究。
                            </div>
                            <div className="modal-actions">
                                <button
                                    className="modal-btn-secondary"
                                    onClick={() => setShowTavilyModal(false)}
                                >
                                    继续搜索
                                </button>
                                <button
                                    className="modal-btn-primary"
                                    onClick={() => {
                                        setShowTavilyModal(false);
                                        searchInputRef.current?.expand();
                                    }}
                                >
                                    修改配置
                                </button>
                            </div>
                        </div>
                    </div>
                )}
            </main>
        </div>
    );
}
