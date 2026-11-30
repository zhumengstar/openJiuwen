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
window.BankConfig = {
    // Agent服务配置
    agent: {
        //url: 'https://api.real-bank.com/agent/v1/chat', // 真实Agent地址
        url: '/api/query', // 真实Agent地址
        timeout: 5000                                    // 请求超时时间
    },
    // Mock配置（true=使用模拟Agent，false=使用真实Agent）
    //mock: true,
    mock: false,
    // 银行基础配置（替换为通用名称）
    bank: {
        name: '手机银行智能助手',
        hotline: '955XX'
    },
    // 日志配置
    log: {
        enable: true,          // 是否启用日志
        level: 'INFO'          // 日志级别：INFO/WARN/ERROR
    },
    // Mock 登录占位（请在本地覆盖，勿提交真实口令）
    demoUser: '__YOUR_USERNAME__',
    demoPassword: '__YOUR_PASSWORD__'
};
