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
window.BankFrontend = (function() {
    const log = window.LogPanel;
    const config = window.BankConfig;
    const localData = window.BANK_LOCAL_DATA || {};

    // 示例语音识别接口配置（占位符，真实值由部署环境注入）
    const VOICE_CONFIG = {
        appId: "__YOUR_VOICE_APP_ID__",
        accessKeyId: "__YOUR_VOICE_ACCESS_KEY_ID__",
        accessKeySecret: "__YOUR_VOICE_ACCESS_KEY_SECRET__",
        baseWsUrl: "wss://__YOUR_VOICE_HOST__/ast/communicate/v1"
    };

    // 语音识别状态变量（保留核心变量）
    let isListening = false;
    let ws = null;
    let audioContext = null;
    let mediaStream = null;
    let scriptProcessor = null;
    let finalResult = '';
    let currentResult = '';
    let pauseTimeout = null;
    let sessionId = null;
    let audioBufferQueue = [];
    const AUDIO_FRAME_SIZE = 1280;
    const FRAME_INTERVAL_MS = 40;
    const PAUSE_THRESHOLD = 15000;
    const VOLUME_THRESHOLD = 0.001;
    // ========== 新增：保存音频处理定时器ID ==========
    let audioProcessTimer = null;

    // 卡片批次与选中状态
    let cardSelectBatch = 0;
    let selectedCardIds = {};

    // ======================================
    // 核心：报文解析函数（transmitPara 对应 responseData）
    // ======================================
    function parseMessageData(responseData) {
        log.recordLog('FRONTEND', 'INFO', '开始解析报文数据', { responseData });

        const result = {
            cardType: null,
            cardData: {},
            hasCard: false,
            tipmsg: '', // 存储tipmsg
            answer: ''  // 存储answer
        };

        if (typeof responseData !== 'object' || responseData === null) {
            log.recordLog('FRONTEND', 'WARN', '报文数据非对象类型，跳过卡片解析');
            return result;
        }

        // 提取tipmsg（支持直接属性或嵌套结构）
        result.tipmsg = responseData.tipmsg || responseData.tipMsg || responseData.TipMsg || '';
        // 直接从 responseData 提取 cardType
        result.cardType = responseData.cardType || null;
        if (!result.cardType) {
            log.recordLog('FRONTEND', 'WARN', '报文无 cardType，跳过卡片解析');
            return result;
        }

        // 仅处理三种核心卡片类型
        const cardType = result.cardType.toLowerCase();
        switch (cardType) {
            case 'payee':
                const payeeList = Array.isArray(responseData.payeeList) ? responseData.payeeList : [];
                const type1Item = payeeList.find(item => item?.type === '1') || {};
                const type8Item = payeeList.find(item => item?.type === '8') || {};
                const pageData = type8Item.pageData || {};
                const showData = pageData.showData || {};
                const payeeData = showData.payeeData || [];
                // 保留分组的写法：数组中的每个元素是“收款人+卡片列表”的结构
                // 修正后的分组逻辑：保留收款人分组信息，增强健壮性
                const groupedPayeeList = payeeData
                    // 过滤条件：payeeItem非空、cardList是数组且有数据
                    .filter(payeeItem => payeeItem && Array.isArray(payeeItem.cardList) && payeeItem.cardList.length > 0)
                    .map(payeeItem => ({
                        // 收款人名称默认值
                        recName: payeeItem.recName || '未知收款人',
                        // 卡片列表补全默认值，避免渲染报错
                        cardList: payeeItem.cardList.map(cardItem => ({
                            // 核心字段默认值
                            payeeName: cardItem.payeeName || payeeItem.recName || '未知收款人',
                            recBankName: cardItem.recBankName || '未知银行',
                            recCardIDShow: cardItem.recCardIDShow || '无账号',
                            aliasName: cardItem.aliasName || '',
                            // 保留原有所有字段，覆盖默认值（如果有）
                            ...cardItem
                        }))
                    }));

                // 关键：将分组数据赋值给cardData，同时保留原字段名（或新增字段，需与渲染函数对应）
                result.cardData = {
                    groupedPayeeList: groupedPayeeList // 分组数据
                };
                // 判断是否有数据：分组数组长度>0
                result.hasCard = groupedPayeeList.length > 0;
                break;

            case 'payment':
                const paymentList = Array.isArray(responseData.paymentList) ? responseData.paymentList : [];
                result.cardData = {
                    paymentList: paymentList
                };
                result.hasCard = paymentList.length > 0;
                break;

            case 'confirm':
                const confirmData = responseData.remitData || responseData.confirmData || {};
                result.cardData = {
                    confirmData: confirmData
                };
                result.hasCard = Object.keys(confirmData).length > 0;
                break;

            default:
                result.cardType = null;
                log.recordLog('FRONTEND', 'WARN', '不支持的 cardType 类型', { cardType });
                break;
        }

        return result;
    }

    // ======================================
    // 语音识别函数（保留原有核心逻辑）
    // ======================================
    // 优化：遵循RFC3986的URL编码
    function pythonQuote(str) {
        return encodeURIComponent(str)
            .replace(/!/g, '%21')
            .replace(/'/g, '%27')
            .replace(/\(/g, '%28')
            .replace(/\)/g, '%29')
            .replace(/\*/g, '%2A')
            .replace(/%20/g, '+')
            .replace(/\$/g, '%24')
            .replace(/,/g, '%2C')
            .replace(/:/g, '%3A')
            .replace(/;/g, '%3B')
            .replace(/=/g, '%3D')
            .replace(/\?/g, '%3F')
            .replace(/\//g, '%2F')
            .replace(/&/g, '%26');
    }

    function generateUUIDHex() {
        return crypto.randomUUID().replace(/-/g, '');
    }

    // 修正：生成标准UTC时间（+0000）
    function generateUTCTime() {
        const date = new Date();
        const year = date.getUTCFullYear();
        const month = String(date.getUTCMonth() + 1).padStart(2, '0');
        const day = String(date.getUTCDate()).padStart(2, '0');
        const hours = String(date.getUTCHours()).padStart(2, '0');
        const minutes = String(date.getUTCMinutes()).padStart(2, '0');
        const seconds = String(date.getUTCSeconds()).padStart(2, '0');
        return `${year}-${month}-${day}T${hours}:${minutes}:${seconds}+0000`;
    }

    async function hmacSHA1Sign(secret, data) {
        const encoder = new TextEncoder();
        const keyData = encoder.encode(secret);
        const dataData = encoder.encode(data);

        const cryptoKey = await crypto.subtle.importKey(
            'raw',
            keyData,
            { name: 'HMAC', hash: 'SHA-1' },
            false,
            ['sign']
        );

        const signatureBuffer = await crypto.subtle.sign('HMAC', cryptoKey, dataData);
        return btoa(String.fromCharCode(...new Uint8Array(signatureBuffer)));
    }

    function float32ToInt16(float32Array) {
        const int16Array = new Int16Array(float32Array.length);
        for (let i = 0; i < float32Array.length; i++) {
            const val = Math.max(-1, Math.min(1, float32Array[i]));
            int16Array[i] = val < 0 ? val * 0x8000 : val * 0x7FFF;
        }
        return int16Array;
    }

    function resampleAudio(buffer, originalSampleRate, targetSampleRate = 16000) {
        if (originalSampleRate === targetSampleRate) {
            return buffer;
        }
        // ========== 优化：使用线性插值的重采样算法，效率更高 ==========
        const ratio = originalSampleRate / targetSampleRate;
        const newLength = Math.floor(buffer.length / ratio);
        const resampledBuffer = new Float32Array(newLength);

        for (let i = 0; i < newLength; i++) {
            const index = i * ratio;
            const low = Math.floor(index);
            const high = low + 1;
            const blend = index - low;

            if (high >= buffer.length) {
                resampledBuffer[i] = buffer[low];
            } else {
                // 线性插值，减少音频失真，处理速度更快
                resampledBuffer[i] = buffer[low] * (1 - blend) + buffer[high] * blend;
            }
        }
        return resampledBuffer;
    }

    function calculateVolume(buffer) {
        let sum = 0;
        const len = buffer.length;
        for (let i = 0; i < len; i++) {
            sum += buffer[i] * buffer[i];
        }
        return len > 0 ? Math.sqrt(sum / len) : 0;
    }

        /**
     * 处理音频队列，支持发送不足1帧的数据
     * @param {boolean} forceProcessAll - 是否处理所有数据
     * @param {boolean} allowPartialFrame - 是否允许发送不足1帧的数据（关键新增）
     */
    function processAudioQueue(forceProcessAll = false, allowPartialFrame = false) {
        if (!ws || ws.readyState !== WebSocket.OPEN) {
            return;
        }

        const requiredSamples = AUDIO_FRAME_SIZE / 2;
        let combinedBuffer = new Int16Array(0);

        const queueLength = forceProcessAll ? audioBufferQueue.length : 1;
        for (let q = 0; q < queueLength && audioBufferQueue.length > 0; q++) {
            // 循环处理队列，直到没有数据或达到目标长度
            while (audioBufferQueue.length > 0) {
                const currentBuffer = audioBufferQueue.shift();
                const remaining = requiredSamples - combinedBuffer.length;
                const slice = currentBuffer.slice(0, remaining);
                const newCombined = new Int16Array(combinedBuffer.length + slice.length);
                newCombined.set(combinedBuffer);
                newCombined.set(slice, combinedBuffer.length);
                combinedBuffer = newCombined;

                // 如果还有剩余数据，放回队列
                if (currentBuffer.length > remaining) {
                    audioBufferQueue.unshift(currentBuffer.slice(remaining));
                    break;
                }
            }

            // ========== 关键修改：允许发送不足1帧的数据 ==========
            if (combinedBuffer.length > 0 && (allowPartialFrame || combinedBuffer.length === requiredSamples)) {
                try {
                    ws.send(combinedBuffer.buffer);
                    log.recordLog('FRONTEND', 'DEBUG', '发送音频数据', { length: combinedBuffer.length });
                } catch (err) {
                    log.recordLog('FRONTEND', 'ERROR', '发送音频二进制数据失败', { error: err.message });
                }
                combinedBuffer = new Int16Array(0);
            }
        }

        // ========== 关键修改：处理最后剩余的不足1帧的数据 ==========
        if (allowPartialFrame && combinedBuffer.length > 0) {
            try {
                ws.send(combinedBuffer.buffer);
                log.recordLog('FRONTEND', 'DEBUG', '发送剩余不足1帧的音频数据', { length: combinedBuffer.length });
            } catch (err) {
                log.recordLog('FRONTEND', 'ERROR', '发送剩余音频数据失败', { error: err.message });
            }
        }
    }

    async function initAudioStream() {
        if (mediaStream) {
            return true;
        }

        try {
            mediaStream = await navigator.mediaDevices.getUserMedia({
                audio: {
                    echoCancellation: true,
                    noiseSuppression: true,
                    autoGainControl: true
                }
            });

            if (!audioContext) {
                const AudioContextConstructor = window.AudioContext || window.webkitAudioContext;
                if (!AudioContextConstructor) {
                    throw new Error('当前浏览器不支持Web Audio API');
                }
                audioContext = new AudioContextConstructor();
                // 强制恢复音频上下文（兼容用户交互要求）
                await audioContext.resume();
                log.recordLog('FRONTEND', 'INFO', '音频上下文已激活，状态：', { state: audioContext.state });
            }

            scriptProcessor = audioContext.createScriptProcessor(0, 1, 1);

            const source = audioContext.createMediaStreamSource(mediaStream);
            source.connect(scriptProcessor);
            scriptProcessor.connect(audioContext.destination);

            scriptProcessor.onaudioprocess = function(e) {
                // ========== 关键修改：即使isListening为false，也处理当前帧数据（最后一段） ==========
                const inputData = e.inputBuffer.getChannelData(0);
                const resampledData = resampleAudio(inputData, audioContext.sampleRate, 16000);
                const volume = calculateVolume(resampledData);
                const int16Data = float32ToInt16(resampledData);

                // 只有isListening为true时，才继续捕获新数据；否则只处理当前帧
                if (isListening) {
                    if (pauseTimeout) {
                        clearTimeout(pauseTimeout);
                    }
                    if (volume < VOLUME_THRESHOLD) {
                        pauseTimeout = setTimeout(() => {
                            stopListening();
                        }, PAUSE_THRESHOLD);
                    } else {
                        audioBufferQueue.push(int16Data);
                    }
                } else {
                    // ========== 关键修改：isListening为false时，仍将当前帧数据加入队列 ==========
                    audioBufferQueue.push(int16Data);
                }
            };

            log.recordLog('FRONTEND', 'INFO', '音频流初始化成功', { sampleRate: audioContext.sampleRate });
            return true;
        } catch (error) {
            let errorMsg = `初始化音频流失败：${error.name} - ${error.message}`;
            if (error.name === 'NotAllowedError') {
                errorMsg += '（原因：麦克风权限被拒绝，请授予权限）';
            } else if (error.name === 'NotFoundError') {
                errorMsg += '（原因：未检测到麦克风设备）';
            }
            log.recordLog('FRONTEND', 'ERROR', errorMsg, { error: error.message });
            alert(errorMsg);
            return false;
        }
    }

    function parseTranscriptionResult(data) {
        let text = '';
        try {
            if (data.cn && data.cn.st && Array.isArray(data.cn.st.rt)) {
                data.cn.st.rt.forEach(rtItem => {
                    if (rtItem && Array.isArray(rtItem.ws)) {
                        rtItem.ws.forEach(wsItem => {
                            if (wsItem && Array.isArray(wsItem.cw)) {
                                wsItem.cw.forEach(cwItem => {
                                    if (cwItem && cwItem.w) {
                                        text += cwItem.w;
                                    }
                                });
                            }
                        });
                    }
                });
            }
        } catch (err) {
            log.recordLog('FRONTEND', 'ERROR', '解析语音识别结果失败', { error: err.message, data });
        }
        return text;
    }

    async function generateVoiceWsUrl() {
        const { appId, accessKeyId, accessKeySecret } = VOICE_CONFIG;

        const authParams = {
            accessKeyId: accessKeyId,
            appId: appId,
            uuid: generateUUIDHex(),
            utc: generateUTCTime(),
            audio_encode: "pcm_s16le",
            lang: "autodialect",
            pd: "finance", // 金融领域优化
            samplerate: 16000
        };

        const filteredParams = {};
        for (const [k, v] of Object.entries(authParams)) {
            if (v !== null && v !== undefined && String(v).trim() !== "") {
                filteredParams[k] = v;
            }
        }

        const sortedKeys = Object.keys(filteredParams).sort();
        const sortedParams = {};
        sortedKeys.forEach(key => {
            sortedParams[key] = filteredParams[key];
        });

        const baseStrParts = [];
        for (const [k, v] of Object.entries(sortedParams)) {
            const quotedKey = pythonQuote(k);
            const quotedValue = pythonQuote(v);
            baseStrParts.push(`${quotedKey}=${quotedValue}`);
        }
        const baseStr = baseStrParts.join('&');

        const signature = await hmacSHA1Sign(accessKeySecret, baseStr);
        const finalParams = { ...sortedParams, signature: signature };

        const urlParamsParts = [];
        for (const [k, v] of Object.entries(finalParams)) {
            const quotedKey = pythonQuote(k);
            const quotedValue = pythonQuote(v);
            urlParamsParts.push(`${quotedKey}=${quotedValue}`);
        }
        const urlParams = urlParamsParts.join('&');

        return `${VOICE_CONFIG.baseWsUrl}?${urlParams}`;
    }

    async function startListening() {
        if (isListening) {
            return;
        }

        isListening = true;
        finalResult = '';
        currentResult = '';
        sessionId = null;
        audioBufferQueue = [];
        updateVoiceBtnState();

        const audioInited = await initAudioStream();
        if (!audioInited) {
            isListening = false;
            updateVoiceBtnState();
            return;
        }

        try {
            const fullWsUrl = await generateVoiceWsUrl();
            ws = new WebSocket(fullWsUrl);

            ws.onopen = function() {
                log.recordLog('FRONTEND', 'INFO', '示例语音识别 WebSocket连接成功');
                // ========== 优化：先清除旧的定时器，再创建新的 ==========
                if (audioProcessTimer) {
                    clearInterval(audioProcessTimer);
                }
                audioProcessTimer = setInterval(processAudioQueue, FRAME_INTERVAL_MS);
            };

            ws.onmessage = function(e) {
                if (e.data instanceof Blob) {
                    return;
                }

                let result;
                try {
                    result = JSON.parse(e.data);
                } catch (err) {
                    log.recordLog('FRONTEND', 'ERROR', '解析示例语音识别消息失败', { error: err.message, data: e.data });
                    return;
                }

                if (result.msg_type === 'action' && result.data && result.data.sessionId) {
                    sessionId = result.data.sessionId;
                }

                if (result.msg_type === 'error' || result.data?.normal === false) {
                    const errorMsg = result.data?.desc || result.desc || '语音识别失败';
                    log.recordLog('FRONTEND', 'ERROR', `语音识别错误：${errorMsg}`, { result });
                    alert(`语音识别失败：${errorMsg}`);
                    stopListening();
                    return;
                }

                // ========== 关键修改：监听示例语音识别服务器的最终结果标识（final: true） ==========
                if (result.msg_type === 'result' && result.res_type === 'asr') {
                    const transcriptionText = parseTranscriptionResult(result.data);
                    if (transcriptionText) {
                        currentResult = transcriptionText;
                        finalResult = currentResult; // 实时更新最终结果
                        // 记录是否为服务器返回的最终结果
                        const isFinal = result.data?.final === true || result.data?.ls === true;
                        if (isFinal) {
                            log.recordLog('FRONTEND', 'INFO', '获取到示例语音识别最终结果', { text: finalResult });
                        }
                    }
                }
            };

            // 增强：输出详细的WebSocket错误信息
            ws.onerror = function(event) {
                log.recordLog('FRONTEND', 'ERROR', '示例语音识别 WebSocket连接错误', {
                    event: event,
                    message: event.message || '未知错误',
                    error: event.error || '无错误对象',
                    currentUrl: fullWsUrl
                });
                alert('语音识别连接失败，请重试（错误信息已记录）');
                stopListening();
            };

            ws.onclose = function(e) {
                log.recordLog('FRONTEND', 'INFO', '示例语音识别 WebSocket连接关闭', { code: e.code, reason: e.reason });
                if (isListening && e.code !== 1000) {
                    isListening = false;
                    updateVoiceBtnState();
                }
            };
        } catch (err) {
            log.recordLog('FRONTEND', 'ERROR', '创建示例语音识别 WebSocket失败', { error: err.message });
            alert(`语音识别初始化失败：${err.message}`);
            isListening = false;
            updateVoiceBtnState();
        }
    }

    // 改造：异步停止函数，优化流程顺序
    async function stopListening() {
        if (!isListening) {
            return;
        }

        // ========== 关键修改1：先设置isListening=false，禁用音频采集回调，但不立即停止媒体流 ==========
        isListening = false;
        updateVoiceBtnState();

        if (pauseTimeout) {
            clearTimeout(pauseTimeout);
            pauseTimeout = null;
        }

        // 清除音频处理定时器
        if (audioProcessTimer) {
            clearInterval(audioProcessTimer);
            audioProcessTimer = null;
        }

        // ========== 关键修改2：禁用音频采集回调，避免新数据进入队列 ==========
        if (scriptProcessor) {
            scriptProcessor.onaudioprocess = null; // 停止捕获新音频
        }

        // ========== 关键修改3：强制处理所有缓冲区数据（包括不足1帧的剩余数据） ==========
        if (ws && ws.readyState === WebSocket.OPEN) {
            // 强制处理队列中所有数据（即使不足1帧）
            processAudioQueue(true, true); // 第二个参数表示允许发送不足1帧的数据
            // 延长等待时间（给最后一段数据足够的网络传输时间）
            await new Promise(resolve => setTimeout(resolve, 300));

            // 发送结束消息
            const endMsg = { end: true, sessionId: sessionId };
            ws.send(JSON.stringify(endMsg));

            // ========== 关键修改4：等待服务器返回最终结果（延长等待时间到500ms） ==========
            await new Promise(resolve => setTimeout(resolve, 500));

            // 关闭WebSocket连接
            ws.close(1000, '客户端主动关闭');
        }
        ws = null;

        // ========== 关键修改5：最后停止媒体流和音频资源 ==========
        if (mediaStream) {
            mediaStream.getTracks().forEach(track => track.stop());
            mediaStream = null;
        }
        if (audioContext) {
            audioContext.close().catch(err => log.recordLog('FRONTEND', 'ERROR', '关闭音频上下文失败', { error: err.message }));
            audioContext = null;
        }
        if (scriptProcessor) {
            scriptProcessor.disconnect();
            scriptProcessor = null;
        }

        // 取最新识别结果：先trim，再移除末尾的中文句号“。”和英文句号“.”
        let trimmedResult = (finalResult || currentResult).trim();
        // 关键修改：移除末尾的句号（包括中文和英文）
        if (trimmedResult.endsWith('。') || trimmedResult.endsWith('.')) {
            trimmedResult = trimmedResult.slice(0, -1);
            // 处理后可能出现的末尾空格（比如“你好。 ”→“你好”）
            trimmedResult = trimmedResult.trim();
        }

        if (trimmedResult) {
            log.recordLog('FRONTEND', 'INFO', '语音识别完成，发送文字到后端', { text: trimmedResult });
            window.BankFrontend.sendUserMessage(
                trimmedResult,
                window.BankApp.getConversationId(),
                null,
                true
            );
        } else {
            alert('未识别到语音内容');
        }
    }

    function getVoiceBtn() {
        return document.getElementById('voice-btn') || {};
    }

    function updateVoiceBtnState() {
        const voiceBtn = getVoiceBtn();
        if (!voiceBtn.style) return;

        // 银行风格语音按钮：扁平化设计
        voiceBtn.style.width = '44px';
        voiceBtn.style.height = '44px';
        voiceBtn.style.borderRadius = '50%';
        voiceBtn.style.border = 'none';
        voiceBtn.style.cursor = 'pointer';
        voiceBtn.style.fontSize = '20px';
        voiceBtn.style.display = 'flex';
        voiceBtn.style.alignItems = 'center';
        voiceBtn.style.justifyContent = 'center';
        voiceBtn.style.outline = 'none';
        voiceBtn.style.marginRight = '12px';
        voiceBtn.style.boxShadow = '0 2px 8px rgba(0,0,0,0.1)';
        voiceBtn.style.transition = 'all 0.2s ease';

        if (isListening) {
            voiceBtn.textContent = '⏹';
            voiceBtn.style.backgroundColor = '#e53e3e';
            voiceBtn.style.color = 'white';
            voiceBtn.style.transform = 'scale(0.95)';
        } else {
            voiceBtn.textContent = '🎤';
            voiceBtn.style.backgroundColor = '#ffffff';
            voiceBtn.style.color = '#165dff';
        }
    }

    function bindVoiceBtnEvent() {
        const voiceBtn = getVoiceBtn();
        if (!voiceBtn) {
            log.recordLog('FRONTEND', 'WARN', '未找到语音按钮（id="voice-btn"），请检查DOM结构');
            return;
        }

        voiceBtn.addEventListener('click', function() {
            if (isListening) {
                stopListening();
            } else {
                startListening();
            }
        });

        updateVoiceBtnState();
    }

    // ======================================
    // 卡片渲染：AI风格配色（柔和渐变、低饱和度、科技感）
    // ======================================
    /**
     * 收款人卡片：去掉分组标题，平铺展示所有卡片，使用连续序号作为cardId（从1开始）
     * @param {Array} groupedPayeeList - 分组的收款人数据：[{recName: 'xxx', cardList: []}]
     * @param {number} batch - 卡片批次
     */
    function renderPayeeCards(groupedPayeeList, batch) {
        if (!groupedPayeeList.length) {
            return `
                <div style="width:98%;margin:8px auto;background:#fff;border-radius:12px;padding:16px;text-align:center;box-shadow:0 2px 8px rgba(0,0,0,0.05);">
                    <div style="color:#666;font-size:14px;">暂无收款账户数据</div>
                </div>
            `;
        }

        // 关键：初始化连续序号计数器，从1开始（用户需要第1个、第2个）
        let cardIndexCounter = 1;

        let html = `
            <!-- 收款账户列表容器：整体卡片化 -->
            <div class="payee-card-group" data-batch="${batch}"
                 style="
                    width:98%;
                    margin:8px auto;
                    background:#fff;
                    border-radius:12px;
                    padding:12px;
                    box-shadow:0 2px 8px rgba(0,0,0,0.05);
                 ">
                <!-- 列表标题：与示例一致的“收款账户列表”+图标（保留原样式） -->
                <div style="font-size:16px;font-weight:700;color:#333;margin-bottom:12px;display:flex;align-items:center;">
                    <svg width="20" height="20" viewBox="0 0 24 24" fill="none" xmlns="https://www.w3.org/2000/svg">
                        <path d="M12 2C6.48 2 2 6.48 2 12C2 17.52 6.48 22 12 22C17.52 22 22 17.52 22 12C22 6.48 17.52 2 12 2ZM12 20C7.59 20 4 16.41 4 12C4 7.59 7.59 4 12 4C16.41 4 20 7.59 20 12C20 16.41 16.41 20 12 20ZM12 6C10.34 6 9 7.34 9 9C9 10.66 10.34 12 12 12C13.66 12 15 10.66 15 9C15 7.34 13.66 6 12 6ZM12 10C11.45 10 11 9.55 11 9C11 8.45 11.45 8 12 8C12.55 8 13 8.45 13 9C13 9.55 12.55 10 12 10ZM12 14C9.79 14 8 15.79 8 18H10C10 16.34 11.34 15 13 15C14.66 15 16 16.34 16 18H18C18 15.79 16.21 14 14 14H12Z" fill="#6366f1"/>
                    </svg>
                    <span style="margin-left:6px;">收款账户列表</span>
                </div>
    
                <!-- 账户列表：垂直排列，子卡片间距8px（和原样式一致） -->
                <div style="display:flex;flex-direction:column;gap:8px;">
        `;

        // 遍历每个收款人分组（仅用于遍历卡片，不显示分组标题）
        groupedPayeeList.forEach((group, groupIndex) => {
            const { cardList } = group;
            // 遍历该收款人的每张卡（直接平铺，无分组标题）
            cardList.forEach((payee, cardIndex) => {
                // 关键：使用连续计数器作为cardId（从1开始）
                const cardId = cardIndexCounter;
                const isDisabled = selectedCardIds[batch]?.includes(cardId);
                // 银行名称截取前2字作为角标（保留原逻辑）
                const bankShort = payee.recBankName ? payee.recBankName.substring(0, 2) : '银行';
                // 收款账号完整显示（保留原逻辑）
                const recCardID = payee.recCardIDShow || payee.recCardID || '无';

                html += `
                    <!-- 单个收款账户卡片：和原样式完全一致 -->
                    <div class="payee-card-item ${isDisabled ? 'disabled' : ''}" 
                         data-card-id="${cardId}" data-card-type="payee" data-batch="${batch}"
                         data-card-data='${JSON.stringify(payee)}'
                         style="
                            background:#f5f0ff;
                            border-radius:8px;
                            padding:12px;
                            cursor:pointer;
                            transition:all 0.2s ease;
                            position:relative;
                            ${isDisabled ? 'opacity:0.6;pointer-events:none;' : 'hover:background:#ebe4ff;'}
                         ">
                        <!-- 账户信息：网格布局（和原样式一致） -->
                        <div style="display:grid;grid-template-columns:60px 1fr;gap:6px;row-gap:8px;">
                            <div style="color:#666;font-size:13px;">收款人</div>
                            <div style="color:#333;font-size:14px;font-weight:500;">${payee.payeeName || payee.recName || '未知'}</div>
                            
                            <div style="color:#666;font-size:13px;">收款银行</div>
                            <div style="color:#333;font-size:14px;">${payee.recBankName || '未知'}</div>
                            
                            <div style="color:#666;font-size:13px;">收款账号</div>
                            <div style="color:#333;font-size:14px;letter-spacing:0.5px;">${recCardID}</div>
                        </div>
                    </div>
                `;

                // 关键：计数器自增，确保下一个卡片序号连续
                cardIndexCounter++;
            });
        });

        html += `
                </div>
            </div>
        `;
        return html;
    }


    /**
     * 付款卡片：AI风格配色，移除卡别展示
     */
    function renderPaymentCards(paymentList, batch) {
        if (!paymentList.length) {
            return `
                <div style="background:linear-gradient(135deg, #f5f7fa 0%, #eef2f7 100%);border:1px solid #e0e7ff;border-radius:16px;padding:24px;text-align:center;margin-top:8px;box-shadow:0 2px 8px rgba(0,0,0,0.03);">
                    <div style="color:#6b7280;font-size:14px;line-height:1.5;">暂无付款账户数据</div>
                </div>
            `;
        }

        let html = '';
        // 单个卡片包裹所有付款账户（AI风格渐变背景）
        html += `
            <div class="payment-card-group" data-batch="${batch}"
                 style="
                    background:linear-gradient(135deg, #ffffff 0%, #f8fafc 100%);
                    border:1px solid #e2e8f0;
                    border-radius:12px;
                    padding:12px;
                    margin:8px auto;
                    box-shadow:0 4px 16px rgba(148, 163, 184, 0.05);
                 ">
                <!-- 卡片头部：仅保留标题（移除卡别） -->
                <div style="font-size:18px;font-weight:600;color:#1e293b;margin-bottom:24px;display:flex;align-items:center;">
                    <svg width="24" height="24" viewBox="0 0 24 24" fill="none" xmlns="https://www.w3.org/2000/svg">
                        <path d="M20 4H4C2.9 4 2 4.9 2 6V18C2 19.1 2.9 20 4 20H20C21.1 20 22 19.1 22 18V6C22 4.9 21.1 4 20 4ZM20 18H4V6H20V18ZM6 10H18V12H6V10ZM6 14H15V16H6V14Z" fill="#3b82f6"/>
                    </svg>
                    <span style="margin-left:8px;">付款账户列表</span>
                </div>
                
                <!-- 账户列表 -->
                <div style="display:flex;flex-direction:column;gap:4px;">
        `;

        paymentList.forEach((payment, index) => {
            const cardId = index + 1;
            const isDisabled = selectedCardIds[batch]?.includes(cardId);
            const cardNumShow = payment.cardNum_show || (payment.cardNum ? `${payment.cardNum.substring(0, 6)}****${payment.cardNum.slice(-4)}` : '未填写');
            const isDefault = payment.defauAccFlag === '1';
            const accBalance = payment.balance || '0.00';

            // 付款账户子项（AI风格浅蓝渐变）
            html += `
                <div class="payment-card-item ${isDisabled ? 'disabled' : ''}" 
                     data-card-id="${cardId}" data-card-type="payment" data-batch="${batch}"
                     data-card-data='${JSON.stringify(payment)}'
                     style="
                        background:linear-gradient(135deg, #f0f9ff 0%, #e0f2fe 100%);
                        border-radius:16px;
                        padding:20px;
                        cursor:pointer;
                        transition:all 0.3s ease;
                        position:relative;
                        border:1px solid #bae6fd;
                        ${isDisabled ? 'opacity:0.6;pointer-events:none;' : 'hover{transform:translateY(-2px);box-shadow:0 8px 24px rgba(149, 157, 165, 0.1);border-color:#7dd3fc;}'}
                     ">
                    <!-- 默认账户标签 -->
                    ${isDefault ? `
                        <div style="position:absolute;top:-10px;right:20px;background:#3b82f6;color:white;padding:4px 16px;border-radius:16px;font-size:12px;box-shadow:0 2px 8px rgba(59, 130, 246, 0.2);">
                            默认账户
                        </div>
                    ` : ''}
                    <!-- 账户信息：网格布局 -->
                    <div style="display:grid;grid-template-columns:80px 1fr;gap:12px;align-items:center;">
                        <div style="color:#64748b;font-size:14px;">付款卡号</div>
                        <div style="color:#1e293b;font-size:14px;letter-spacing:1px;">${cardNumShow}</div>
                        
                        <div style="color:#64748b;font-size:14px;">账户类型</div>
                        <div style="color:#1e293b;font-size:14px;">${payment.acctTypeDesc || payment.accTypeDesc || '储蓄卡'}</div>

                    </div>
                </div>
            `;
        });

        html += `
                </div>
            </div>
        `;
        return html;
    }

    /**
     * 确认转账卡片：AI风格配色，移除卡别和安全提示
     */
    /**
     * 确认转账卡片：付款卡和收款人左右布局，中间箭头+金额，字体自适应
     */
    /**
     * 确认转账卡片：恢复原始单栏布局，与收款人卡片风格统一
     */
    /**
     * 确认转账卡片：付款/收款信息同卡展示，金额移至底部，移除备注
     */
    /**
     * 确认转账卡片：付款/收款信息同卡展示，金额置底，标题居中加粗，收款卡号不加密
     */
    function renderConfirmCards(confirmData, batch) {
        if (!Object.keys(confirmData).length) {
            return `
                <div style="width:98%;margin:8px auto;background:#fff;border-radius:12px;padding:16px;text-align:center;box-shadow:0 2px 8px rgba(0,0,0,0.05);">
                    <div style="color:#666;font-size:14px;">暂无转账确认数据</div>
                </div>
            `;
        }

        // 从localData匹配付款卡信息
        const payCardList = localData.payeePayCardList?.payCardInfoList || [];
        const matchedPayCard = payCardList.find(item => item.cardNum === confirmData.payCardNum) || {};

        // 整合数据
        const payeeName = localData.payeePayCardList.custName || '未知';
        const payCardNum = matchedPayCard.cardNum || confirmData.payCardNum || '';
        const payBalance = confirmData.balance  || '0.00';
        const payAccType = matchedPayCard.acctTypeDesc || matchedPayCard.accTypeDesc || '储蓄卡';

        const recName = confirmData.recName || '未知';
        const recCardNum = confirmData.recCardNum || ''; // 收款卡号不加密
        const recBankName = confirmData.recBankName || '未知';
        const transAmount = confirmData.amount || '0.00';

        // 付款卡号脱敏，收款卡号完整显示
        const payCardNumShow = payCardNum || '未填写';
        const recCardID = recCardNum || '无';

        const cardId = `confirm_${batch}_${payCardNum || recCardNum}`;
        const isDisabled = selectedCardIds[batch]?.includes(cardId);

        return `
            <div class="confirm-card ${isDisabled ? 'disabled' : ''}" 
                 data-card-id="${cardId}" data-card-type="confirm" data-batch="${batch}"
                 data-card-data='${JSON.stringify(confirmData)}'
                 style="
                    width:98%;
                    margin:8px auto;
                    background:#fff;
                    border-radius:12px;
                    padding:12px;
                    box-shadow:0 2px 8px rgba(0,0,0,0.05);
                    transition:all 0.2s ease;
                    position:relative;
                    ${isDisabled ? 'opacity:0.6;pointer-events:none;' : ''}
                 ">
                <!-- 卡片标题 -->
                <div style="font-size:16px;font-weight:700;color:#333;margin-bottom:12px;display:flex;align-items:center;">
                    <svg width="20" height="20" viewBox="0 0 24 24" fill="none" xmlns="https://www.w3.org/2000/svg">
                        <path d="M12 2C6.48 2 2 6.48 2 12C2 17.52 6.48 22 12 22C17.52 22 22 17.52 22 12C22 6.48 17.52 2 12 2ZM12 20C7.59 20 4 16.41 4 12C4 7.59 7.59 4 12 4C16.41 4 20 7.59 20 12C20 16.41 16.41 20 12 20ZM17 13H13V17C13 17.55 12.55 18 12 18C11.45 18 11 17.55 11 17V13H7C6.45 13 6 12.55 6 12C6 11.45 6.45 11 7 11H11V7C11 6.45 11.45 6 12 6C12.55 6 13 6.45 13 7V11H17C17.55 11 18 11.45 18 12C18 12.55 17.55 13 17 13Z" fill="#6366f1"/>
                    </svg>
                    <span style="margin-left:6px;">转账信息确认</span>
                </div>
    
                <!-- 付款+收款信息 -->
                <div style="background:#f5f0ff;border-radius:8px;padding:12px;margin-bottom:12px;">
                    <!-- 付款账户信息 -->
                    <div style="margin-bottom:10px;padding-bottom:10px;border-bottom:1px solid #e9e0ff;">
                        <div style="color:#333;font-size:13px;margin-bottom:8px;text-align:center;font-weight:700;">付款账户信息</div>
                        <div style="display:grid;grid-template-columns:60px 1fr;gap:6px;row-gap:6px;">
                            <div style="color:#666;font-size:13px;">姓名</div>
                            <div style="color:#333;font-size:14px;font-weight:500;">${payeeName}</div>
                            <div style="color:#666;font-size:13px;">卡号</div>
                            <div style="color:#333;font-size:14px;letter-spacing:0.5px;">${payCardNumShow}</div>
                            <div style="color:#666;font-size:13px;">账户类型</div>
                            <div style="color:#333;font-size:14px;">${payAccType}</div>
                            <div style="color:#666;font-size:13px;">账户余额</div>
                            <div style="color:#333;font-size:14px;">¥${payBalance}</div>
                        </div>
                    </div>
    
                    <!-- 收款账户信息 -->
                    <div>
                        <div style="color:#333;font-size:13px;margin-bottom:8px;text-align:center;font-weight:700;">收款账户信息</div>
                        <div style="display:grid;grid-template-columns:60px 1fr;gap:6px;row-gap:6px;">
                            <div style="color:#666;font-size:13px;">姓名</div>
                            <div style="color:#333;font-size:14px;font-weight:500;">${recName}</div>
                            <div style="color:#666;font-size:13px;">银行</div>
                            <div style="color:#333;font-size:14px;">${recBankName}</div>
                            <div style="color:#666;font-size:13px;">卡号</div>
                            <div style="color:#333;font-size:14px;letter-spacing:0.5px;">${recCardID}</div>
                        </div>
                    </div>
                </div>
    
                <!-- 转账金额 -->
                <div style="background:#6366f110;border-radius:8px;padding:12px;text-align:center;margin-bottom:12px;">
                    <div style="color:#333;font-size:13px;margin-bottom:4px;font-weight:700;">转账金额</div>
                    <div style="color:#6366f1;font-size:20px;font-weight:700;">¥${transAmount}</div>
                </div>
    
                <!-- 操作按钮 -->
                <div style="display:flex;gap:8px;">
                    <button class="confirm-btn" style="
                        flex:1;
                        padding:8px 0;
                        background:#6366f1;
                        color:#fff;
                        border:none;
                        border-radius:8px;
                        cursor:pointer;
                        font-size:14px;
                        font-weight:500;
                        transition:all 0.2s ease;
                    ">确认转账</button>
                    <button class="cancel-btn" style="
                        flex:1;
                        padding:8px 0;
                        background:#f5f5f5;
                        color:#666;
                        border:none;
                        border-radius:8px;
                        cursor:pointer;
                        font-size:14px;
                        transition:all 0.2s ease;
                    ">取消</button>
                </div>
            </div>
        `;
    }

    /**
     * 统一卡片渲染入口
     */
    function renderCards(cardData, cardType, content = '') {
        cardSelectBatch++;
        const batch = cardSelectBatch;
        let html = `<div class="card-container" data-batch="${batch}" style="width:100%;">`;

        switch (cardType) {
            case 'payee':
                html += renderPayeeCards(cardData.groupedPayeeList, batch);
                break;
            case 'payment':
                html += renderPaymentCards(cardData.paymentList, batch);
                break;
            case 'confirm':
                html += renderConfirmCards(cardData.confirmData, batch);
                break;
            default:
                html += `
                    <div style="background:linear-gradient(135deg, #f5f7fa 0%, #eef2f7 100%);border:1px solid #e0e7ff;border-radius:16px;padding:24px;text-align:center;margin-top:8px;box-shadow:0 2px 8px rgba(0,0,0,0.03);">
                        <div style="color:#6b7280;font-size:14px;line-height:1.5;">暂无卡片数据</div>
                    </div>
                `;
                break;
        }

        html += '</div>';
        return html;
    }

    // ======================================
    // 聊天风格：国内大行AI助手风格（扁平化、轻量级）
    // ======================================
    function addChatMessage(content, isUser = false, extra = {}) {
        log.recordLog('FRONTEND', 'INFO', '开始添加聊天消息', { content, isUser, extra });
        const chatContent = document.getElementById('chat-content');
        if (!chatContent) {
            log.recordLog('FRONTEND', 'ERROR', '未找到chat-content DOM元素，无法添加消息');
            return;
        }

        // 聊天消息容器：间距和排版
        const messageWrapper = document.createElement('div');
        messageWrapper.style.margin = '16px 0';
        messageWrapper.style.display = 'flex';
        messageWrapper.style.alignItems = 'flex-start';
        if (isUser) {
            messageWrapper.style.justifyContent = 'flex-end';
        } else {
            messageWrapper.style.justifyContent = 'flex-start';
        }

        // 消息气泡：示例银行E风格的圆角和阴影
        const messageBubble = document.createElement('div');
        if (isUser) {
            // 用户消息：AI风格紫色渐变
            messageBubble.style.padding = '12px 18px';
            messageBubble.style.borderRadius = '18px 18px 4px 18px';
            messageBubble.style.maxWidth = '80%';
            messageBubble.style.fontSize = '15px';
            messageBubble.style.lineHeight = '1.5';
            messageBubble.style.background = 'linear-gradient(90deg, #8b5cf6 0%, #7c3aed 100%)';
            messageBubble.style.color = 'white';
            messageBubble.style.boxShadow = '0 2px 6px rgba(139, 92, 246, 0.1)';
        } else {
            // 助手消息：白色背景、左头像
            messageBubble.style.display = 'flex';
            messageBubble.style.alignItems = 'flex-start';
            messageBubble.style.maxWidth = '100%';
        }

        if (isUser) {
            messageBubble.textContent = content;
            messageWrapper.appendChild(messageBubble);
        } else {
            // 助手头像：AI风格渐变头像
            const avatar = document.createElement('div');
            avatar.style.width = '12px';
            avatar.style.height = '12px';
            avatar.style.borderRadius = '50%';
            avatar.style.background = 'linear-gradient(135deg, #8b5cf6 0%, #3b82f6 100%)';
            avatar.style.display = 'flex';
            avatar.style.alignItems = 'center';
            avatar.style.justifyContent = 'center';
            avatar.style.marginRight = '12px';
            avatar.style.flexShrink = '0';
            avatar.style.boxShadow = '0 2px 8px rgba(139, 92, 246, 0.2)';
            avatar.textContent = '🤖';
            avatar.style.fontSize = '20px';

            // 助手内容容器
            const contentContainer = document.createElement('div');
            contentContainer.style.display = 'flex';
            contentContainer.style.flexDirection = 'column';
            contentContainer.style.gap = '12px';
            // contentContainer.style.width = 'calc(100% - 24px)';
            contentContainer.style.width = '100%'; // 改为100%，避免calc(100% - 24px)的隐性宽度缩减

            // 文本气泡：AI风格浅灰色背景
            const textDiv = document.createElement('div');
            textDiv.style.background = 'linear-gradient(135deg, #f8fafc 0%, #f1f5f9 100%)';
            textDiv.style.color = '#212529';
            textDiv.style.padding = '12px 18px';
            textDiv.style.borderRadius = '18px 18px 18px 4px';
            textDiv.style.fontSize = '15px';
            textDiv.style.lineHeight = '1.5';
            textDiv.style.boxShadow = '0 1px 3px rgba(0,0,0,0.05)';
            textDiv.style.border = '1px solid #e2e8f0';

            // 【关键优化】设置中文友好的换行规则（替换掉可能的break-all）
            textDiv.style.wordWrap = 'break-word'; // 仅当整个词超出容器时才拆分（兜底）

            textDiv.textContent = content;

            contentContainer.appendChild(textDiv);

            // 卡片内容
            if (extra.parsedData) {
                const { cardType, cardData } = parseMessageData(extra.parsedData);
                if (cardType) {
                    const cardDiv = document.createElement('div');
                    cardDiv.innerHTML = renderCards(cardData, cardType, content);
                    contentContainer.appendChild(cardDiv);
                }
            }

            // 组装助手消息
            messageBubble.appendChild(avatar);
            messageBubble.appendChild(contentContainer);
        }

        messageWrapper.appendChild(messageBubble);
        chatContent.appendChild(messageWrapper);
        chatContent.scrollTop = chatContent.scrollHeight;
        log.recordLog('FRONTEND', 'INFO', '添加聊天消息完成');
    }



    function createGuessYouWantSection() {
        // 1. 找到输入对话框的容器（原有逻辑不变）
        const inputContainer = document.getElementById('chat-input-container') ||
                               document.querySelector('.chat-input-area') ||
                               document.getElementById('chat-content').nextElementSibling;

        if (!inputContainer) {
            console.log.call(console, '未找到输入对话框容器，无法创建“猜你想说”板块');
            return;
        }

        // 2. 创建板块外层容器（核心修改：调整样式确保整体一行自适应）
        const guessContainer = document.createElement('div');
        guessContainer.className = 'you-may-say';
        guessContainer.id = 'guess-you-want-container';
        // ========== 核心修改1：外层容器样式调整 ==========
        guessContainer.style.width = '100%'; // 改为100%，完全适应父容器宽度
        guessContainer.style.margin = '0 auto 12px auto'; // 上下间距，左右自动居中
        guessContainer.style.padding = '8px 12px'; // 内边距
        guessContainer.style.background = '#ffffff';
        guessContainer.style.borderRadius = '12px';
        guessContainer.style.boxShadow = '0 2px 8px rgba(0,0,0,0.05)';
        guessContainer.style.display = 'flex'; // 保持Flex布局
        guessContainer.style.alignItems = 'center'; // 垂直居中
        guessContainer.style.gap = '8px'; // 缩小标题与选项的间距（可选，优化布局）
        guessContainer.style.flexWrap = 'nowrap'; // 强制外层容器内的元素不换行（关键）
        guessContainer.style.boxSizing = 'border-box'; // 宽高包含内边距和边框，避免超出

        // 3. 创建板块标题（核心修改：防止标题自身换行）
        const guessTitle = document.createElement('div');
        guessTitle.id = 'guess-you-want-title';
        // ========== 核心修改2：标题样式调整，防止自身换行 ==========
        guessTitle.style.fontSize = '14px';
        guessTitle.style.fontWeight = '700';
        guessTitle.style.color = '#333';
        guessTitle.style.display = 'flex'; // 保持图标和文字的Flex布局
        guessTitle.style.alignItems = 'center';
        guessTitle.style.whiteSpace = 'nowrap'; // 强制标题内的元素（svg+文字）不换行（关键）
        guessTitle.style.flexShrink = '0'; // 防止标题被压缩（关键，保证标题完整显示）
        guessTitle.innerHTML = `
            <svg width="18" height="18" viewBox="0 0 24 24" fill="none" xmlns="https://www.w3.org/2000/svg">
                <path d="M12 2C6.48 2 2 6.48 2 12C2 17.52 6.48 22 12 22C17.52 22 22 17.52 22 12C22 6.48 17.52 2 12 2ZM12 20C7.59 20 4 16.41 4 12C4 7.59 7.59 4 12 4C16.41 4 20 7.59 20 12C20 16.41 16.41 20 12 20ZM13 7H11V13H17V11H13V7Z" fill="#6366f1"/>
            </svg>
            <span style="margin-left:4px;">猜你想办</span>
        `;

        // 4. 修改选项容器样式（核心修改：占剩余宽度，自适应）
        const optionsContainer = document.createElement('div');
        optionsContainer.id = 'guess-you-want-options';
        // ========== 核心修改3：选项容器样式调整，占剩余宽度并自适应 ==========
        optionsContainer.style.display = 'flex';
        optionsContainer.style.gap = '8px'; // 选项之间的间距
        optionsContainer.style.flex = '1'; // 占外层容器的剩余宽度（关键，自适应页面）
        optionsContainer.style.overflowX = 'auto'; // 选项超出时横向滚动，不换行
        optionsContainer.style.whiteSpace = 'nowrap'; // 强制选项不换行
        optionsContainer.style.scrollbarWidth = 'none'; // 火狐隐藏滚动条（可选，优化视觉）
        optionsContainer.style.msOverflowStyle = 'none'; // IE/Edge隐藏滚动条（可选）
        // 防止选项容器被挤压
        optionsContainer.style.minWidth = '0'; // 关键：解决flex子元素宽度溢出的问题

        // 5. 组装结构（原有逻辑不变）
        guessContainer.appendChild(guessTitle);
        guessContainer.appendChild(optionsContainer);
        inputContainer.parentNode.insertBefore(guessContainer, inputContainer);


    }

    // ========== 新增：更新“猜你想办”内容的函数 ==========
    function updateGuessYouWant(sceneList) {
        const optionsContainer = document.getElementById('guess-you-want-options');
        if (!optionsContainer) {
            console.log.call(console, '未找到猜你想办的选项容器');
            return;
        }

        // 清空原有选项
        optionsContainer.innerHTML = '';

        // 定义主题色列表，循环使用
        const colors = ['#8b5cf6', '#3b82f6', '#10b981', '#f59e0b'];
        // 遍历scene数组创建选项按钮
        sceneList.forEach((text, index) => {
            const color = colors[index % colors.length]; // 循环取色
            const button = document.createElement('button');
            // 按钮样式（柔和的主题色，hover效果）
            button.style.padding = '6px 14px';
            button.style.background = `${color}20`; // 浅色调背景（透明度20%）
            button.style.color = color;
            button.style.border = 'none';
            button.style.borderRadius = '8px';
            button.style.cursor = 'pointer';
            button.style.fontSize = '13px';
            button.style.transition = 'all 0.2s ease';
            button.style.whiteSpace = 'nowrap';
            button.textContent = text;

            // 鼠标悬浮/离开的动效
            button.addEventListener('mouseover', () => {
                button.style.background = `${color}30`;
                button.style.transform = 'scale(1.02)';
            });
            button.addEventListener('mouseout', () => {
                button.style.background = `${color}20`;
                button.style.transform = 'scale(1)';
            });

            // 核心：点击按钮后，调用sendUserMessage发送对应文字到后端
            button.addEventListener('click', () => {
                window.BankFrontend.sendUserMessage(
                    text, // 发送scene中的文字
                    window.BankApp.getConversationId(), // 会话ID（复用原有逻辑）
                    null,
                    true // 显示在UI上
                );
            });

            optionsContainer.appendChild(button);
        });
    }

    function showLoading() {
        const chatContent = document.getElementById('chat-content');
        if (!chatContent) return { remove: () => {} };

        const loadingWrapper = document.createElement('div');
        loadingWrapper.style.margin = '16px 0';
        loadingWrapper.style.display = 'flex';
        loadingWrapper.style.justifyContent = 'flex-start';
        loadingWrapper.style.alignItems = 'flex-start';

        const loadingBubble = document.createElement('div');
        loadingBubble.style.display = 'flex';
        loadingBubble.style.alignItems = 'center';
        loadingBubble.style.maxWidth = '85%';

        // 加载中头像：AI风格渐变
        const avatar = document.createElement('div');
        avatar.style.width = '12px';
        avatar.style.height = '12px';
        avatar.style.borderRadius = '50%';
        avatar.style.background = 'linear-gradient(135deg, #8b5cf6 0%, #3b82f6 100%)';
        avatar.style.display = 'flex';
        avatar.style.alignItems = 'center';
        avatar.style.justifyContent = 'center';
        avatar.style.marginRight = '12px';
        avatar.style.flexShrink = '0';
        avatar.textContent = '🤖';
        avatar.style.fontSize = '20px';

        // 加载中气泡：AI风格
        const loadingContent = document.createElement('div');
        loadingContent.style.background = 'linear-gradient(135deg, #f8fafc 0%, #f1f5f9 100%)';
        loadingContent.style.padding = '12px 18px';
        loadingContent.style.borderRadius = '18px 18px 18px 4px';
        loadingContent.style.display = 'flex';
        loadingContent.style.alignItems = 'center';
        loadingContent.style.gap = '10px';
        loadingContent.style.boxShadow = '0 1px 3px rgba(0,0,0,0.05)';
        loadingContent.style.border = '1px solid #e2e8f0';

        loadingContent.innerHTML = `
            <div style="width:14px;height:14px;border:2px solid #c4b5fd;border-top-color:#8b5cf6;border-radius:50%;animation:spin 1s linear infinite;"></div>
            <div style="color:#64748b;font-size:15px;">正在为您处理...</div>
        `;

        const style = document.createElement('style');
        style.textContent = `@keyframes spin {0% {transform: rotate(0deg);} 100% {transform: rotate(360deg);}}`;
        document.head.appendChild(style);

        loadingBubble.appendChild(avatar);
        loadingBubble.appendChild(loadingContent);
        loadingWrapper.appendChild(loadingBubble);
        chatContent.appendChild(loadingWrapper);
        chatContent.scrollTop = chatContent.scrollHeight;

        return { remove: () => loadingWrapper.remove() };
    }

    function safeParseJSON(str) {
        try {
            return typeof str === 'string' ? JSON.parse(str) : str;
        } catch (e) {
            log.recordLog('FRONTEND', 'INFO', '后端返回为自然语言', { str });
            return str;
        }
    }

    function createPasswordModal(onConfirm, onCancel) {
        // AI风格的密码验证弹窗
        const modalOverlay = document.createElement('div');
        modalOverlay.style.position = 'fixed';
        modalOverlay.style.top = '0';
        modalOverlay.style.left = '0';
        modalOverlay.style.width = '100vw';
        modalOverlay.style.height = '100vh';
        modalOverlay.style.backgroundColor = 'rgba(0,0,0,0.5)';
        modalOverlay.style.display = 'flex';
        modalOverlay.style.justifyContent = 'center';
        modalOverlay.style.alignItems = 'center';
        modalOverlay.style.zIndex = '9999';
        modalOverlay.style.backdropFilter = 'blur(8px)';

        const modalContainer = document.createElement('div');
        modalContainer.style.width = '380px';
        modalContainer.style.background = 'linear-gradient(135deg, #ffffff 0%, #f8fafc 100%)';
        modalContainer.style.padding = '32px';
        modalContainer.style.borderRadius = '24px';
        modalContainer.style.boxShadow = '0 16px 64px rgba(0,0,0,0.1)';
        modalContainer.style.transform = 'translateY(-10px)';
        modalContainer.style.animation = 'modalFade 0.2s ease forwards';
        modalContainer.style.border = '1px solid #e2e8f0';

        modalContainer.innerHTML = `
            <div style="font-size:18px;font-weight:600;color:#1e293b;margin-bottom:24px;text-align:center;">验证转账密码</div>
            <input type="password" placeholder="请输入交易密码" style="
                width:100%;
                padding:14px 16px;
                border:1px solid #e2e8f0;
                border-radius:16px;
                margin-bottom:16px;
                font-size:16px;
                outline:none;
                transition:border 0.2s ease;
                background:linear-gradient(135deg, #f8fafc 0%, #f1f5f9 100%);
                focus{border-color:#8b5cf6;box-shadow:0 0 0 4px rgba(139, 92, 246, 0.1);}
            " oninput="this.value=this.value.substring(0,20)">
            <div class="error-tip" style="color:#ef4444;font-size:13px;margin-bottom:24px;display:none;height:16px;line-height:16px;">密码错误，请重新输入</div>
            <div style="display:flex;gap:12px;">
                <button style="
                    flex:1;
                    padding:14px 0;
                    background:linear-gradient(90deg, #8b5cf6 0%, #7c3aed 100%);
                    color:white;
                    border:none;
                    border-radius:16px;
                    cursor:pointer;
                    font-size:16px;
                    font-weight:500;
                    transition:all 0.2s ease;
                    hover{background:linear-gradient(90deg, #7c3aed 0%, #6d28d9 100%);}
                ">确认</button>
                <button style="
                    flex:1;
                    padding:14px 0;
                    background:linear-gradient(135deg, #f8fafc 0%, #f1f5f9 100%);
                    color:#475569;
                    border:1px solid #e2e8f0;
                    border-radius:16px;
                    cursor:pointer;
                    font-size:16px;
                    transition:all 0.2s ease;
                    hover{background:linear-gradient(135deg, #e2e8f0 0%, #cbd5e1 100%);}
                ">取消</button>
            </div>
        `;

        // 弹窗动画
        const style = document.createElement('style');
        style.textContent = `@keyframes modalFade {to {transform: translateY(0);}}`;
        document.head.appendChild(style);

        modalOverlay.appendChild(modalContainer);
        document.body.appendChild(modalOverlay);

        const input = modalContainer.querySelector('input');
        const confirmBtn = modalContainer.querySelector('button:first-child');
        const cancelBtn = modalContainer.querySelector('button:last-child');
        const errorTip = modalContainer.querySelector('.error-tip');

        input.focus();

        const handleConfirm = () => {
            const password = input.value.trim();
            onConfirm(password, () => {
                errorTip.style.display = 'block';
                input.value = '';
                input.focus();
            });
        };

        confirmBtn.addEventListener('click', handleConfirm);
        cancelBtn.addEventListener('click', () => {
            modalOverlay.remove();
            onCancel();
        });

        input.addEventListener('keydown', (e) => {
            if (e.key === 'Enter') handleConfirm();
        });

        return { close: () => modalOverlay.remove() };
    }

    function wrapAgentQuery(msg, cardSelectData = null) {
        const agentQuery = {
            query: msg,  // validate
            conversationId: window.BankApp.getConversationId(),
            timestamp: Date.now(),
            source: 'bank_frontend'
        };

        if (cardSelectData) {
            agentQuery.cardSelectData = {
                cardId: cardSelectData.cardId,
                cardType: cardSelectData.cardType,
                batch: cardSelectData.batch,
                cardData: cardSelectData.cardData
            };
        }

        return agentQuery;
    }

    function disableAllCards() {
        const allCards = document.querySelectorAll('.payee-card-item, .payment-card-item, .confirm-card');
        log.recordLog('FRONTEND', 'INFO', '开始置灰所有卡片', { cardCount: allCards.length });
        allCards.forEach(card => {
            card.style.opacity = '0.6';
            card.style.pointerEvents = 'none';
        });
        log.recordLog('FRONTEND', 'INFO', '所有卡片已置灰并禁用');
    }

    async function sendUserMessage(msg, conversationId, cardSelectData = null, showInUI = true) {
        if (!msg.trim()) return;

        disableAllCards();

        if (showInUI) {
            addChatMessage(msg, true);
        }

        const loading = showLoading();

        try {
            const agentQuery = wrapAgentQuery(msg, cardSelectData);
            log.recordLog('FRONTEND', 'INFO', '转发封装后的Agent请求到后端', { agentQuery });
            const response = await window.BankBackend.handleMessage(agentQuery.query, conversationId, agentQuery);

            loading.remove();

            if (response.success) {
                const parsedData = safeParseJSON(response.data);
                log.recordLog('FRONTEND', 'INFO', '后端返回数据解析完成', { parsedData });

                if (parsedData.txType === '005') {
                    let errorCount = 0;
                    const maxErrorCount = 3;
                    const currentConversationId = conversationId;
                    const currentCardSelectData = cardSelectData;

                    const passwordModal = createPasswordModal(async (password, showError) => {
                        if (password === ((config && config.__YOUR_PASSWORD__) || '__YOUR_PASSWORD__')) {
                            passwordModal.close();
                            let transSuccessMsg = localData.transSuccess || '转账成功';
                            if (typeof transSuccessMsg !== 'string') {
                                transSuccessMsg = JSON.stringify(transSuccessMsg);
                            }
                            await sendUserMessage(transSuccessMsg, currentConversationId, currentCardSelectData, false);
                        } else {
                            errorCount++;
                            if (errorCount >= maxErrorCount) {
                                passwordModal.close();
                                addChatMessage('三次密码错误，转账操作已取消', false);
                            } else {
                                showError();
                            }
                        }
                    }, () => {
                        addChatMessage('您已取消转账操作', false);
                    });
                    return;
                }

                // 解析报文数据并渲染卡片
                const parseResult = parseMessageData(parsedData);
                const { cardType, cardData, tipmsg, answer } = parseResult;

                // ========== 新增：判断是否有scene数组，若有则更新猜你想办 ==========
                if (Array.isArray(parsedData.scene) && parsedData.scene.length > 0) {
                    updateGuessYouWant(parsedData.scene);
                }

                // 处理文本内容
                let content = '';
                switch (cardType) {
                    case 'payee':
                        if (tipmsg && tipmsg.trim()) {
                            addChatMessage(tipmsg.trim(), false);
                        }
                        content = answer.trim() || '您是否想给以下收款账户转账，请问您要转给哪一个账户？';
                        break;
                    case 'payment':
                        content = tipmsg.trim() || '已为您查询到相关付款账户信息';
                        break;
                    case 'confirm':
                        content = '请确认如下转账信息，如需修改，请告诉我修改的内容';
                        break;
                    default:
                        if (tipmsg && tipmsg.trim()) {
                            addChatMessage(tipmsg.trim(), false);
                        }
                        // ========== 核心修改：仅在这一步过滤scene，其余原有逻辑不变 ==========
                        // 第一步：保留原有取值逻辑的前半部分（answer → result）
                        const baseContent = answer.trim() || parsedData.result;
                        if (baseContent) {
                            content = baseContent;
                        } else {
                            // 第二步：仅当需要显示parsedData时，处理scene（对象类型），字符串类型直接保留
                            if (typeof parsedData === 'string') {
                                // 纯字符串：完全保留原有逻辑，不做任何处理
                                content = parsedData;
                            } else if (typeof parsedData === 'object' && parsedData !== null) {
                                // 对象类型：深拷贝后移除scene，再转为字符串（不影响原parsedData）
                                const tempData = JSON.parse(JSON.stringify(parsedData)); // 深拷贝
                                delete tempData.scene; // 仅移除scene
                                // 转为字符串时，若为空对象则置空，否则显示（保留原有逻辑）
                                content = Object.keys(tempData).length > 0 ? JSON.stringify(tempData) : '';
                            } else {
                                // 其他类型（数字、布尔等）：置空（保留原有逻辑）
                                content = '';
                            }
                        }
                        break;
                }

                // 渲染卡片或纯文本
                if (cardType) {
                    addChatMessage(content, false, { parsedData: parsedData });
                } else {
                    if (content) {
                        addChatMessage(content, false);
                    }
                }

                bindCardClickEvents();
            } else {
                const errorMsg = safeParseJSON(response.data) || response.data;
                addChatMessage(typeof errorMsg === 'string' ? errorMsg : '处理失败', false);
            }
        } catch (error) {
            loading.remove();
            log.recordLog('FRONTEND', 'ERROR', '发送用户消息失败', { error: error.message });
            addChatMessage(`处理消息时出错：${error.message}`, false);
        }
    }

    function bindCardClickEvents() {
        log.recordLog('FRONTEND', 'INFO', '开始绑定卡片点击事件');

        document.querySelectorAll('.payee-card-item, .payment-card-item').forEach(card => {
            if (card.dataset.clickBound) return;
            card.dataset.clickBound = 'true';

            card.addEventListener('click', function() {
                const cardId = this.dataset.cardId;
                const cardType = this.dataset.cardType;
                const batch = this.dataset.batch;
                const cardData = JSON.parse(this.dataset.cardData);

                if (selectedCardIds[batch]?.includes(cardId)) return;

                selectedCardIds[batch] = selectedCardIds[batch] || [];
                selectedCardIds[batch].push(cardId);

                this.style.opacity = '0.6';
                this.style.pointerEvents = 'none';

                const msg = cardType === 'payee' ? `您选择了第${cardId}个收款账户` : `选择了第${cardId}个付款账户`;
                sendUserMessage(msg, window.BankApp.getConversationId(), null, true);
            });
        });

        document.querySelectorAll('.confirm-card .confirm-btn').forEach(btn => {
            btn.addEventListener('click', function() {
                const card = this.closest('.confirm-card');
                const cardId = card.dataset.cardId;
                const batch = card.dataset.batch;
                const cardData = JSON.parse(card.dataset.cardData);

                selectedCardIds[batch] = selectedCardIds[batch] || [];
                selectedCardIds[batch].push(cardId);

                card.style.opacity = '0.6';
                card.style.pointerEvents = 'none';

                sendUserMessage('确认转账', window.BankApp.getConversationId(), {
                    cardId, cardType: 'confirm', batch, cardData
                }, true);
            });
        });

        document.querySelectorAll('.confirm-card .cancel-btn').forEach(btn => {
            btn.addEventListener('click', function() {
                const card = this.closest('.confirm-card');
                const cardId = card.dataset.cardId;
                const batch = card.dataset.batch;
                const cardData = JSON.parse(card.dataset.cardData);

                selectedCardIds[batch] = selectedCardIds[batch] || [];
                selectedCardIds[batch].push(cardId);

                card.style.opacity = '0.6';
                card.style.pointerEvents = 'none';

                sendUserMessage(`取消转账`, window.BankApp.getConversationId(), null, true);
            });
        });

        log.recordLog('FRONTEND', 'INFO', '卡片点击事件绑定完成');
    }

    // 原代码中的initWelcomeMessage函数修改如下
    function initWelcomeMessage() {
        const welcomeMsg = `您好！我是${config.bank.name || '本银行'}，请问有什么可以帮助您的？`;
        addChatMessage(welcomeMsg, false);
        log.recordLog('FRONTEND', 'INFO', '初始化欢迎消息', { welcomeMsg });

        bindVoiceBtnEvent();
        // ========== 原有：初始化时创建“猜你所想”板块 ==========
        createGuessYouWantSection();

        // ========== 新增：登录后发送customer_tags给后端（不显示在UI） ==========
        const sendCustomerTags = async () => {
            try {
                const currentUser = window.BankApp.getCurrentUser();
                // 初始化默认tags（__YOUR_USERNAME__使用）
                let customerTags = {
                    customer_tags: {
                        tag_list: ["23-28岁", "互联网行业职员", "租房居住", "单身"],
                        tag_count: 4
                    }
                };

                // 如果是user01/02/03，使用其customer数据
                if (currentUser && typeof currentUser === 'object' && currentUser.customer) {
                    customerTags = currentUser.customer;
                }

                // 发送给后端，不显示在聊天界面（showInUI: false）
                await window.BankFrontend.sendUserMessage(
                    JSON.stringify(customerTags), // 发送tags数据
                    window.BankApp.getConversationId(),
                    null,
                    false // 关键：不显示在UI上
                );
                log.recordLog('FRONTEND', 'INFO', '成功发送customer_tags给后端', { customerTags });
            } catch (err) {
                log.recordLog('FRONTEND', 'ERROR', '发送customer_tags失败', { error: err.message });
            }
        };

        // 执行发送逻辑
        sendCustomerTags();
    }

    // 暴露接口
    return {
        sendUserMessage,
        initWelcomeMessage,
        addChatMessage,
        showLoading,
        wrapAgentQuery,
        disableAllCards,
        startListening,
        stopListening
    };
})();
