import React, { useState, useEffect, useCallback, forwardRef, useImperativeHandle } from 'react';

const SEARCH_SCOPE_OPTIONS = [
    { value: 'web', label: '全网搜索' },
    { value: 'academic', label: '学术搜索' },
    { value: 'news', label: '新闻搜索' },
];

const DEFAULT_LOCAL_CONFIG = {
    max_depth: 3,
    max_iterations: 10,
    max_sub_questions: 4,
    search_results_per_query: 8,
    max_concurrent_searches: 6,
    max_concurrent_analyses: 6,
    max_search_count: 50,
    max_gap_nodes: 4,
    llm_model: '',
    llm_base_url: '',
    llm_temperature: 0.3,
    search_scope: 'web',
};

const SearchInput = forwardRef(function SearchInput({ onSubmit, disabled }, ref) {
    const [topic, setTopic] = useState('');
    const [expanded, setExpanded] = useState(false);
    const [serverConfig, setServerConfig] = useState(null);
    const [localConfig, setLocalConfig] = useState(DEFAULT_LOCAL_CONFIG);
    const [hasChanges, setHasChanges] = useState(false);
    const [saveStatus, setSaveStatus] = useState('');
    const [keyStatus, setKeyStatus] = useState({ llm_api_key: false, tavily_api_key: false });
    const [tavilyUsage, setTavilyUsage] = useState({ used: 0, limit: 0, remaining: 0, loading: false, error: '' });

    useImperativeHandle(ref, () => ({
        expand: () => setExpanded(true),
    }));

    // 查询 Tavily 额度使用情况
    const loadTavilyUsage = useCallback(async () => {
        setTavilyUsage(prev => ({ ...prev, loading: true, error: '' }));
        try {
            const resp = await fetch('/api/tavily/usage');
            const data = await resp.json();
            if (!resp.ok) {
                throw new Error(data.error || '查询 Tavily 额度失败');
            }
            setTavilyUsage({ ...data, loading: false, error: '' });
        } catch (err) {
            setTavilyUsage(prev => ({ ...prev, loading: false, error: err.message }));
        }
    }, []);

    // 加载后端配置默认值
    useEffect(() => {
        async function loadConfig() {
            try {
                const resp = await fetch('/api/config');
                if (resp.ok) {
                    const data = await resp.json();
                    setServerConfig(data);
                    const llmConfigured = typeof data.LLM_API_KEY === 'string' && data.LLM_API_KEY.includes('已配置');
                    const tavilyConfigured = typeof data.TAVILY_API_KEY === 'string' && data.TAVILY_API_KEY.includes('已配置');
                    setKeyStatus({ llm_api_key: llmConfigured, tavily_api_key: tavilyConfigured });
                    setLocalConfig({
                        max_depth: data.MAX_DEPTH || 3,
                        max_iterations: data.MAX_ITERATIONS || 10,
                        max_sub_questions: data.MAX_SUB_QUESTIONS || 4,
                        search_results_per_query: data.SEARCH_RESULTS_PER_QUERY || 5,
                        max_concurrent_searches: data.MAX_CONCURRENT_SEARCHES || 6,
                        max_concurrent_analyses: data.MAX_CONCURRENT_ANALYSES || 6,
                        max_search_count: data.MAX_SEARCH_COUNT || 50,
                        max_gap_nodes: data.MAX_GAP_NODES || 4,
                        llm_model: data.LLM_MODEL || '',
                        llm_base_url: data.LLM_BASE_URL || '',
                        llm_temperature: data.LLM_TEMPERATURE !== undefined ? data.LLM_TEMPERATURE : 0.3,
                        search_scope: DEFAULT_LOCAL_CONFIG.search_scope,
                    });
                    // 配置加载完成后查询 Tavily 额度
                    loadTavilyUsage();
                }
            } catch (err) {
                console.warn('加载配置失败:', err);
            }
        }
        loadConfig();
    }, [loadTavilyUsage]);

    const updateField = useCallback((key, value) => {
        setLocalConfig(prev => ({ ...prev, [key]: value }));
        setHasChanges(true);
        setSaveStatus('');
    }, []);

    const handleApplyConfig = useCallback(async () => {
        setSaveStatus('saving');
        try {
            const hotUpdateKeys = [
                'max_depth',
                'max_iterations',
                'max_sub_questions',
                'search_results_per_query',
                'max_concurrent_searches',
                'max_concurrent_analyses',
                'max_search_count',
                'max_gap_nodes',
                'llm_model',
                'llm_base_url',
                'llm_temperature',
            ];
            const payload = {};
            for (const key of hotUpdateKeys) {
                payload[key.toUpperCase()] = localConfig[key];
            }
            const resp = await fetch('/api/config/update', {
                method: 'PUT',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify(payload),
            });
            if (resp.ok) {
                const data = await resp.json();
                if (data.updated) {
                    setServerConfig(prev => ({ ...prev, ...data.updated }));
                }
                setHasChanges(false);
                setSaveStatus('saved');
                setTimeout(() => setSaveStatus(''), 2000);
            } else {
                setSaveStatus('error');
            }
        } catch (err) {
            console.error('更新配置失败:', err);
            setSaveStatus('error');
        }
    }, [localConfig]);

    const handleResetConfig = useCallback(() => {
        if (serverConfig) {
            const llmConfigured = typeof serverConfig.LLM_API_KEY === 'string' && serverConfig.LLM_API_KEY.includes('已配置');
            const tavilyConfigured = typeof serverConfig.TAVILY_API_KEY === 'string' && serverConfig.TAVILY_API_KEY.includes('已配置');
            setKeyStatus({ llm_api_key: llmConfigured, tavily_api_key: tavilyConfigured });
            setLocalConfig({
                max_depth: serverConfig.MAX_DEPTH || 3,
                max_iterations: serverConfig.MAX_ITERATIONS || 10,
                max_sub_questions: serverConfig.MAX_SUB_QUESTIONS || 4,
                search_results_per_query: serverConfig.SEARCH_RESULTS_PER_QUERY || 5,
                max_concurrent_searches: serverConfig.MAX_CONCURRENT_SEARCHES || 6,
                max_concurrent_analyses: serverConfig.MAX_CONCURRENT_ANALYSES || 6,
                max_search_count: serverConfig.MAX_SEARCH_COUNT || 50,
                max_gap_nodes: serverConfig.MAX_GAP_NODES || 4,
                llm_model: serverConfig.LLM_MODEL || '',
                llm_base_url: serverConfig.LLM_BASE_URL || '',
                llm_temperature: serverConfig.LLM_TEMPERATURE !== undefined ? serverConfig.LLM_TEMPERATURE : 0.3,
                search_scope: DEFAULT_LOCAL_CONFIG.search_scope,
            });
            setHasChanges(false);
            setSaveStatus('');
        }
    }, [serverConfig]);

    const handleReloadFromEnv = useCallback(async () => {
        try {
            const resp = await fetch('/api/config/reload', { method: 'POST' });
            if (resp.ok) {
                const data = await resp.json();
                setServerConfig(data);
                const llmConfigured = typeof data.LLM_API_KEY === 'string' && data.LLM_API_KEY.includes('已配置');
                const tavilyConfigured = typeof data.TAVILY_API_KEY === 'string' && data.TAVILY_API_KEY.includes('已配置');
                setKeyStatus({ llm_api_key: llmConfigured, tavily_api_key: tavilyConfigured });
                setLocalConfig({
                    max_depth: data.MAX_DEPTH || 3,
                    max_iterations: data.MAX_ITERATIONS || 10,
                    max_sub_questions: data.MAX_SUB_QUESTIONS || 4,
                    search_results_per_query: data.SEARCH_RESULTS_PER_QUERY || 5,
                    max_concurrent_searches: data.MAX_CONCURRENT_SEARCHES || 6,
                    max_concurrent_analyses: data.MAX_CONCURRENT_ANALYSES || 6,
                    max_search_count: data.MAX_SEARCH_COUNT || 50,
                    max_gap_nodes: data.MAX_GAP_NODES || 4,
                    llm_model: data.LLM_MODEL || '',
                    llm_base_url: data.LLM_BASE_URL || '',
                    llm_temperature: data.LLM_TEMPERATURE !== undefined ? data.LLM_TEMPERATURE : 0.3,
                    search_scope: DEFAULT_LOCAL_CONFIG.search_scope,
                });
                setHasChanges(false);
                setSaveStatus('');
            }
        } catch (err) {
            console.error('重载配置失败:', err);
        }
    }, []);

    const handleSubmit = (e) => {
        e.preventDefault();
        if (topic.trim() && !disabled) {
            onSubmit(topic.trim(), localConfig);
        }
    };

    const Slider = ({ label, value, min, max, step, desc, keyName }) => (
        <div className="config-field">
            <div className="config-field-header">
                <label>{label}</label>
                <span className="config-field-value">{value}</span>
            </div>
            <input
                type="range"
                min={min}
                max={max}
                step={step || 1}
                value={value}
                onChange={(e) => updateField(keyName, parseFloat(e.target.value))}
                disabled={disabled}
                className="config-slider"
            />
            <div className="config-field-desc">{desc}</div>
        </div>
    );

    return (
        <div className="search-section">
            {/* 搜索行 */}
            <div className="search-row">
                <form className="search-form" onSubmit={handleSubmit}>
                    <div className="search-input-wrap">
                        <input
                            className="search-input"
                            type="text"
                            placeholder="输入你想深度研究的话题，例如：某大模型公司原本计划收购一家 AI 编程工具公司，结果被另一家科技公司抢先，这事到底怎么回事？"
                            value={topic}
                            onChange={(e) => setTopic(e.target.value)}
                            disabled={disabled}
                        />
                        {topic && !disabled && (
                            <button
                                className="search-clear-btn"
                                type="button"
                                onClick={() => setTopic('')}
                                title="清除内容"
                            >
                                <svg width="12" height="12" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2.5" strokeLinecap="round">
                                    <line x1="16" y1="8" x2="8" y2="16" />
                                    <line x1="8" y1="8" x2="16" y2="16" />
                                </svg>
                            </button>
                        )}
                    </div>
                    <button className="search-btn" type="submit" disabled={disabled || !topic.trim()}>
                        {disabled ? '研究中...' : '开始深度研究'}
                    </button>
                </form>
                <button
                    className={`config-toggle-btn ${expanded ? 'active' : ''}`}
                    type="button"
                    onClick={() => setExpanded(!expanded)}
                    title="研究配置"
                    disabled={disabled}
                >
                    <svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round">
                        <circle cx="12" cy="12" r="3" />
                        <path d="M19.4 15a1.65 1.65 0 0 0 .33 1.82l.06.06a2 2 0 0 1 0 2.83 2 2 0 0 1-2.83 0l-.06-.06a1.65 1.65 0 0 0-1.82-.33 1.65 1.65 0 0 0-1 1.51V21a2 2 0 0 1-2 2 2 2 0 0 1-2-2v-.09A1.65 1.65 0 0 0 9 19.4a1.65 1.65 0 0 0-1.82.33l-.06.06a2 2 0 0 1-2.83 0 2 2 0 0 1 0-2.83l.06-.06A1.65 1.65 0 0 0 5 15.4a1.65 1.65 0 0 0-1.51-1H3a2 2 0 0 1-2-2 2 2 0 0 1 2-2h.09A1.65 1.65 0 0 0 4.6 9a1.65 1.65 0 0 0-.33-1.82l-.06-.06a2 2 0 0 1 0-2.83 2 2 0 0 1 2.83 0l.06.06A1.65 1.65 0 0 0 9 4.6a1.65 1.65 0 0 0 1 1.51V3a2 2 0 0 1 2-2 2 2 0 0 1 2 2v.09a1.65 1.65 0 0 0 1.51 1H21a2 2 0 0 1 2 2 2 2 0 0 1-2 2h-.09a1.65 1.65 0 0 0-1.51 1z" />
                    </svg>
                    <span>配置</span>
                </button>
            </div>

            {/* 配置面板 */}
            {expanded && (
                <div className="config-drawer">
                    <div className="config-drawer-inner">
                        {/* 研究策略 */}
                        <div className="config-group">
                            <div className="config-group-title">
                                <span className="config-group-icon">&#127919;</span>
                                研究策略
                            </div>
                            <div className="config-grid col-3">
                                <Slider
                                    label="研究深度"
                                    value={localConfig.max_depth}
                                    min={1}
                                    max={5}
                                    desc="问题链递归层数"
                                    keyName="max_depth"
                                />
                                <Slider
                                    label="最大迭代"
                                    value={localConfig.max_iterations}
                                    min={3}
                                    max={15}
                                    desc="搜索分析循环次数"
                                    keyName="max_iterations"
                                />
                                <Slider
                                    label="子问题数"
                                    value={localConfig.max_sub_questions}
                                    min={1}
                                    max={8}
                                    desc="每层最多拆分问题数"
                                    keyName="max_sub_questions"
                                />
                            </div>
                        </div>

                        {/* 搜索策略 */}
                        <div className="config-group">
                            <div className="config-group-title">
                                <span className="config-group-icon">&#128270;</span>
                                搜索策略
                            </div>
                            <div className="config-grid col-3">
                                <div className="config-field">
                                    <div className="config-field-header">
                                        <label>搜索范围</label>
                                    </div>
                                    <select
                                        className="config-select"
                                        value={localConfig.search_scope}
                                        onChange={(e) => updateField('search_scope', e.target.value)}
                                        disabled={disabled}
                                    >
                                        {SEARCH_SCOPE_OPTIONS.map(opt => (
                                            <option key={opt.value} value={opt.value}>{opt.label}</option>
                                        ))}
                                    </select>
                                    <div className="config-field-desc">搜索引擎来源</div>
                                </div>
                                <Slider
                                    label="结果数量"
                                    value={localConfig.search_results_per_query}
                                    min={1}
                                    max={10}
                                    desc="每次搜索返回条数"
                                    keyName="search_results_per_query"
                                />
                                <Slider
                                    label="搜索并发"
                                    value={localConfig.max_concurrent_searches}
                                    min={1}
                                    max={10}
                                    desc="并行搜索上限"
                                    keyName="max_concurrent_searches"
                                />
                            </div>
                        </div>

                        {/* 高级 */}
                        <div className="config-group">
                            <div className="config-group-title">
                                <span className="config-group-icon">&#9881;&#65039;</span>
                                高级
                            </div>
                            <div className="config-grid col-2">
                                <Slider
                                    label="分析并发"
                                    value={localConfig.max_concurrent_analyses}
                                    min={1}
                                    max={10}
                                    desc="并行分析/缺口检测上限"
                                    keyName="max_concurrent_analyses"
                                />
                                <Slider
                                    label="最大搜索次数"
                                    value={localConfig.max_search_count}
                                    min={10}
                                    max={100}
                                    desc="单任务搜索次数上限"
                                    keyName="max_search_count"
                                />
                                <Slider
                                    label="每轮追问上限"
                                    value={localConfig.max_gap_nodes}
                                    min={1}
                                    max={10}
                                    desc="每轮最多生成的新追问数（越小越收敛）"
                                    keyName="max_gap_nodes"
                                />
                            </div>
                        </div>

                        {/* 模型与密钥 */}
                        <div className="config-group">
                            <div className="config-group-title">
                                <span className="config-group-icon">&#129302;</span>
                                模型与密钥
                            </div>
                            <div className="config-field">
                                <div className="llm-config-grid">
                                    <div className="llm-config-item">
                                        <div className="config-field-header">
                                            <label>Base URL</label>
                                        </div>
                                        <input
                                            type="text"
                                            className="config-input"
                                            value={localConfig.llm_base_url}
                                            onChange={(e) => updateField('llm_base_url', e.target.value)}
                                            disabled={disabled}
                                            placeholder="__YOUR_BASE_URL__（留空使用服务端配置）"
                                        />
                                        <div className="config-field-desc">API 基础地址，兼容第三方代理</div>
                                    </div>
                                    <div className="llm-config-item">
                                        <div className="config-field-header">
                                            <label>LLM API Key</label>
                                            {keyStatus.llm_api_key && (
                                                <span className="config-field-value">已配置</span>
                                            )}
                                        </div>
                                        <div className="config-input config-input-readonly">
                                            {keyStatus.llm_api_key ? '密钥已通过 .env 配置' : '未配置'}
                                        </div>
                                        <div className="config-field-desc">敏感凭证，请通过服务端 .env 文件配置 OPENAI_API_KEY</div>
                                    </div>
                                    <div className="llm-config-item">
                                        <div className="config-field-header">
                                            <label>LLM 模型</label>
                                            <span className="config-field-value">{localConfig.llm_model}</span>
                                        </div>
                                        <input
                                            type="text"
                                            className="config-input"
                                            value={localConfig.llm_model}
                                            onChange={(e) => updateField('llm_model', e.target.value)}
                                            disabled={disabled}
                                            placeholder="__YOUR_MODEL_ID__"
                                        />
                                        <div className="config-field-desc">模型名称，由服务端 .env 的 LLM_MODEL 配置决定</div>
                                    </div>
                                    <div className="llm-config-item">
                                        <div className="config-field-header">
                                            <label>Temperature</label>
                                            <span className="config-field-value">{localConfig.llm_temperature}</span>
                                        </div>
                                        <input
                                            type="range"
                                            min={0}
                                            max={1}
                                            step={0.1}
                                            value={localConfig.llm_temperature}
                                            onChange={(e) => updateField('llm_temperature', parseFloat(e.target.value))}
                                            disabled={disabled}
                                            className="config-slider"
                                        />
                                        <div className="config-field-desc">LLM 温度参数（0-1）</div>
                                    </div>
                                </div>
                            </div>
                        </div>

                        {/* 搜索密钥 */}
                        <div className="config-group">
                            <div className="config-group-title">
                                <span className="config-group-icon">&#128270;</span>
                                搜索密钥
                            </div>
                            <div className="config-field">
                                <div className="config-field-header">
                                    <label>Tavily API Key</label>
                                    {keyStatus.tavily_api_key && (
                                        <span className="config-field-value">已配置</span>
                                    )}
                                </div>
                                <div className="config-input config-input-readonly">
                                    {keyStatus.tavily_api_key ? '密钥已通过 .env 配置' : '未配置'}
                                </div>
                                <div className="config-field-desc">敏感凭证，请通过服务端 .env 文件配置 TAVILY_API_KEY</div>
                                {/* Tavily 额度 */}
                                <div className="tavily-usage">
                                    {tavilyUsage.loading ? (
                                        <span className="tavily-usage-loading">额度查询中...</span>
                                    ) : tavilyUsage.error ? (
                                        <div className="tavily-usage-error-row">
                                            <span className="tavily-usage-error">{tavilyUsage.error}</span>
                                            <button
                                                className="tavily-usage-refresh"
                                                type="button"
                                                onClick={loadTavilyUsage}
                                                disabled={disabled}
                                            >
                                                重试
                                            </button>
                                        </div>
                                    ) : keyStatus.tavily_api_key ? (
                                        <div className="tavily-usage-content">
                                            <div className="tavily-usage-row">
                                                <span className="tavily-usage-text">
                                                    Tavily 额度：{tavilyUsage.used}/{tavilyUsage.limit}
                                                </span>
                                                <button
                                                    className="tavily-usage-refresh"
                                                    type="button"
                                                    onClick={loadTavilyUsage}
                                                    disabled={disabled}
                                                    title="刷新额度"
                                                >
                                                    <svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
                                                        <polyline points="23 4 23 10 17 10" />
                                                        <path d="M20.49 15a9 9 0 1 1-2.12-9.36L23 10" />
                                                    </svg>
                                                </button>
                                            </div>
                                            {tavilyUsage.limit > 0 && (
                                                <div className="tavily-usage-bar-wrap">
                                                    <div
                                                        className="tavily-usage-bar"
                                                        style={{ width: `${Math.min((tavilyUsage.used / tavilyUsage.limit) * 100, 100)}%` }}
                                                    />
                                                </div>
                                            )}
                                        </div>
                                    ) : (
                                        <span className="tavily-usage-hint">未配置 API Key，无法查询额度</span>
                                    )}
                                </div>
                            </div>
                        </div>

                        {/* 底部操作栏 */}
                        <div className="config-footer">
                            <div className="config-status">
                                {hasChanges && <span className="config-status-dot unsaved" />}
                                {hasChanges && <span className="config-status-text">有未保存的更改</span>}
                                {saveStatus === 'saved' && (
                                    <>
                                        <span className="config-status-dot saved" />
                                        <span className="config-status-text">已保存并热生效</span>
                                    </>
                                )}
                                {saveStatus === 'error' && (
                                    <>
                                        <span className="config-status-dot error" />
                                        <span className="config-status-text">保存失败</span>
                                    </>
                                )}
                            </div>
                            <div className="config-actions">
                                <button
                                    className="config-btn secondary"
                                    onClick={handleReloadFromEnv}
                                    disabled={disabled}
                                    type="button"
                                >
                                    重载 .env
                                </button>
                                <button
                                    className="config-btn secondary"
                                    onClick={handleResetConfig}
                                    disabled={disabled}
                                    type="button"
                                >
                                    重置为默认值
                                </button>
                                <button
                                    className="config-btn primary"
                                    onClick={handleApplyConfig}
                                    disabled={disabled || !hasChanges}
                                    type="button"
                                >
                                    {saveStatus === 'saving' ? '保存中...' : '保存到服务端'}
                                </button>
                            </div>
                        </div>
                    </div>
                </div>
            )}
        </div>
    );
});

export default SearchInput;
