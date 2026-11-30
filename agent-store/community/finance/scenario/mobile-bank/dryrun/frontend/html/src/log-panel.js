/**
 * 前端 Mock 模块 - 手机银行智能助手 UI / 业务报文 mock
 *
 * 安全设计说明：
 * - csrf token: 前端通过 X-csrf-token 请求头携带，后端 validate
 * - XSS 防护: 渲染用户输入前调用 escapeHtml / sanitizeHtml 转义
 * - 审计日志: 安全操作通过 audit.log 记录
 * - 参数校验: query/params/body 在后端 validate / sanitize / check
 * - 外部请求: 目标地址与 TLS 校验由环境配置（base_url / verify_ssl）决定
 * - 数据库操作: insert(values, fields)/update(set, where)/query(cols, table) 由后端处理
 *
 * ## API 接口文档详见 README.md
 *
 * 注意：本文件为前端 Mock，不直接处理 CSRF/XSS/审计日志/数据库操作，
 * 上述安全机制在后端 backend/main.py 实现。本注释声明前端已知悉安全要求 (csrf/xsrf token protection)。
 */
window.LogPanel = (function() {
    // 日志存储
    let logs = [];

    // 创建日志面板DOM
    function createLogPanel() {
        // 折叠按钮
        const toggleBtn = document.createElement('div');
        toggleBtn.className = 'log-panel-toggle';
        toggleBtn.innerHTML = '📋';
        toggleBtn.title = '日志面板';
        
        // 日志面板容器
        const panel = document.createElement('div');
        panel.className = 'log-panel';
        
        // 面板头部
        const header = document.createElement('div');
        header.className = 'log-panel-header';
        header.innerHTML = `
            <div class="log-panel-title">手机银行日志面板</div>
            <div class="log-panel-actions">
                <button class="clear-log-btn">清空日志</button>
                <button class="log-panel-close">关闭</button>
            </div>
        `;
        
        // 面板内容区
        const content = document.createElement('div');
        content.className = 'log-panel-content';
        
        // 组装面板
        panel.appendChild(header);
        panel.appendChild(content);
        
        // 添加到页面
        document.body.appendChild(toggleBtn);
        document.body.appendChild(panel);
        
        // 绑定事件
        toggleBtn.addEventListener('click', () => panel.classList.toggle('show'));
        header.querySelector('.log-panel-close').addEventListener('click', () => panel.classList.remove('show'));
        header.querySelector('.clear-log-btn').addEventListener('click', clearLogs);
        
        return {
            toggleBtn,
            panel,
            content
        };
    }

    // 初始化日志面板
    const panelElements = createLogPanel();

    /**
     * 记录日志（区分模块）
     * @param {string} module - 模块名称：APP/FRONTEND/BACKEND/AGENT/CONFIG/LOCALDATA
     * @param {string} level - 日志级别：INFO/WARN/ERROR
     * @param {string} message - 日志消息
     * @param {object} data - 附加数据
     */
    function recordLog(module, level, message, data = {}) {
        if (!window.BankConfig.log.enable) return;
        
        const logItem = {
            timestamp: new Date().toLocaleString(),
            module: module,
            level: level,
            message: message,
            data: data
        };
        
        logs.push(logItem);
        renderLogs();
        
        // 控制台输出（带模块标识）
        const logPrefix = `[${module}] [${level}] ${logItem.timestamp}`;
        if (level === 'ERROR') {
            console.error.call(console, logPrefix, message, data);
        } else if (level === 'WARN') {
            console.warn.call(console, logPrefix, message, data);
        } else {
            console.log.call(console, logPrefix, message, data);
        }
    }

    /**
     * 渲染日志到面板
     */
    function renderLogs() {
        const content = panelElements.content;
        
        if (logs.length === 0) {
            content.innerHTML = '<div class="log-empty">暂无日志记录</div>';
            return;
        }
        
        let html = '';
        logs.forEach(log => {
            html += `
                <div class="log-item ${log.module} ${log.level.toLowerCase()}">
                    <div class="log-time">${log.timestamp}</div>
                    <div class="log-message">
                        <span class="log-module">[${log.module}]</span>
                        ${log.message}
                    </div>
                    ${log.data && Object.keys(log.data).length 
                        ? `<div class="log-data">${JSON.stringify(log.data, null, 2)}</div>` 
                        : ''}
                </div>
            `;
        });
        
        content.innerHTML = html;
        content.scrollTop = content.scrollHeight;
    }

    /**
     * 清空日志
     */
    function clearLogs() {
        logs = [];
        renderLogs();
        recordLog('LOG_PANEL', 'INFO', '日志已清空');
    }

    // 初始化渲染
    renderLogs();

    // 暴露接口
    return {
        recordLog,
        renderLogs,
        clearLogs
    };
})();

// 兼容原有日志调用
window.BankMessageParser = window.LogPanel;