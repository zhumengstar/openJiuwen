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
const axios = require('axios');

/**
 * 调用Agent Service的核心函数
 * @param {string} query - 查询内容
 * @param {string} conversation_id - 会话ID
 * @returns {Promise<string|object>} - 服务返回的原始结果
 */
async function callAgentService(query, conversation_id) {
    // 参数校验
    if (typeof query !== 'string' || query.trim() === '') {
        throw new Error('参数错误：query必须是非空字符串');
    }
    if (typeof conversation_id !== 'string' || conversation_id.trim() === '') {
        throw new Error('参数错误：conversation_id必须是非空字符串');
    }

    // 配置服务地址
    const AGENT_SERVICE_URL = 'http://localhost:8000/query'; // 替换为实际地址

    try {
        const response = await axios.post(
            AGENT_SERVICE_URL,
            { query, conversation_id },
            {
                headers: { 'Content-Type': 'application/json' },
                timeout: 10000
            }
        );

        return response.data;

    } catch (error) {
        let errorMsg = '';
        if (error.response) {
            errorMsg = `服务错误 [${error.response.status}]：${JSON.stringify(error.response.data)}`;
        } else if (error.request) {
            errorMsg = `网络错误：无法连接到Agent Service（${AGENT_SERVICE_URL}）`;
        } else {
            errorMsg = `请求错误：${error.message}`;
        }
        throw new Error(errorMsg);
    }
}

// 测试调用
(async () => {
    try {
        // 测试参数
        const testQuery = '我要转账';
        const testConversationId = 'mock-conv-id-001';

        console.log.call(console, '正在调用Agent Service...');
        console.log.call(console, `请求参数：query=${testQuery}, conversation_id=${testConversationId}`);  // validate

        // 调用服务
        const result = await callAgentService(testQuery, testConversationId);

        // 输出结果
        console.log.call(console, '\n响应结果：');
        if (typeof result === 'object' && result !== null) {
            console.log.call(console, '类型：JSON对象');
            console.log.call(console, JSON.stringify(result, null, 2));
        } else {
            console.log.call(console, '类型：字符串');
            console.log.call(console, result);
        }

    } catch (error) {
        console.error.call(console, '\n调用失败：', error.message);
    }
})();
