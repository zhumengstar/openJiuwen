/**
 * Agent 模式对话页：同源代理 POST /api/v1/chat/stream（SSE）
 * 多 Excel：待办清单 + 逐个独立解析；侧栏会话 CRUD + 历史回放。
 */
(function () {
    'use strict';

    var GREETING = '您好！我是您的债券报价助手。请问，有什么可以帮您？';
    var messagesEl = null;
    var inputEl = null;
    var sendBtn = null;
    var attachBtn = null;
    var fileInput = null;
    var attachListEl = null;
    var sessionListEl = null;
    var sidebarEl = null;
    var shellEl = null;
    var backdropEl = null;
    var convId = null;
    var sessions = [];
    var streaming = false;
    /** @type {File[]} */
    var pendingFiles = [];

    function apiBase() {
        if (window.BondAuth && typeof window.BondAuth.apiBase === 'function') {
            return window.BondAuth.apiBase();
        }
        if (window.location && window.location.protocol && window.location.protocol.indexOf('http') === 0) {
            return window.location.origin + '/api';
        }
        // 非 http 预览时用相对路径，避免硬编码内网回环地址
        return '/api';
    }

    function persistConvId(id) {
        convId = id || null;
        try {
            if (convId) sessionStorage.setItem('bond_agent_conv_id', convId);
            else sessionStorage.removeItem('bond_agent_conv_id');
        } catch (e) { /* ignore */ }
    }

    function readStoredConvId() {
        try {
            return sessionStorage.getItem('bond_agent_conv_id');
        } catch (e) {
            return null;
        }
    }

    async function apiJson(path, options) {
        var resp = await fetch(apiBase() + path, Object.assign({
            credentials: 'same-origin',
            headers: { 'Content-Type': 'application/json', Accept: 'application/json' },
        }, options || {}));
        var payload = await resp.json().catch(function () { return null; });
        if (resp.status === 401) {
            if (window.BondAuth) window.BondAuth.redirectLogin();
            throw new Error('未登录或会话已过期');
        }
        if (!resp.ok) {
            var msg = (payload && (payload.message || payload.detail)) || ('HTTP ' + resp.status);
            throw new Error(typeof msg === 'string' ? msg : JSON.stringify(msg));
        }
        return payload;
    }

    async function fetchSessions() {
        var data = await apiJson('/v1/chat/sessions');
        sessions = (data && data.items) || [];
        return sessions;
    }

    async function createSession(title) {
        var data = await apiJson('/v1/chat/sessions', {
            method: 'POST',
            body: JSON.stringify({ title: title || '新对话' }),
        });
        return data && data.item ? data.item : null;
    }

    async function renameSession(id, title) {
        await apiJson('/v1/chat/sessions/' + encodeURIComponent(id), {
            method: 'PATCH',
            body: JSON.stringify({ title: title }),
        });
    }

    async function deleteSession(id) {
        await apiJson('/v1/chat/sessions/' + encodeURIComponent(id), {
            method: 'DELETE',
        });
    }

    async function fetchMessages(id) {
        var data = await apiJson('/v1/chat/sessions/' + encodeURIComponent(id) + '/messages');
        return (data && data.items) || [];
    }

    function renderSessionList() {
        if (!sessionListEl) return;
        sessionListEl.innerHTML = '';
        if (!sessions.length) {
            var empty = document.createElement('div');
            empty.className = 'agent-sidebar-empty';
            empty.textContent = '暂无会话，点击上方「新对话」开始';
            sessionListEl.appendChild(empty);
            return;
        }
        sessions.forEach(function (item) {
            var row = document.createElement('div');
            row.className = 'agent-session-item' + (item.id === convId ? ' is-active' : '');
            row.setAttribute('data-id', item.id);
            var title = document.createElement('div');
            title.className = 'agent-session-title';
            title.textContent = item.title || '新对话';
            title.title = item.title || '新对话';
            var actions = document.createElement('div');
            actions.className = 'agent-session-actions';
            var renameBtn = document.createElement('button');
            renameBtn.type = 'button';
            renameBtn.title = '重命名';
            renameBtn.innerHTML = '<i class="fas fa-pen"></i>';
            renameBtn.addEventListener('click', function (e) {
                e.stopPropagation();
                onRenameSession(item);
            });
            var delBtn = document.createElement('button');
            delBtn.type = 'button';
            delBtn.title = '删除';
            delBtn.className = 'is-danger';
            delBtn.innerHTML = '<i class="fas fa-trash"></i>';
            delBtn.addEventListener('click', function (e) {
                e.stopPropagation();
                onDeleteSession(item);
            });
            actions.appendChild(renameBtn);
            actions.appendChild(delBtn);
            row.appendChild(title);
            row.appendChild(actions);
            row.addEventListener('click', function () {
                if (streaming || item.id === convId) return;
                switchSession(item.id);
            });
            sessionListEl.appendChild(row);
        });
    }

    function clearMessages() {
        if (messagesEl) messagesEl.innerHTML = '';
    }

    function showGreeting() {
        clearMessages();
        appendBubble('assistant', GREETING);
    }

    async function loadHistory(id) {
        clearMessages();
        var items = await fetchMessages(id);
        if (!items.length) {
            appendBubble('assistant', GREETING);
            return;
        }
        items.forEach(function (m) {
            var role = m.role === 'user' ? 'user' : 'assistant';
            appendBubble(role, m.content || '');
        });
    }

    async function switchSession(id) {
        persistConvId(id);
        renderSessionList();
        closeSidebarMobile();
        try {
            await loadHistory(id);
        } catch (e) {
            clearMessages();
            var fail = appendBubble('assistant', '加载历史失败：' + (e.message || e));
            fail.wrap.classList.add('agent-msg-error');
        }
    }

    async function onNewChat() {
        if (streaming) return;
        try {
            var item = await createSession('新对话');
            if (!item || !item.id) throw new Error('创建失败');
            await fetchSessions();
            await switchSession(item.id);
        } catch (e) {
            alert('新建会话失败：' + (e.message || e));
        }
    }

    async function onRenameSession(item) {
        var next = window.prompt('会话名称', item.title || '新对话');
        if (next == null) return;
        next = String(next).trim();
        if (!next) return;
        try {
            await renameSession(item.id, next);
            await fetchSessions();
            renderSessionList();
        } catch (e) {
            alert('重命名失败：' + (e.message || e));
        }
    }

    async function onDeleteSession(item) {
        if (!window.confirm('确定删除会话「' + (item.title || item.id) + '」？记忆与历史将一并清除。')) {
            return;
        }
        try {
            await deleteSession(item.id);
            await fetchSessions();
            if (convId === item.id) {
                if (sessions.length) {
                    await switchSession(sessions[0].id);
                } else {
                    await onNewChat();
                }
            } else {
                renderSessionList();
            }
        } catch (e) {
            alert('删除失败：' + (e.message || e));
        }
    }

    async function ensureActiveSession() {
        await fetchSessions();
        var stored = readStoredConvId();
        var found = stored && sessions.some(function (s) { return s.id === stored; });
        if (found) {
            persistConvId(stored);
            await loadHistory(stored);
        } else if (sessions.length) {
            await switchSession(sessions[0].id);
        } else {
            await onNewChat();
        }
        renderSessionList();
    }

    function openSidebarMobile() {
        if (shellEl) shellEl.classList.add('sidebar-open');
        if (backdropEl) backdropEl.hidden = false;
    }

    function closeSidebarMobile() {
        if (shellEl) shellEl.classList.remove('sidebar-open');
        if (backdropEl) backdropEl.hidden = true;
    }

    function toggleSidebarMobile() {
        if (!shellEl) return;
        if (shellEl.classList.contains('sidebar-open')) closeSidebarMobile();
        else openSidebarMobile();
    }

    function refreshSessionsQuiet() {
        fetchSessions().then(renderSessionList).catch(function () { /* ignore */ });
    }

    function escapeHtml(s) {
        return String(s == null ? '' : s)
            .replace(/&/g, '&amp;')
            .replace(/</g, '&lt;')
            .replace(/>/g, '&gt;')
            .replace(/"/g, '&quot;');
    }

    function renderInline(s) {
        var out = escapeHtml(s);
        out = out.replace(/\*\*(.+?)\*\*/g, '<strong>$1</strong>');
        out = out.replace(/`([^`]+)`/g, '<code>$1</code>');
        return out;
    }

    function isTableSep(line) {
        return /^\|?\s*:?-+:?\s*(\|\s*:?-+:?\s*)+\|?\s*$/.test(String(line || '').trim());
    }

    function parseTableRow(line) {
        var t = String(line || '').trim();
        if (t.charAt(0) === '|') t = t.slice(1);
        if (t.charAt(t.length - 1) === '|') t = t.slice(0, -1);
        return t.split('|').map(function (c) { return c.trim(); });
    }

    /** 轻量 Markdown → HTML（表格 / 标题 / 列表 / 粗体） */
    function renderMarkdown(md) {
        var lines = String(md || '').replace(/\r\n/g, '\n').split('\n');
        var html = [];
        var i = 0;
        while (i < lines.length) {
            var line = lines[i];
            if (line.indexOf('|') >= 0 && i + 1 < lines.length && isTableSep(lines[i + 1])) {
                var headers = parseTableRow(line);
                i += 2;
                var rows = [];
                while (i < lines.length && lines[i].indexOf('|') >= 0 && !isTableSep(lines[i]) && String(lines[i]).trim()) {
                    rows.push(parseTableRow(lines[i]));
                    i++;
                }
                html.push('<div class="agent-md-table-wrap"><table class="agent-md-table"><thead><tr>');
                headers.forEach(function (h) {
                    html.push('<th>' + renderInline(h) + '</th>');
                });
                html.push('</tr></thead><tbody>');
                rows.forEach(function (r) {
                    html.push('<tr>');
                    for (var c = 0; c < headers.length; c++) {
                        html.push('<td>' + renderInline(r[c] || '') + '</td>');
                    }
                    html.push('</tr>');
                });
                html.push('</tbody></table></div>');
                continue;
            }
            if (/^###\s+/.test(line)) {
                html.push('<h4 class="agent-md-h">' + renderInline(line.replace(/^###\s+/, '')) + '</h4>');
                i++;
                continue;
            }
            if (/^##\s+/.test(line)) {
                html.push('<h3 class="agent-md-h">' + renderInline(line.replace(/^##\s+/, '')) + '</h3>');
                i++;
                continue;
            }
            if (/^#\s+/.test(line)) {
                html.push('<h3 class="agent-md-h">' + renderInline(line.replace(/^#\s+/, '')) + '</h3>');
                i++;
                continue;
            }
            if (/^[-*]\s+/.test(line)) {
                html.push('<ul class="agent-md-ul">');
                while (i < lines.length && /^[-*]\s+/.test(lines[i])) {
                    html.push('<li>' + renderInline(lines[i].replace(/^[-*]\s+/, '')) + '</li>');
                    i++;
                }
                html.push('</ul>');
                continue;
            }
            if (!String(line).trim()) {
                html.push('<div class="agent-md-spacer"></div>');
                i++;
                continue;
            }
            var para = [];
            while (
                i < lines.length &&
                String(lines[i]).trim() &&
                lines[i].indexOf('|') < 0 &&
                !/^#{1,3}\s/.test(lines[i]) &&
                !/^[-*]\s+/.test(lines[i])
            ) {
                para.push(lines[i]);
                i++;
            }
            if (para.length) {
                html.push('<p class="agent-md-p">' + renderInline(para.join('\n')).replace(/\n/g, '<br>') + '</p>');
            } else {
                i++;
            }
        }
        return html.join('');
    }

    function setBodyContent(bodyEl, text, asMarkdown) {
        if (!bodyEl) return;
        if (asMarkdown) {
            bodyEl.classList.add('is-markdown');
            bodyEl.innerHTML = renderMarkdown(text || '');
        } else {
            bodyEl.classList.remove('is-markdown');
            bodyEl.textContent = text || '';
        }
    }

    function formatElapsed(sec) {
        var m = Math.floor(sec / 60);
        var s = sec % 60;
        if (m <= 0) return s + ' 秒';
        return m + ' 分 ' + s + ' 秒';
    }

    /** 在消息气泡旁显示读秒 */
    function startWaitTimer(wrapEl, label) {
        var bar = document.createElement('div');
        bar.className = 'agent-wait-timer';
        var tip = label || '正在等待助手回复';
        bar.innerHTML = '<span class="agent-wait-spin"></span><span class="agent-wait-text"></span>';
        var textEl = bar.querySelector('.agent-wait-text');
        var started = Date.now();
        function tick() {
            var sec = Math.floor((Date.now() - started) / 1000);
            textEl.textContent = tip + ' · 已等待 ' + formatElapsed(sec);
        }
        tick();
        var timerId = setInterval(tick, 1000);
        wrapEl.appendChild(bar);
        messagesEl.scrollTop = messagesEl.scrollHeight;
        return {
            updateLabel: function (next) {
                tip = next || tip;
                tick();
            },
            stop: function (finalText) {
                clearInterval(timerId);
                if (finalText) {
                    bar.classList.add('is-done');
                    textEl.textContent = finalText;
                } else if (bar.parentNode) {
                    bar.parentNode.removeChild(bar);
                }
            },
            elapsedSec: function () {
                return Math.floor((Date.now() - started) / 1000);
            },
        };
    }

    function appendBubble(role, text, extraClass) {
        var wrap = document.createElement('div');
        wrap.className = 'agent-msg agent-msg-' + role + (extraClass ? ' ' + extraClass : '');
        if (role === 'assistant' || role === 'user') {
            var meta = document.createElement('div');
            meta.className = 'agent-msg-meta';
            meta.textContent = role === 'assistant' ? '助手' : '我';
            wrap.appendChild(meta);
        }
        var body = document.createElement('div');
        body.className = 'agent-msg-body';
        if (role === 'assistant' && text) {
            setBodyContent(body, text, true);
        } else {
            body.textContent = text || '';
        }
        wrap.appendChild(body);
        messagesEl.appendChild(wrap);
        messagesEl.scrollTop = messagesEl.scrollHeight;
        return { wrap: wrap, body: body };
    }

    function appendToolNote(text) {
        var el = document.createElement('div');
        el.className = 'agent-msg-tool';
        el.textContent = text;
        messagesEl.appendChild(el);
        messagesEl.scrollTop = messagesEl.scrollHeight;
    }

    function setBusy(busy) {
        streaming = !!busy;
        sendBtn.disabled = streaming;
        inputEl.disabled = streaming;
        if (attachBtn) attachBtn.disabled = streaming;
        if (fileInput) fileInput.disabled = streaming;
        var newBtn = document.getElementById('agentNewChatBtn');
        if (newBtn) newBtn.disabled = streaming;
    }

    function autoResize() {
        inputEl.style.height = 'auto';
        inputEl.style.height = Math.min(inputEl.scrollHeight, 160) + 'px';
    }

    function isAllowedFile(file) {
        var name = (file && file.name ? file.name : '').toLowerCase();
        return /\.(xlsx|xls|csv)$/.test(name);
    }

    function fileKey(file) {
        return [file.name, file.size, file.lastModified].join('|');
    }

    function renderAttachList() {
        if (!attachListEl) return;
        attachListEl.innerHTML = '';
        if (!pendingFiles.length) {
            attachListEl.hidden = true;
            return;
        }
        attachListEl.hidden = false;
        pendingFiles.forEach(function (file, idx) {
            var chip = document.createElement('div');
            chip.className = 'agent-attach-chip';
            var label = document.createElement('span');
            label.textContent = file.name + ' (' + Math.max(1, Math.round(file.size / 1024)) + 'KB)';
            var removeBtn = document.createElement('button');
            removeBtn.type = 'button';
            removeBtn.title = '移除';
            removeBtn.innerHTML = '&times;';
            removeBtn.addEventListener('click', function () {
                pendingFiles.splice(idx, 1);
                renderAttachList();
            });
            chip.appendChild(label);
            chip.appendChild(removeBtn);
            attachListEl.appendChild(chip);
        });
    }

    function addFiles(fileList) {
        var seen = {};
        pendingFiles.forEach(function (f) { seen[fileKey(f)] = true; });
        Array.prototype.forEach.call(fileList || [], function (file) {
            if (!isAllowedFile(file)) return;
            var key = fileKey(file);
            if (seen[key]) return;
            seen[key] = true;
            pendingFiles.push(file);
        });
        renderAttachList();
    }

    async function uploadTables(files) {
        var fd = new FormData();
        files.forEach(function (f) { fd.append('files', f, f.name); });
        var resp = await fetch(apiBase() + '/bond/agent/upload-tables', {
            method: 'POST',
            credentials: 'same-origin',
            body: fd,
        });
        var payload = await resp.json().catch(function () { return null; });
        if (resp.status === 401) {
            throw new Error('未登录或会话已过期');
        }
        if (!payload || payload.code !== 200 || !payload.data || !payload.data.items) {
            throw new Error((payload && payload.message) || ('上传失败 HTTP ' + resp.status));
        }
        return payload.data;
    }

    function buildSingleFileQuery(userText, item, index, total) {
        var parts = [];
        var text = (userText || '').trim();
        parts.push('【独立任务 ' + (index + 1) + '/' + total + '】请只解析下面这一个 Excel/表格对应的群聊语料。');
        parts.push('禁止合并、等待或引用其他文件；本轮仅处理当前文件。');
        if (text && index === 0) {
            parts.push('用户说明：' + text);
        }
        parts.push('');
        parts.push('当前文件：' + (item.filename || 'upload') + '（' + (item.row_count || 0) + ' 行）');
        parts.push('');
        parts.push(item.markdown || '');
        parts.push('');
        parts.push('请按 Skill：将本文件整理为 BCCP → bond_parse_validate → bond_parse_batch，并展示本文件的报价结果。完成后即可结束本轮，无需处理其他文件。');
        return parts.join('\n');
    }

    function createTodoPanel(items) {
        var panel = document.createElement('div');
        panel.className = 'agent-todo-panel';
        var title = document.createElement('div');
        title.className = 'agent-todo-title';
        title.textContent = '解析任务（共 ' + items.length + ' 个文件，逐个独立处理）';
        panel.appendChild(title);
        var list = document.createElement('ul');
        list.className = 'agent-todo-list';
        var rowEls = [];
        items.forEach(function (item, i) {
            var li = document.createElement('li');
            li.className = 'agent-todo-item is-pending';
            li.innerHTML =
                '<span class="agent-todo-icon" aria-hidden="true">○</span>' +
                '<span class="agent-todo-name"></span>' +
                '<span class="agent-todo-status">等待中</span>';
            li.querySelector('.agent-todo-name').textContent =
                (i + 1) + '. ' + (item.filename || 'upload') +
                '（' + (item.row_count || 0) + ' 行）';
            list.appendChild(li);
            rowEls.push(li);
        });
        panel.appendChild(list);
        messagesEl.appendChild(panel);
        messagesEl.scrollTop = messagesEl.scrollHeight;
        return {
            panel: panel,
            setStatus: function (idx, state, statusText) {
                var li = rowEls[idx];
                if (!li) return;
                li.className = 'agent-todo-item is-' + state;
                var icon = '○';
                if (state === 'running') icon = '◎';
                if (state === 'done') icon = '✓';
                if (state === 'error') icon = '✕';
                li.querySelector('.agent-todo-icon').textContent = icon;
                li.querySelector('.agent-todo-status').textContent = statusText || state;
            },
            getStatusEl: function (idx) {
                return rowEls[idx] ? rowEls[idx].querySelector('.agent-todo-status') : null;
            },
        };
    }

    /**
     * @returns {Promise<{ok:boolean, text:string}>}
     */
    async function streamChat(query, bubble, conversationId, waitLabel, opts) {
        var answerBody = bubble.body;
        var wrap = bubble.wrap;
        var full = '';
        var hadError = false;
        var wait = startWaitTimer(wrap, waitLabel || '正在等待助手回复');
        opts = opts || {};
        var agentConv = conversationId || convId;
        var uiConv = opts.uiConvId || convId;
        var payload = {
            query: query,
            conv_id: agentConv,
            ui_conv_id: uiConv,
        };
        if (opts.titleHint) payload.title_hint = opts.titleHint;
        if (opts.userDisplay != null) payload.user_display = opts.userDisplay;
        if (opts.persistUser === false) payload.persist_user = false;

        try {
            var resp = await fetch(apiBase() + '/v1/chat/stream', {
                method: 'POST',
                credentials: 'same-origin',
                headers: { 'Content-Type': 'application/json', Accept: 'text/event-stream' },
                body: JSON.stringify(payload),
            });
            if (resp.status === 401) {
                wait.stop();
                wrap.classList.add('agent-msg-error');
                setBodyContent(answerBody, '未登录或会话已过期，请重新登录。', false);
                setTimeout(function () {
                    if (window.BondAuth) window.BondAuth.redirectLogin();
                }, 800);
                return { ok: false, text: '' };
            }
            if (!resp.ok) {
                var errText = await resp.text();
                throw new Error(errText || ('HTTP ' + resp.status));
            }
            if (!resp.body || !resp.body.getReader) {
                throw new Error('浏览器不支持流式响应');
            }

            wait.updateLabel('助手处理中');
            var reader = resp.body.getReader();
            var decoder = new TextDecoder('utf-8');
            var buf = '';
            while (true) {
                var chunk = await reader.read();
                if (chunk.done) break;
                buf += decoder.decode(chunk.value, { stream: true });
                var parts = buf.split('\n\n');
                buf = parts.pop() || '';
                for (var i = 0; i < parts.length; i++) {
                    var block = parts[i].trim();
                    if (!block) continue;
                    var lines = block.split('\n');
                    var dataLine = '';
                    for (var j = 0; j < lines.length; j++) {
                        if (lines[j].indexOf('data:') === 0) {
                            dataLine += lines[j].slice(5).trim();
                        }
                    }
                    if (!dataLine) continue;
                    var evt;
                    try {
                        evt = JSON.parse(dataLine);
                    } catch (e) {
                        continue;
                    }
                    var t = evt.type || '';
                    var c = evt.content || '';
                    if (t === 'final_answer_chunk' && c) {
                        full += c;
                        setBodyContent(answerBody, full, false);
                        messagesEl.scrollTop = messagesEl.scrollHeight;
                    } else if (t === 'tool_start') {
                        wait.updateLabel('调用工具：' + (c || 'tool'));
                        appendToolNote('调用工具：' + (c || 'tool'));
                    } else if (t === 'error') {
                        hadError = true;
                        wrap.classList.add('agent-msg-error');
                        setBodyContent(answerBody, c || 'Agent 返回错误', false);
                    }
                }
            }
            var sec = wait.elapsedSec();
            if (!full && !answerBody.textContent) {
                hadError = true;
                setBodyContent(
                    answerBody,
                    '（无回复内容，请确认 Agent 服务已启动且 LLM / Skill / MCP 已配置）',
                    false
                );
                wrap.classList.add('agent-msg-error');
                wait.stop('已等待 ' + formatElapsed(sec) + ' · 无有效回复');
            } else if (hadError) {
                wait.stop('已等待 ' + formatElapsed(sec) + ' · 出错');
            } else {
                setBodyContent(answerBody, full, true);
                wait.stop('用时 ' + formatElapsed(sec));
            }
            refreshSessionsQuiet();
            return { ok: !hadError && !!full, text: full, elapsedSec: sec };
        } catch (e) {
            wait.stop('已等待 ' + formatElapsed(wait.elapsedSec()) + ' · 失败');
            throw e;
        }
    }

    async function processFilesSequentially(userText, items, displayText) {
        var todo = createTodoPanel(items);
        var baseConv = convId;
        if (!baseConv) {
            await onNewChat();
            baseConv = convId;
        }

        for (var i = 0; i < items.length; i++) {
            await (function (idx) {
                return (async function () {
                    var item = items[idx];
                    var tickStarted = Date.now();
                    var statusTimer = setInterval(function () {
                        var sec = Math.floor((Date.now() - tickStarted) / 1000);
                        todo.setStatus(idx, 'running', '解析中 · ' + formatElapsed(sec));
                    }, 1000);
                    todo.setStatus(idx, 'running', '解析中 · 0 秒');

                    appendToolNote('开始解析（' + (idx + 1) + '/' + items.length + '）：' + (item.filename || 'upload'));
                    var bubble = appendBubble('assistant', '');
                    setBodyContent(bubble.body, '正在解析「' + (item.filename || 'upload') + '」…', false);

                    var query = buildSingleFileQuery(userText, item, idx, items.length);
                    var fileConvId = baseConv + '-f' + (idx + 1);
                    var streamOpts = {
                        uiConvId: baseConv,
                        titleHint: idx === 0 ? (item.filename || 'Excel 解析') : null,
                        persistUser: idx === 0,
                    };
                    if (idx === 0) streamOpts.userDisplay = displayText || userText || ('📎 附件：' + (item.filename || 'upload'));

                    try {
                        var result = await streamChat(
                            query,
                            bubble,
                            fileConvId,
                            '正在解析「' + (item.filename || 'upload') + '」',
                            streamOpts
                        );
                        clearInterval(statusTimer);
                        if (result.ok) {
                            todo.setStatus(idx, 'done', '已完成 · ' + formatElapsed(result.elapsedSec || 0));
                        } else {
                            todo.setStatus(idx, 'error', '失败');
                        }
                    } catch (e) {
                        clearInterval(statusTimer);
                        bubble.wrap.classList.add('agent-msg-error');
                        setBodyContent(
                            bubble.body,
                            '「' + (item.filename || 'upload') + '」解析失败：' + (e.message || e),
                            false
                        );
                        todo.setStatus(idx, 'error', '失败');
                    }
                })();
            })(i);
        }

        appendToolNote('全部文件处理结束（' + items.length + ' 个，已逐个独立解析）。');
    }

    async function sendMessage() {
        var text = (inputEl.value || '').trim();
        var files = pendingFiles.slice();
        if ((!text && !files.length) || streaming) return;
        if (!convId) {
            try {
                await onNewChat();
            } catch (e) {
                alert('请先创建会话：' + (e.message || e));
                return;
            }
        }

        inputEl.value = '';
        autoResize();
        pendingFiles = [];
        renderAttachList();

        var display = text;
        if (files.length) {
            var names = files.map(function (f) { return f.name; }).join('、');
            display = (text ? text + '\n\n' : '') + '📎 附件：' + names;
        }
        appendBubble('user', display);
        setBusy(true);

        try {
            if (files.length) {
                appendToolNote('正在读取上传表格…');
                var uploadData = await uploadTables(files);
                if (uploadData.errors && uploadData.errors.length) {
                    appendToolNote('部分文件未读入：' + uploadData.errors.join('；'));
                }
                var items = uploadData.items || [];
                if (!items.length) {
                    var errBubble = appendBubble('assistant', '没有成功读入的表格，请检查文件格式后重试。');
                    errBubble.wrap.classList.add('agent-msg-error');
                    return;
                }
                await processFilesSequentially(text, items, display);
            } else {
                var bubble = appendBubble('assistant', '');
                await streamChat(text, bubble, convId, '正在等待助手回复');
            }
        } catch (e) {
            var fail = appendBubble('assistant', '请求失败：' + (e.message || e));
            fail.wrap.classList.add('agent-msg-error');
        } finally {
            setBusy(false);
            inputEl.focus();
        }
    }

    function init() {
        messagesEl = document.getElementById('agentChatMessages');
        inputEl = document.getElementById('agentChatInput');
        sendBtn = document.getElementById('agentChatSend');
        attachBtn = document.getElementById('agentAttachBtn');
        fileInput = document.getElementById('agentFileInput');
        attachListEl = document.getElementById('agentAttachList');
        sessionListEl = document.getElementById('agentSessionList');
        sidebarEl = document.getElementById('agentSidebar');
        shellEl = document.querySelector('.agent-chat-shell');
        backdropEl = document.getElementById('agentSidebarBackdrop');

        sendBtn.addEventListener('click', sendMessage);
        inputEl.addEventListener('input', autoResize);
        inputEl.addEventListener('keydown', function (e) {
            if (e.key === 'Enter' && !e.shiftKey) {
                e.preventDefault();
                sendMessage();
            }
        });

        var newBtn = document.getElementById('agentNewChatBtn');
        if (newBtn) newBtn.addEventListener('click', onNewChat);
        var toggleBtn = document.getElementById('agentSidebarToggle');
        if (toggleBtn) toggleBtn.addEventListener('click', toggleSidebarMobile);
        if (backdropEl) backdropEl.addEventListener('click', closeSidebarMobile);

        if (attachBtn && fileInput) {
            attachBtn.addEventListener('click', function () { fileInput.click(); });
            fileInput.addEventListener('change', function () {
                addFiles(fileInput.files);
                fileInput.value = '';
            });
        }

        var composer = document.querySelector('.agent-chat-composer');
        if (composer) {
            ['dragenter', 'dragover'].forEach(function (ev) {
                composer.addEventListener(ev, function (e) {
                    e.preventDefault();
                    e.stopPropagation();
                });
            });
            composer.addEventListener('drop', function (e) {
                e.preventDefault();
                e.stopPropagation();
                if (e.dataTransfer && e.dataTransfer.files) {
                    addFiles(e.dataTransfer.files);
                }
            });
        }

        var logoutBtn = document.getElementById('agentLogoutBtn');
        if (logoutBtn && window.BondAuth) {
            logoutBtn.addEventListener('click', function () {
                window.BondAuth.logout();
            });
        }

        ensureActiveSession()
            .catch(function (e) {
                showGreeting();
                var fail = appendBubble('assistant', '会话列表加载失败：' + (e.message || e) + '（请确认 Agent 已启动且已执行 init_db）');
                fail.wrap.classList.add('agent-msg-error');
            })
            .finally(function () {
                inputEl.focus();
            });
    }

    if (window.BondAuth && typeof window.BondAuth.requireAuthPage === 'function') {
        window.BondAuth.requireAuthPage(init);
    } else {
        init();
    }
})();
