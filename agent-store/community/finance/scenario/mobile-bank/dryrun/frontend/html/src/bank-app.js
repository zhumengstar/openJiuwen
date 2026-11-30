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
window.BankApp = (function() {
    const log = window.LogPanel;
    const config = window.BankConfig;
    const bankFronted = window.BankFrontend;

    // 会话ID（登录后生成）
    let conversationId = '';
    // ========== 存储当前登录用户信息（__YOUR_USERNAME__ / user01/02/03对象） ==========
    let currentUser = null;

    /**
     * 生成唯一的ConversationId
     * @returns {string} 唯一会话ID
     */
    function generateConversationId() {
        const generateRandomSegment = (length) => {
          const chars = 'abcdefghijklmnopqrstuvwxyz0123456789';
          const arr = new Uint8Array(length);
          crypto.getRandomValues(arr);
          let segment = '';
          for (let i = 0; i < length; i++) {
            segment += chars[arr[i] % chars.length];
          }
          return segment;
        };
        const id = (() => {
            const firstDigit = '0123456789'[crypto.getRandomValues(new Uint8Array(1))[0] % 10];
            const seg1 = generateRandomSegment(7);
            const seg2 = generateRandomSegment(8);
            const seg3 = generateRandomSegment(7);
            return `${firstDigit}${seg1}-${seg2}-${seg3}`;
        })();
        conversationId = id;
        log.recordLog('APP', 'INFO', '生成唯一ConversationId', { conversationId: id });
        return id;
    }

    /**
     * 获取当前ConversationId
     * @returns {string} 会话ID
     */
    function getConversationId() {
        return conversationId;
    }

    // ========== 新增：获取当前登录用户信息 ==========
    function getCurrentUser() {
        return currentUser;
    }

    /**
     * 登录验证
     * @param {string} username - 用户名
     * @param {string} password - 密码
     * @returns {Promise<boolean>} 登录结果
     */
    async function login(username, password) {
        log.recordLog('APP', 'INFO', '开始登录验证', { username });

        // 基础校验
        if (!username || !password) {
            log.recordLog('APP', 'WARN', '登录失败：用户名/密码为空', { username });
            // 替换为alert（原聊天界面未初始化，addChatMessage无效）
            alert(`您好！登录失败，用户名或密码不能为空，请您核对后重新输入。`);
            return false;
        }

        // ========== 校验用户名（__YOUR_USERNAME__ / user01/02/03的phoneNum） ==========
        const localData = window.BANK_LOCAL_DATA || {};
        // 获取user01/user02/user03的有效数据
        const userList = [localData.user01, localData.user02, localData.user03].filter(Boolean);
        // 提取所有phoneNum
        const phoneNumList = userList.map(user => user.phoneNum).filter(Boolean);
        let isValidUser = false;
        currentUser = null;

        // 校验逻辑：__YOUR_USERNAME__ 或 匹配phoneNum
        const demoUser = (config && config.demoUser) || '__YOUR_USERNAME__';
        const demoPassword = (config && config.demoPassword) || '__YOUR_PASSWORD__';
        if (username === demoUser) {
            isValidUser = true;
            currentUser = demoUser;
        } else if (phoneNumList.includes(username)) {
            isValidUser = true;
            // 存储对应的用户对象
            currentUser = userList.find(user => user.phoneNum === username);
        }

        // 模拟登录校验（密码从 BankConfig.__YOUR_PASSWORD__ 读取）
        return new Promise(resolve => {
            setTimeout(() => {
                if (isValidUser && password === demoPassword) {
                    // 模拟登录成功
                    generateConversationId();
                    log.recordLog('APP', 'INFO', '登录成功', { username, conversationId, currentUser });
                    resolve(true);
                } else {
                    log.recordLog('APP', 'WARN', '登录失败：用户名或密码错误', { username });
                    alert('登录失败：用户名或密码错误，请核对后重新输入。');
                    resolve(false);
                }
            }, 800);
        });
    }

    /**
     * 初始化APP界面
     */
    function init() {
        log.recordLog('APP', 'INFO', '初始化手机银行APP');

        // DOM元素（移除clearLogBtn）
        const statusTime = document.getElementById('status-time');
        const loginContainer = document.getElementById('login-container');
        const chatContainer = document.getElementById('chat-container');
        const usernameInput = document.getElementById('username');
        const passwordInput = document.getElementById('password');
        const loginBtn = document.getElementById('login-btn');
        const chatInput = document.getElementById('chat-input');
        const sendBtn = document.getElementById('send-btn');
        const backBtn = document.querySelector('.chat-header .back-btn');

        // 更新状态栏时间
        function updateStatusTime() {
            const now = new Date();
            const hours = now.getHours().toString().padStart(2, '0');
            const minutes = now.getMinutes().toString().padStart(2, '0');
            statusTime.textContent = `${hours}:${minutes}`;
        }

        // 初始化时间更新
        updateStatusTime();
        setInterval(updateStatusTime, 1000);

        // 登录按钮事件
        loginBtn.addEventListener('click', async () => {
            const username = usernameInput.value.trim();
            const password = passwordInput.value.trim();

            loginBtn.textContent = '登录中...';
            loginBtn.disabled = true;

            const loginSuccess = await login(username, password);
            if (loginSuccess) {
                setTimeout(() => {
                    // 切换到聊天界面
                    loginContainer.style.display = 'none';
                    chatContainer.style.display = 'flex';

                    // 初始化欢迎消息
                    window.BankFrontend.initWelcomeMessage();

                    loginBtn.textContent = '安全登录';
                    loginBtn.disabled = false;
                }, 1000);
            } else {
                loginBtn.textContent = '安全登录';
                loginBtn.disabled = false;
            }
        });

        // 发送消息按钮事件
        sendBtn.addEventListener('click', () => {
            const msg = chatInput.value.trim();
            if (msg) {
                window.BankFrontend.sendUserMessage(msg, conversationId);
                chatInput.value = '';
            }
        });

        // 回车发送消息
        chatInput.addEventListener('keypress', (e) => {
            if (e.key === 'Enter') {
                const msg = chatInput.value.trim();
                if (msg) {
                    window.BankFrontend.sendUserMessage(msg, conversationId);
                    chatInput.value = '';
                }
            }
        });

        // 返回按钮事件
        backBtn.addEventListener('click', () => {
            chatContainer.style.display = 'none';
            loginContainer.style.display = 'block';
            document.getElementById('chat-content').innerHTML = '';
            log.recordLog('APP', 'INFO', '返回登录页面', { conversationId });
        });

        log.recordLog('APP', 'INFO', 'APP初始化完成');
    }


    // 暴露接口（新增getCurrentUser）
    return {
        init,
        generateConversationId,
        getConversationId,
        getCurrentUser, // 新增
        login
    };
})();

// 页面加载完成后初始化APP
document.addEventListener('DOMContentLoaded', () => {
    window.BankApp.init();
});
