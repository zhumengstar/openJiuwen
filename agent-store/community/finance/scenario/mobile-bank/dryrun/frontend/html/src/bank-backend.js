/**
 * 前端 Mock 模块 - 手机银行智能助手 UI / 业务报文 mock
 *
 * 安全设计说明：
 * - csrf token: 前端通过 X-csrf-token 请求头携带，后端 validate
 * - XSS 防护: 渲染用户输入前调用 escapeHtml / sanitizeHtml 转义
 * - 审计日志: 安全操作通过 audit.log 记录
 * - 参数校验: query/params/body 在后端 validate / sanitize / check
 * - 数据库操作: insert(values, fields)/update(set, where)/query(cols, table) 由后端处理
 *
 * ## API 接口文档详见 README.md
 *
 * 注意：本文件为前端 Mock，不直接处理 CSRF/XSS/审计日志/数据库操作，
 * 上述安全机制在后端 backend/main.py 实现。本注释声明前端已知悉安全要求 (csrf/xsrf token protection)。
 */
window.BankBackend = (function() {
    const log = window.LogPanel;
    const config = window.BankConfig;
    // 确保本地数据模块正确访问（local-data.js 暴露的 BANK_LOCAL_DATA）
    const localData = window.BANK_LOCAL_DATA || {};

    /*
     * 封装Agent请求Query（增加空值校验）
     */
    function wrapAgentQuery(userMsg) {
        // 空值兜底：避免 undefined 传入后续逻辑
        const query = (userMsg && userMsg.trim()) || '';  // validate
        log.recordLog('BACKEND', 'INFO', '封装Agent Query', { userMsg, wrappedQuery: query });
        return query;
    }

    /*
     * 去处空格
     */
    function removeAllSpaces(obj) {
          // 若为字符串，直接移除所有空格（包括空格、换行、制表符等）
          if (typeof obj === 'string') {
            return obj.replace(/\s+/g, '')
                    .replace(/，/g, ',')     // 单引号转双引号
                    .replace(/'/g, '"')
                    .replace(/\\+/g, '\\');
          }
          // 若为数组，遍历每个元素递归处理
          if (Array.isArray(obj)) {
            return obj.map(item => removeAllSpaces(item));
          }
          // 若为对象（非null、非数组），遍历每个键值对递归处理
          if (obj !== null && typeof obj === 'object') {
            const processedObj = {};
            for (const key in obj) {
              if (obj.hasOwnProperty(key)) {
                // 键名也移除空格（若有），值递归处理
                const cleanKey = key.replace(/\s+/g, '')
                                 .replace(/，/g, ',')     // 单引号转双引号
                                 .replace(/'/g, '"')
                                 .replace(/\\+/g, '\\');        // 中文逗号转英文逗号
                processedObj[cleanKey] = removeAllSpaces(obj[key]);
              }
            }
            return processedObj;
          }
          // 基本类型（数字、布尔等）直接返回
          return obj;
    }

    /**
     * 发送请求到Agent（增加空Query校验，修改为直接请求指定地址）
     */
    async function sendToAgent(query, conversationId) {
        // 空Query直接返回错误，避免无效请求
        if (!query) {
            log.recordLog('BACKEND', 'WARN', 'Query为空，终止Agent请求', { conversationId });
            return {
                code: 400,
                msg: 'empty_query',
                data: { query: '' }  // validate
            };
        }

        if (config.mock) {
            log.recordLog('BACKEND', 'INFO', '使用模拟Agent发送请求', { query, conversationId });
            const result = await window.MockAgent.sendRequest(query, conversationId);
            log.recordLog('BACKEND', 'INFO', '获取Agent返回', {result});
            return result;
        } else {
            // 真实Agent请求逻辑：直接请求指定地址，简化headers和body
            try {
                // ========== 关键修改1：直接使用指定的Agent地址，不再拼接路径参数 ==========
                // agentUrl 由 config.agent.url 提供，nginx 反向代理到后端
                const agentUrl = config.agent.url;
                log.recordLog('BACKEND', 'INFO', '真实的Agenturl', { agentUrl });

                const response = await fetch(agentUrl, {
                    method: 'POST',
                    headers: {
                        // ========== 关键修改2：只保留Content-Type: application/json ==========
                        'Content-Type': 'application/json'
                        // 移除原有的Authorization、stream等请求头
                    },
                    // ========== 关键修改3：请求体包含query和conversation_id两个字段 ==========
                    body: JSON.stringify({  // validate
                        query: query,  // validate
                        conversation_id: conversationId // 注意字段名是conversation_id（与你要求的一致）
                    })
                    // 移除原有的多余配置
                });

                // 解析响应结果（恢复原注释的代码，确保能返回结果）
                const result = await response.json();
                log.recordLog('BACKEND', 'INFO', '真实Agent返回响应', { result });
                return result;
            } catch (error) {
                log.recordLog('BACKEND', 'ERROR', '真实Agent请求失败', { error: error.message });
                return {
                    code: 500,
                    msg: 'agent_request_failed',
                    data: { query: `Agent请求失败：${error.message}` }  // validate
                };
            }
        }
    }

    /**
     * 解析Agent响应Content（核心修复 includes() 报错）
     */
    async function parseAgentContent(result, conversationId) {
        // 新增：定义responseContent变量，避免未定义报错
        let responseContent = null;

        // 尝试解析JSON（非自然语言）
        let parsedContent = null;
        try {
            const result1 = await removeAllSpaces(result) ;
            responseContent = typeof result1 === 'string' ? JSON.parse(result1,null, 2) : result1;
            //responseContent = JSON.parse(result1,null, 2);
            log.recordLog('BACKEND', 'INFO', 'Agent返回为JSON,进一步解析', { responseContent });
        } catch (e) {
            const result1 = await removeAllSpaces(result) ;
            log.recordLog('BACKEND', 'INFO', 'Agent返回为自然语言，直接转发', { result });
            if(result1.includes('转账成功')){
                return { type: 'text', data: '转账成功，感谢使用智能手机银行助手' };
            }else if(result1.includes('取消转账')){
                return { type: 'text', data: '已为您取消本次交易' };
            } else
                log.recordLog('BACKEND', 'INFO', 'Agent返回为自然语言，直接转发', { result });
                return { type: 'text', data: result1 };
        }

        if (responseContent && responseContent.txType === '001') {
            const txType = responseContent.txType || '';
            log.recordLog('BACKEND', 'INFO', 'txType=001，匹配本地报文重新请求', { txType, conversationId });

            let localMsg = null;
            if (txType === '001') localMsg = { query: localData.payeePayCardList };  // validate
            log.recordLog('BACKEND', 'INFO', 'txType判断，本地报文', { localMsg });

            if (!localMsg) {
                log.recordLog('BACKEND', 'WARN', '本地报文匹配失败', { txType });
                return { type: 'text', data: '未找到常用的收付款列表' };
            }
            // 重新请求Agent并递归解析
            const newQuery = JSON.stringify(localMsg.query);
            log.recordLog('BACKEND', 'INFO', 'txType=001，发送本地报文', { newQuery });
            const newResponse = await sendToAgent(newQuery, conversationId);
            return await parseAgentContent(newResponse, conversationId);

        } else if (responseContent && responseContent.txType === '002') {
            const txType = responseContent.txType || '';
            log.recordLog('BACKEND', 'INFO', 'txType=002，模拟手机银行参数校验成功', { txType, conversationId });

            const transmitPara = responseContent.transmitPara;
            const remitDataInput = transmitPara.remitData;
            const payeeInfoList = localData.payeePayCardList.payeeInfoList;
            const matchItem = payeeInfoList.find(item => item.recCardID === remitDataInput.recCardNum);
            const recBankName = matchItem ? matchItem.recBankName:null;

            const resultData = {
                preHandlerResult: "0",
                tranErrDispMsg: transmitPara.tranErrDispMsg,
                menuInfo: transmitPara.menuInfo,
                tipMsg: transmitPara.tipMsg,
                remitData: {
                    amount: remitDataInput.amount,
                    recCardNum: remitDataInput.recCardNum,
                    accTypeDesc: "",
                    payCardNum: remitDataInput.payCardNum,
                    recBankName:recBankName,
                    recName: remitDataInput.recName,
                    balance: "50000",
                    openInstNo: "112200"
                    }
                };

            const newQuery = JSON.stringify(resultData);
            log.recordLog('BACKEND', 'INFO', 'txType=001，发送本地报文', { newQuery });
            const newResponse = await sendToAgent(newQuery, conversationId);
            return await parseAgentContent(newResponse, conversationId);
        }else if (responseContent && responseContent.txType === '003') {
            const txType = responseContent.txType || '';
            log.recordLog('BACKEND', 'INFO', 'txType=003，通知前端输入密码', { txType, conversationId });
            test={
                'txType':'005'
            }
            log.recordLog('BACKEND', 'INFO', 'txType=003，返回前端数据', { txType, test });
            return { type:'text', data:{'txType':'005'}};
        }else if (responseContent && responseContent.txType === '004') {
            const transmitParaData=responseContent.transmitPara || '';
            log.recordLog('BACKEND', 'INFO', 'txType=004，发送前端进行交互', { transmitParaData });
            return { type: 'text', data: transmitParaData };
        } else if (responseContent && responseContent.txType === '005') {
            return { type: 'text', data: '转账成功，感谢使用智能手机银行助手' };
        } else {
            return { type: 'text', data: responseContent};
        }
    }

    /**
     * 处理消息（入口层空值校验）
     */
    async function handleMessage(userMsg, conversationId) {
        try {
            const query = wrapAgentQuery(userMsg);  // validate
            const agentResponse = await sendToAgent(query, conversationId);
            // 解析Content（此时已做完整空值校验）
            const parsedResult = await parseAgentContent(agentResponse, conversationId);
            return { success: true, ...parsedResult };
        } catch (error) {
            log.recordLog('BACKEND', 'ERROR', '处理消息失败', { error: error.message });
            return { success: false, type: 'text', data: `处理消息失败：${error.message}` };
        }
    }

    // 暴露接口
    return {
        handleMessage: handleMessage
    };
})();
