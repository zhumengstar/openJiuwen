/**
 * 智能交易助手页（trader.html）：债券群列表、聊天记录（按时间点筛选）、解析结果占位、开始解析/查看报价按钮。
 */
(function() {
    'use strict';

    var API_BASE = (function() {
        if (window.location && window.location.protocol && window.location.protocol.indexOf('http') === 0) {
            return window.location.origin + '/api';
        }
        return (typeof window !== 'undefined' && window.__BOND_API_BASE__) ? (window.__BOND_API_BASE__ + '/api') : '/api';
    })();

    var rooms = [];
    var currentRoomId = null;
    /** 当前选中的群对象（含 bond_room 债券相关字段），用于展示债券基本信息 */
    var currentRoom = null;
    /** 演示数据当日聊天/解析截止小时（与后端 before_hour 一致） */
    var PARSE_DAY_END_HOUR = 15;
    var lastLoadedRoomId = null;

    var DEMO_MODE_STATIC = 'static';
    var DEMO_MODE_DYNAMIC = 'dynamic';
    var demoMode = DEMO_MODE_STATIC;
    var DEMO_MSG_INTERVAL_MS = 20000;
    var dynamicDemoTimer = null;
    var dynamicDemoRunning = false;
    var dynamicDemoQueue = [];
    var dynamicDemoIndex = 0;
    var dynamicDemoSessionId = null;
    /** 动态演示：解析请求串行队列，避免并行 /parse 抢同一条未处理语料导致卡片错位 */
    var dynamicParseChain = Promise.resolve();

    function getChatLogId(msg) {
        if (!msg) return '';
        if (msg.id != null && msg.id !== '') return String(msg.id);
        if (msg.chat_log_id != null && msg.chat_log_id !== '') return String(msg.chat_log_id);
        return '';
    }

    function isDynamicDemoMode() {
        return demoMode === DEMO_MODE_DYNAMIC;
    }

    function stopDynamicDemo() {
        if (dynamicDemoTimer) {
            clearInterval(dynamicDemoTimer);
            dynamicDemoTimer = null;
        }
        dynamicDemoRunning = false;
        dynamicDemoQueue = [];
        dynamicDemoIndex = 0;
        dynamicParseChain = Promise.resolve();
        var btn = document.getElementById('btnStartParse');
        if (btn) {
            btn.disabled = false;
            updateParseButtonLabel();
        }
    }

    function updateParseButtonLabel() {
        var btn = document.getElementById('btnStartParse');
        if (!btn) return;
        if (isDynamicDemoMode()) {
            btn.innerHTML = '<i class="fas fa-play me-1"></i>开始演示';
        } else {
            btn.innerHTML = '<i class="fas fa-cogs me-1"></i>开始解析';
        }
    }

    function getParsePlaceholderText() {
        if (isDynamicDemoMode()) {
            return dynamicDemoRunning
                ? '演示进行中，新消息将自动解析…'
                : '动态演示：点击「开始演示」后逐条展示群消息并自动解析';
        }
        return '选择群聊并点击「开始解析」后，将按条解析未处理的小广告与报价语料，结果展示于此';
    }

    function clearCurrentRoomView() {
        var chatEl = document.getElementById('traderChatMessages');
        if (chatEl) {
            chatEl.innerHTML = '<div class="text-muted text-center py-5" id="chatPlaceholder">'
                + (isDynamicDemoMode() ? '动态演示模式：点击「开始演示」逐条展示消息' : '选择群聊后显示该群当日聊天记录')
                + '</div>';
        }
        var parseEl = document.getElementById('traderParseResultList');
        if (parseEl) {
            parseEl.innerHTML = '';
            var ph = document.createElement('div');
            ph.className = 'trader-parse-placeholder';
            ph.id = 'traderParsePlaceholder';
            ph.textContent = getParsePlaceholderText();
            parseEl.appendChild(ph);
        }
        var bondBody = document.getElementById('traderBondInfoBody');
        if (bondBody) {
            bondBody.innerHTML = '<div class="trader-bond-info-placeholder text-muted small" id="traderBondInfoPlaceholder">选择左侧群聊后显示群内小广告原文与解析入库的结构化发行信息</div>';
        }
        var tbody = document.getElementById('traderQuoteTableBody');
        var wrap = document.getElementById('traderQuoteTableWrap');
        var emptyEl = document.getElementById('traderQuoteEmpty');
        if (tbody) tbody.innerHTML = '';
        if (wrap) wrap.classList.add('empty');
        if (emptyEl) emptyEl.textContent = '请先选择左侧群聊，选中后将加载该群已保存的报价';
    }

    function applyDemoModeSwitch(checked) {
        stopDynamicDemo();
        demoMode = checked ? DEMO_MODE_DYNAMIC : DEMO_MODE_STATIC;
        var label = document.getElementById('demoModeLabel');
        if (label) label.textContent = checked ? '动态演示' : '静态演示';
        updateParseButtonLabel();
        clearCurrentRoomView();
        lastLoadedRoomId = null;
        if (!checked && currentRoomId) {
            loadChat();
            loadQuotes();
            loadBondPanel(currentRoomId);
            loadParseResults(currentRoomId);
        }
    }

    function ensureParseListContainer() {
        var container = getParseResultScrollEl();
        if (!container) return null;
        var ph = document.getElementById('traderParsePlaceholder');
        if (ph) ph.remove();
        return container;
    }

    function addParsingPlaceholder(msg) {
        var container = ensureParseListContainer();
        if (!container || !msg) return null;
        var chatLogId = getChatLogId(msg);
        if (!chatLogId) return null;
        var card = document.createElement('div');
        card.className = 'trader-parse-card trader-parse-pending';
        card.setAttribute('data-chat-log-id', chatLogId);
        var timeStr = (msg.speak_time || '').toString().replace('T', ' ').substring(0, 16);
        var raw = (msg.raw_content || '').substring(0, 200);
        var name = msg.wx_name || msg.speaker_wxid || '';
        card.innerHTML =
            '<div class="trader-parse-origin"><strong>' + escapeHtml(name) + '</strong> ' + escapeHtml(timeStr) + '</div>' +
            '<div class="trader-parse-fields"><table class="trader-parse-fields-table"><tr><th>原始消息</th><td>'
            + escapeHtml(raw) + (raw.length < (msg.raw_content || '').length ? '…' : '') + '</td></tr></table></div>' +
            '<div class="trader-parse-pending-msg"><i class="fas fa-spinner fa-spin"></i> 正在解析中…</div>';
        container.appendChild(card);
        container.scrollTop = container.scrollHeight;
        return card;
    }

    function replaceParsingPlaceholder(chatLogId, item) {
        var container = getParseResultScrollEl();
        if (!container) return;
        var cid = chatLogId != null ? String(chatLogId) : '';
        if (!cid) return;
        var card = container.querySelector('.trader-parse-pending[data-chat-log-id="' + cid + '"]');
        if (!card) return;
        var tmp = document.createElement('div');
        renderParseResultListInto(tmp, item ? [item] : []);
        if (tmp.firstChild) {
            card.replaceWith(tmp.firstChild);
        } else {
            card.innerHTML = '<div class="text-danger small">解析失败</div>';
            card.classList.remove('trader-parse-pending');
        }
    }

    function triggerDynamicParseOne(msg) {
        var chatLogId = getChatLogId(msg);
        if (!currentRoomId || !msg || !chatLogId) return;
        dynamicParseChain = dynamicParseChain.then(function() {
            var dateStr = getSelectedDate();
            var parseUrl = API_BASE + '/bond/room/' + encodeURIComponent(currentRoomId) + '/parse';
            var body = {
                date: dateStr,
                before_hour: PARSE_DAY_END_HOUR,
                limit: 1,
                chat_log_id: parseInt(chatLogId, 10) || chatLogId,
                session_id: dynamicDemoSessionId,
            };
            return fetch(parseUrl, {
                method: 'POST',
                credentials: 'same-origin',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify(body),
            })
                .then(parseJsonFromResponse)
                .then(function(res) {
                    if (res.code !== 200) {
                        replaceParsingPlaceholder(chatLogId, null);
                        return;
                    }
                    var payload = res.data;
                    var items = Array.isArray(payload) ? payload : (payload && payload.items) || [];
                    var item = items.length ? items[0] : null;
                    var resolvedId = chatLogId;
                    if (item) {
                        if (item.chat_log_id != null) resolvedId = String(item.chat_log_id);
                        else item.chat_log_id = parseInt(chatLogId, 10) || chatLogId;
                    }
                    replaceParsingPlaceholder(resolvedId, item);
                    if (currentRoomId) {
                        loadBondPanel(currentRoomId);
                        loadQuotes();
                    }
                })
                .catch(function() {
                    replaceParsingPlaceholder(chatLogId, null);
                });
        });
    }

    function revealNextDemoMessage() {
        if (!dynamicDemoRunning || dynamicDemoIndex >= dynamicDemoQueue.length) {
            stopDynamicDemo();
            if (dynamicDemoIndex >= dynamicDemoQueue.length && dynamicDemoQueue.length > 0) {
                alert('演示消息已全部展示并完成解析触发');
            }
            return;
        }
        var msg = dynamicDemoQueue[dynamicDemoIndex];
        dynamicDemoIndex++;
        var chatContainer = document.getElementById('traderChatMessages');
        if (chatContainer) {
            var ph = chatContainer.querySelector('#chatPlaceholder');
            if (ph) ph.remove();
            appendMessage(chatContainer, msg);
            chatContainer.scrollTop = chatContainer.scrollHeight;
        }
        addParsingPlaceholder(msg);
        triggerDynamicParseOne(msg);
    }

    function startDynamicDemo() {
        if (!currentRoomId) {
            alert('请先选择左侧群聊');
            return;
        }
        if (dynamicDemoRunning) return;
        var btn = document.getElementById('btnStartParse');
        var dateStr = getSelectedDate();
        if (btn) {
            btn.disabled = true;
            btn.textContent = '准备演示…';
        }
        dynamicDemoSessionId = 'demo_' + Date.now();
        dynamicParseChain = Promise.resolve();
        fetch(API_BASE + '/bond/room/' + encodeURIComponent(currentRoomId) + '/demo-prepare', {
            method: 'POST',
            credentials: 'same-origin',
            headers: { 'Content-Type': 'application/json' },
        })
            .then(function(r) { return r.json(); })
            .then(function(prep) {
                if (prep.code !== 200) throw new Error(prep.message || '演示准备失败');
                var url = API_BASE + '/bond/room/' + encodeURIComponent(currentRoomId) + '/chat?date='
                    + encodeURIComponent(dateStr) + '&before_hour=' + PARSE_DAY_END_HOUR;
                return fetch(url, { credentials: 'same-origin' }).then(function(r) { return r.json(); });
            })
            .then(function(res) {
                if (res.code !== 200 || !Array.isArray(res.data)) throw new Error(res.message || '加载聊天记录失败');
                dynamicDemoQueue = res.data.slice();
                dynamicDemoIndex = 0;
                if (dynamicDemoQueue.length === 0) {
                    throw new Error('当前群暂无演示消息');
                }
                clearCurrentRoomView();
                dynamicDemoRunning = true;
                if (btn) {
                    btn.disabled = true;
                    btn.innerHTML = '<i class="fas fa-play me-1"></i>演示中…';
                }
                revealNextDemoMessage();
                dynamicDemoTimer = setInterval(revealNextDemoMessage, DEMO_MSG_INTERVAL_MS);
            })
            .catch(function(e) {
                stopDynamicDemo();
                alert((e && e.message) ? e.message : '启动演示失败');
            });
    }

    function getSelectedDate() {
        return '2026-03-13';
    }

    function loadRooms() {
        var hint = document.getElementById('roomListHint');
        hint.textContent = '加载中…';
        fetch(API_BASE + '/bond/rooms', { credentials: 'same-origin' })
            .then(function(r) { return r.json(); })
            .then(function(res) {
                if (res.code === 200 && Array.isArray(res.data)) {
                    rooms = res.data;
                    renderRoomList();
                    if (rooms.length === 0) {
                        hint.textContent = '暂无群聊';
                    } else {
                        hint.remove();
                    }
                } else {
                    hint.textContent = '加载失败：' + (res.message || '未知错误');
                }
            })
            .catch(function(e) {
                hint.textContent = '请求失败：' + (e.message || '网络错误');
            });
    }

    function firstChar(str) {
        if (str == null || str === '') return '?';
        var s = String(str).trim();
        return s.charAt(0).toUpperCase() || '?';
    }

    function renderRoomList() {
        var el = document.getElementById('traderRoomList');
        var hint = document.getElementById('roomListHint');
        if (hint && hint.parentNode) hint.remove();
        el.innerHTML = '';
        var searchVal = (document.getElementById('traderRoomSearch') && document.getElementById('traderRoomSearch').value) || '';
        searchVal = searchVal.trim().toLowerCase();
        var hasAny = false;
        var roomIcons = ['fa-users', 'fa-comment-dots', 'fa-user-friends'];
        rooms.forEach(function(r, idx) {
            var name = (r.room_name || r.issue_code || r.room_id || '').trim();
            var sub = (r.issuer_name || r.room_id || '').trim();
            if (searchVal && name.toLowerCase().indexOf(searchVal) === -1 && sub.toLowerCase().indexOf(searchVal) === -1 && (r.room_id || '').toLowerCase().indexOf(searchVal) === -1) return;
            hasAny = true;
            var div = document.createElement('div');
            div.className = 'trader-room-item' + (r.room_id === currentRoomId ? ' active' : '');
            div.setAttribute('data-room-id', r.room_id || '');
            var iconClass = roomIcons[idx % roomIcons.length];
            div.innerHTML = '<div class="room-avatar"><i class="fas ' + iconClass + '"></i></div><div class="room-info"><div class="room-name">' + escapeHtml(name) + '</div><div class="room-issue">' + escapeHtml(sub) + '</div></div>';
            div.addEventListener('click', function() {
                currentRoomId = r.room_id;
                currentRoom = r;
                document.querySelectorAll('.trader-room-item').forEach(function(item) { item.classList.remove('active'); });
                div.classList.add('active');
                document.getElementById('traderChatHeader').textContent = name || (r.room_id + ' - ' + (r.issuer_name || ''));
                stopDynamicDemo();
                if (isDynamicDemoMode()) {
                    clearCurrentRoomView();
                    document.getElementById('traderChatHeader').textContent = name || (r.room_id + ' - ' + (r.issuer_name || ''));
                } else {
                    loadChat();
                    loadQuotes();
                    loadBondPanel(r.room_id);
                    loadParseResults(r.room_id);
                }
            });
            el.appendChild(div);
        });
        if (!hasAny && rooms.length > 0 && searchVal) {
            var emptyTip = document.createElement('div');
            emptyTip.className = 'p-3 text-muted small text-center';
            emptyTip.textContent = '无匹配群聊';
            el.appendChild(emptyTip);
        }
    }

    function escapeHtml(s) {
        if (s == null) return '';
        var div = document.createElement('div');
        div.textContent = s;
        return div.innerHTML;
    }

    /** 反代返回 HTML（如 504 网关页）时避免 r.json() 抛 Unexpected token '<' */
    function parseJsonFromResponse(response) {
        return response.text().then(function(text) {
            var st = response.status;
            if (!text) {
                if (!response.ok) throw new Error('HTTP ' + st);
                return {};
            }
            var t = text.replace(/^\uFEFF/, '').trim();
            if (t.charAt(0) === '<') {
                if (st === 504) {
                    throw new Error('网关超时(504)：解析耗时过长。请确认已 reload Nginx（债券 /api/bond/ 已放宽超时）；若仍超时，系统已自动分批解析，请重试。');
                }
                throw new Error('网关返回了 HTML 错误页（HTTP ' + st + '），无法按 JSON 解析。');
            }
            try {
                return JSON.parse(text);
            } catch (e) {
                throw new Error('响应不是合法 JSON（HTTP ' + st + '）');
            }
        });
    }

    /** 每次 /parse 请求处理的语料条数（1=逐条串行，进度按 1/N 递增）。 */
    var PARSE_BATCH_LIMIT = 1;
    /** 防止队列卡死时无限请求 */
    var MAX_PARSE_BATCHES = Math.max(50, Math.ceil(500 / PARSE_BATCH_LIMIT));

    function showParseProgressModal() {
        var el = document.getElementById('traderParseProgressModal');
        if (!el || !window.bootstrap || typeof window.bootstrap.Modal === 'undefined') return;
        document.getElementById('parseProgressError').classList.add('d-none');
        document.getElementById('parseProgressError').textContent = '';
        document.getElementById('parseProgressFooter').classList.add('d-none');
        var bar = document.getElementById('parseProgressBar');
        if (bar) {
            bar.style.width = '0%';
            bar.classList.add('progress-bar-striped', 'progress-bar-animated');
        }
        var m = window.bootstrap.Modal.getInstance(el);
        if (!m) m = new window.bootstrap.Modal(el, { backdrop: 'static', keyboard: false });
        m.show();
    }

    function hideParseProgressModal() {
        var el = document.getElementById('traderParseProgressModal');
        if (!el || !window.bootstrap || typeof window.bootstrap.Modal === 'undefined') return;
        var m = window.bootstrap.Modal.getInstance(el);
        if (m) m.hide();
    }

    function formatParseProgressMsg(done, total, remaining) {
        return '正在解析：已完成 ' + done + ' / ' + total + ' 条，剩余 ' + remaining + ' 条';
    }

    function setParseProgressUI(opts) {
        var pct = typeof opts.pct === 'number' ? opts.pct : 0;
        var bar = document.getElementById('parseProgressBar');
        if (bar) {
            bar.style.width = Math.min(100, Math.max(0, pct)) + '%';
            bar.setAttribute('aria-valuenow', String(Math.round(pct)));
        }
        var msg = document.getElementById('parseProgressMsg');
        if (msg && opts.msg) msg.textContent = opts.msg;
        var det = document.getElementById('parseProgressDetail');
        if (det) det.textContent = opts.detail != null ? opts.detail : '';
        if (opts.isError) {
            var errEl = document.getElementById('parseProgressError');
            if (errEl) {
                errEl.textContent = opts.errorText || '';
                errEl.classList.remove('d-none');
            }
            document.getElementById('parseProgressFooter').classList.remove('d-none');
            if (bar) bar.classList.remove('progress-bar-striped', 'progress-bar-animated');
        }
    }

    /** 请求右侧面板：群内小广告原文 + bond_room 结构化字段 */
    function loadBondPanel(roomId) {
        var body = document.getElementById('traderBondInfoBody');
        if (!body) return;
        if (!roomId) {
            renderBondInfo(null);
            return;
        }
        body.innerHTML = '<div class="trader-bond-info-placeholder text-muted small py-2">加载发行信息…</div>';
        fetch(API_BASE + '/bond/room/' + encodeURIComponent(roomId) + '/bond-panel', { credentials: 'same-origin' })
            .then(function(r) { return r.json(); })
            .then(function(res) {
                if (res.code === 200 && res.data) {
                    renderBondInfo(res.data);
                } else {
                    renderBondInfo({ room: currentRoom || {}, ad_chat_messages: [] });
                }
            })
            .catch(function() {
                renderBondInfo({ room: currentRoom || {}, ad_chat_messages: [] });
            });
    }

    /**
     * 渲染右侧「债券基本信息」：panel = { room, ad_chat_messages }；
     * 群内小广告为聊天同源原文；结构化表为解析入 bond_room 后的字段。
     */
    function renderBondInfo(panel) {
        var body = document.getElementById('traderBondInfoBody');
        if (!body) return;
        if (panel == null) {
            body.innerHTML = '<div class="trader-bond-info-placeholder" id="traderBondInfoPlaceholder">选择左侧群聊后显示该群发行信息：群内小广告原文与解析入库的结构化字段</div>';
            return;
        }
        var room = panel.room != null ? panel.room : panel;
        var ads = Array.isArray(panel.ad_chat_messages) ? panel.ad_chat_messages : [];

        var fmt = function(v) {
            if (v == null) return '—';
            if (typeof v === 'object' && typeof v.toISOString === 'function') return v.toISOString().substring(0, 10);
            var s = String(v).trim();
            return s !== '' ? s : '—';
        };

        var adBlock = '';
        if (ads.length) {
            adBlock = '<div class="mb-3"><div class="fw-semibold small mb-2 text-secondary">群内小广告（原文，与左侧聊天一致）</div>';
            ads.forEach(function(m) {
                var timeStr = (m.speak_time || '').toString().replace('T', ' ').substring(0, 19);
                var raw = (m.raw_content || '').trim() || '—';
                adBlock += '<div class="trader-ad-msg small mb-2"><div class="text-muted">' + escapeHtml(timeStr) + '</div><pre class="trader-ad-pre">' + escapeHtml(raw) + '</pre></div>';
            });
            adBlock += '</div>';
        } else {
            adBlock = '<div class="alert alert-light border small mb-3 py-2">暂无标记为小广告的聊天行（corpus_type=2）。请先解析小广告或执行 <code>sql/init_bond_all.sql</code> 初始化库结构后，此处与报价 LLM 前缀将显示群内原文。</div>';
        }

        var rows = [
            ['群名称', room.room_name],
            ['发行编号', room.issue_code],
            ['发行人', room.issuer_name],
            ['主体评级', room.credit_rating],
            ['发行规模', room.issue_scale],
            ['本息缴款日', room.payment_date],
            ['簿记负责人', room.bookrunner],
            ['发行日', room.issue_date]
        ];
        var tableHtml = '<div class="fw-semibold small mb-2 text-secondary">结构化发行信息（小广告解析写入 bond_room）</div><table class="trader-bond-info-table">' +
            rows.map(function(pair) {
                return '<tr><th>' + escapeHtml(pair[0]) + '</th><td>' + escapeHtml(fmt(pair[1])) + '</td></tr>';
            }).join('') + '</table>';

        body.innerHTML = adBlock + tableHtml;
    }

    /** 将一条消息转为 DOM 并追加到 container */
    function appendMessage(container, msg) {
        var timeStr = (msg.speak_time || '').toString().replace('T', ' ').substring(0, 19);
        var timeShort = timeStr.length >= 16 ? timeStr.substring(11, 16) : timeStr;
        var displayName = (msg.wx_name || msg.speaker_wxid || '').trim() || '未知';
        var body = (msg.raw_content || '').trim() || '—';
        var div = document.createElement('div');
        var isSelf = (msg.speaker_wxid || '').trim() === 'wx_id001';
        div.className = 'trader-msg' + (isSelf ? ' msg-self' : '');
        var avatarChar = firstChar(displayName);
        div.innerHTML =
            '<div class="msg-avatar">' + escapeHtml(avatarChar) + '</div>' +
            '<div class="msg-body-wrap">' +
            '<div class="msg-sender">' + escapeHtml(displayName) + '</div>' +
            '<div class="msg-bubble">' + escapeHtml(body) + '</div>' +
            '<div class="msg-time-inline">' + escapeHtml(timeShort) + '</div>' +
            '</div>';
        container.appendChild(div);
    }

    function renderChatList(container, list) {
        if (!list || list.length === 0) return;
        list.forEach(function(msg) {
            appendMessage(container, msg);
        });
    }

    function loadChat() {
        var container = document.getElementById('traderChatMessages');
        if (!currentRoomId) {
            container.innerHTML = '<div class="text-muted text-center py-5" id="chatPlaceholder">选择群聊后显示该群当日聊天记录</div>';
            lastLoadedRoomId = null;
            return;
        }
        if (isDynamicDemoMode() && !dynamicDemoRunning) {
            container.innerHTML = '<div class="text-muted text-center py-5" id="chatPlaceholder">动态演示模式：点击「开始演示」逐条展示消息</div>';
            lastLoadedRoomId = currentRoomId;
            return;
        }
        var date = getSelectedDate();
        container.innerHTML = '<div class="text-muted text-center py-3">加载中…</div>';
        var url = API_BASE + '/bond/room/' + encodeURIComponent(currentRoomId) + '/chat?date=' + encodeURIComponent(date) + '&before_hour=' + PARSE_DAY_END_HOUR;
        fetch(url, { credentials: 'same-origin' })
            .then(function(r) { return r.json(); })
            .then(function(res) {
                if (res.code !== 200 || !Array.isArray(res.data)) {
                    container.innerHTML = '<div class="text-danger small p-3">' + escapeHtml(res.message || '加载失败') + '</div>';
                    return;
                }
                var list = res.data;
                container.innerHTML = '';
                if (list.length === 0) {
                    var empty = document.createElement('div');
                    empty.className = 'text-muted text-center py-4';
                    empty.textContent = '当日暂无聊天记录';
                    container.appendChild(empty);
                } else {
                    renderChatList(container, list);
                    container.scrollTop = container.scrollHeight;
                }
                lastLoadedRoomId = currentRoomId;
            })
            .catch(function(e) {
                container.innerHTML = '<div class="text-danger small p-3">请求失败：' + escapeHtml(e.message || '') + '</div>';
            });
    }

    function loadQuotes() {
        if (!currentRoomId) return;
        var tbody = document.getElementById('traderQuoteTableBody');
        var wrap = document.getElementById('traderQuoteTableWrap');
        var emptyEl = document.getElementById('traderQuoteEmpty');
        if (!tbody) return;
        fetch(API_BASE + '/bond/room/' + encodeURIComponent(currentRoomId) + '/quotes', { credentials: 'same-origin' })
            .then(function(r) { return r.json(); })
            .then(function(res) {
                if (res.code !== 200 || !Array.isArray(res.data)) {
                    if (wrap) wrap.classList.add('empty');
                    if (emptyEl) emptyEl.textContent = '加载失败';
                    return;
                }
                var list = res.data;
                tbody.innerHTML = '';
                if (list.length === 0) {
                    if (wrap) wrap.classList.add('empty');
                    if (emptyEl) emptyEl.textContent = '暂无采纳的报价';
                    return;
                }
                if (wrap) wrap.classList.remove('empty');
                list.forEach(function(q) {
                    var tr = document.createElement('tr');
                    var timeStr = (q.quote_time || q.update_time || q.create_time || '').toString().replace('T', ' ').substring(0, 16);
                    var opHtml = '<button type="button" class="btn btn-sm btn-outline-secondary trader-btn-edit" data-id="' + (q.id || '') + '" data-chat-log-id="' + (q.last_chat_log_id != null ? q.last_chat_log_id : '') + '" data-parse-result-id="' + (q.last_parse_result_id != null ? q.last_parse_result_id : '') + '" data-wxid="' + escapeHtml(q.trader_wxid || '') + '" data-name="' + escapeHtml(q.trader_name || '') + '" data-institution="' + escapeHtml(q.institution_name || '') + '" data-account="' + escapeHtml(q.account || '') + '" data-tranche="' + escapeHtml(q.tranche_name || '') + '" data-rate="' + (q.bid_rate != null ? q.bid_rate : '') + '" data-qty="' + (q.bid_quantity != null ? q.bid_quantity : '') + '" data-limit="' + escapeHtml(q.limit_ratio || '') + '" data-avoid="' + escapeHtml(q.avoid_institution || '') + '" data-remark="' + escapeHtml(q.custom_remark || '') + '">修改</button> ' +
                        '<button type="button" class="btn btn-sm btn-outline-danger trader-btn-delete" data-id="' + (q.id || '') + '">删除</button>';
                    tr.innerHTML =
                        '<td>' + escapeHtml(q.trader_name || q.trader_wxid || '') + '</td>' +
                        '<td>' + escapeHtml(q.institution_name || '') + '</td>' +
                        '<td>' + escapeHtml(q.account || '') + '</td>' +
                        '<td>' + escapeHtml(q.tranche_name || '') + '</td>' +
                        '<td>' + (q.bid_rate != null ? escapeHtml(String(q.bid_rate)) + '%' : '') + '</td>' +
                        '<td>' + escapeHtml(q.bid_quantity != null ? String(q.bid_quantity) : (q.volume_raw || '')) + '</td>' +
                        '<td>' + escapeHtml(q.limit_ratio || '') + '</td>' +
                        '<td>' + escapeHtml(q.avoid_institution || '') + '</td>' +
                        '<td>' + escapeHtml((q.custom_remark || '').substring(0, 30)) + '</td>' +
                        '<td>' + escapeHtml(timeStr) + '</td>' +
                        '<td class="trader-op-cell">' + opHtml + '</td>';
                    tbody.appendChild(tr);
                });
            })
            .catch(function() {
                if (wrap) wrap.classList.add('empty');
                if (emptyEl) emptyEl.textContent = '请求失败';
            });
    }

    function getParseResultScrollEl() {
        return document.getElementById('traderParseResultList');
    }

    function loadParseResults(roomId, options) {
        options = options || {};
        var container = getParseResultScrollEl();
        if (!container) return;
        if (!roomId) {
            renderParseResultList([]);
            return;
        }
        var scrollTop = options.preserveScroll ? container.scrollTop : 0;
        if (!options.silent) {
            container.innerHTML = '<div class="trader-parse-placeholder text-muted small py-2">加载解析结果…</div>';
        }
        var date = getSelectedDate();
        var url = API_BASE + '/bond/room/' + encodeURIComponent(roomId) + '/parse-results?date='
            + encodeURIComponent(date) + '&before_hour=' + PARSE_DAY_END_HOUR;
        fetch(url, { credentials: 'same-origin' })
            .then(parseJsonFromResponse)
            .then(function(res) {
                if (res.code === 200 && Array.isArray(res.data)) {
                    renderParseResultList(res.data);
                } else {
                    renderParseResultList([]);
                }
                if (options.preserveScroll) {
                    container.scrollTop = scrollTop;
                }
            })
            .catch(function() {
                renderParseResultList([]);
                if (options.preserveScroll) {
                    container.scrollTop = scrollTop;
                }
            });
    }

    function renderParseResultListInto(container, items) {
        if (!container) return;
        items.forEach(function(item) {
            var card = document.createElement('div');
            card.className = 'trader-parse-card' + (item.success ? '' : ' fail');
            if (item.chat_log_id != null) {
                card.setAttribute('data-chat-log-id', String(item.chat_log_id));
            }
            var timeStr = (item.speak_time || '').toString().replace('T', ' ').substring(0, 16);
            var rawContent = (item.raw_content || '').substring(0, 300);
            var originLineHtml = '<div class="trader-parse-origin"><strong>' + escapeHtml(item.wx_name || item.speaker_wxid || '') + '</strong> ' + escapeHtml(timeStr) + '</div>';
            if (!item.success) {
                card.innerHTML = originLineHtml + '<div class="trader-parse-fields"><table class="trader-parse-fields-table"><tr><th>原始消息</th><td>' + escapeHtml(rawContent) + '</td></tr></table></div><div class="text-danger small">解析失败' + (item.error_message ? '：' + escapeHtml(item.error_message) : '') + '</div>';
                container.appendChild(card);
                return;
            }
            var results = item.parse_results || [];
            if (item.parse_note && (!results || results.length === 0)) {
                card.innerHTML = originLineHtml + '<div class="text-success small">' + escapeHtml(item.parse_note) + '</div>';
                container.appendChild(card);
                return;
            }
            if (results.length === 0) {
                card.innerHTML = originLineHtml + '<div class="trader-parse-fields"><table class="trader-parse-fields-table"><tr><th>原始消息</th><td>' + escapeHtml(rawContent) + '</td></tr></table></div><div class="text-muted small">无有效报价字段</div>';
                container.appendChild(card);
                return;
            }
            results.forEach(function(r, idx) {
                var isAdopted = !!(r.adopted);
                var block = document.createElement('div');
                block.className = 'trader-parse-block' + (isAdopted ? ' adopted' : '');
                block.style.marginBottom = '8px';
                var adoptedBadge = isAdopted
                    ? '<span class="trader-parse-badge-adopted"><i class="fas fa-check-circle"></i> 已采纳</span>'
                    : '';
                var fieldsHtml = '<div class="trader-parse-fields"><table class="trader-parse-fields-table">' +
                    '<tr><th>原始消息</th><td>' + escapeHtml(rawContent) + '</td></tr>' +
                    '<tr><th>机构</th><td>' + escapeHtml(r.institution_name || '') + '</td></tr>' +
                    '<tr><th>账户</th><td>' + escapeHtml(r.account || '') + '</td></tr>' +
                    '<tr><th>券</th><td>' + escapeHtml(r.tranche_name || '') + '</td></tr>' +
                    '<tr><th>标位</th><td>' + (r.bid_rate != null ? r.bid_rate + '%' : '') + '</td></tr>' +
                    '<tr><th>投标量</th><td>' + (r.bid_quantity != null ? String(r.bid_quantity) : (r.volume_raw || '')) + '</td></tr>' +
                    '<tr><th>限比</th><td>' + escapeHtml(r.limit_ratio || '') + '</td></tr>' +
                    '<tr><th>备注</th><td>' + escapeHtml((r.custom_remark || '').substring(0, 80)) + '</td></tr>' +
                    '</table></div>';
                // 机构仅来自解析结果；无机构时保持空，勿用发言人姓名顶替（与解析展示一致）
                var institution = (r.institution_name || '').trim();
                var chatLogId = item.chat_log_id != null ? item.chat_log_id : '';
                var parseResultId = r.parse_result_id != null ? String(r.parse_result_id) : '';
                var btnAdopt = '<button type="button" class="btn btn-sm btn-primary trader-btn-adopt" data-flywheel-edited="0" data-parse-result-id="' + escapeHtml(parseResultId) + '" data-room="' + escapeHtml(currentRoomId) + '" data-chatlogid="' + escapeHtml(String(chatLogId)) + '" data-wxid="' + escapeHtml(item.speaker_wxid || '') + '" data-name="' + escapeHtml(item.wx_name || '') + '" data-institution="' + escapeHtml(institution) + '" data-account="' + escapeHtml(r.account || '') + '" data-tranche="' + escapeHtml(r.tranche_name || '') + '" data-rate="' + (r.bid_rate != null ? r.bid_rate : '') + '" data-qty="' + (r.bid_quantity != null ? r.bid_quantity : '') + '" data-volraw="' + escapeHtml(r.volume_raw || '') + '" data-limit="' + escapeHtml(r.limit_ratio || '') + '" data-avoid="' + escapeHtml(r.avoid_institution || '') + '" data-remark="' + escapeHtml(r.custom_remark || '') + '" data-holding="' + escapeHtml(r.holding_type || '') + '">采纳</button>';
                var btnReject = '<button type="button" class="btn btn-sm btn-outline-danger trader-btn-parse-reject" data-parse-result-id="' + escapeHtml(parseResultId) + '" data-chatlogid="' + escapeHtml(String(chatLogId)) + '">拒绝</button>';
                var btnManual = '<button type="button" class="btn btn-sm btn-outline-secondary trader-btn-parse-edit">手动修改</button>';
                var actionsHtml = isAdopted
                    ? '<div class="trader-parse-actions">' + adoptedBadge + '</div>'
                    : '<div class="trader-parse-actions">' + btnManual + ' ' + btnReject + ' ' + btnAdopt + '</div>';
                var originPart = idx === 0 ? originLineHtml : '';
                if (idx === 0 && isAdopted) {
                    originPart = '<div class="trader-parse-origin"><strong>' + escapeHtml(item.wx_name || item.speaker_wxid || '') + '</strong> '
                        + escapeHtml(timeStr) + ' ' + adoptedBadge + '</div>';
                } else if (idx > 0 && isAdopted) {
                    originPart = '<div class="trader-parse-origin">' + adoptedBadge + '</div>';
                }
                block.innerHTML = originPart + fieldsHtml + actionsHtml;
                card.appendChild(block);
            });
            container.appendChild(card);
        });
    }

    function renderParseResultList(items) {
        var container = getParseResultScrollEl();
        var placeholder = document.getElementById('traderParsePlaceholder');
        if (!container) return;
        if (placeholder) placeholder.remove();
        container.innerHTML = '';
        if (!items || items.length === 0) {
            var p = document.createElement('div');
            p.className = 'trader-parse-placeholder';
            p.id = 'traderParsePlaceholder';
            p.textContent = isDynamicDemoMode()
                ? getParsePlaceholderText()
                : '该群暂无已解析记录，请点击「开始解析」';
            container.appendChild(p);
            return;
        }
        renderParseResultListInto(container, items);
    }

    function doAdopt(payload) {
        if (!currentRoomId) return;
        fetch(API_BASE + '/bond/room/' + encodeURIComponent(currentRoomId) + '/adopt', {
            method: 'POST',
            credentials: 'same-origin',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify(payload)
        })
            .then(function(r) { return r.json(); })
            .then(function(res) {
                if (res.code === 200) {
                    loadQuotes();
                    if (currentRoomId) {
                        loadParseResults(currentRoomId, { preserveScroll: true, silent: true });
                    }
                } else {
                    alert(res.message || '采纳失败');
                }
            })
            .catch(function(e) {
                alert('请求失败：' + (e.message || ''));
            });
    }

    function bindButtons() {
        var btnLogout = document.getElementById('btnLogout');
        if (btnLogout && window.BondAuth && typeof window.BondAuth.logout === 'function') {
            btnLogout.addEventListener('click', function() {
                window.BondAuth.logout();
            });
        }
        var demoSwitch = document.getElementById('demoModeSwitch');
        if (demoSwitch) {
            demoSwitch.addEventListener('change', function() {
                applyDemoModeSwitch(!!demoSwitch.checked);
            });
        }
        updateParseButtonLabel();

        var btnParse = document.getElementById('btnStartParse');
        if (btnParse) {
            btnParse.addEventListener('click', function() {
                if (!currentRoomId) {
                    alert('请先选择左侧群聊');
                    return;
                }
                if (isDynamicDemoMode()) {
                    startDynamicDemo();
                    return;
                }
                var dateStr = getSelectedDate();
                var beforeHour = PARSE_DAY_END_HOUR;
                btnParse.disabled = true;
                btnParse.textContent = '解析中…';
                showParseProgressModal();
                var t0 = Date.now();

                function finishParseUi() {
                    btnParse.disabled = false;
                    updateParseButtonLabel();
                }

                var parseUrl = API_BASE + '/bond/room/' + encodeURIComponent(currentRoomId) + '/parse';
                var queueUrl = API_BASE + '/bond/room/' + encodeURIComponent(currentRoomId) + '/parse-queue?date=' + encodeURIComponent(dateStr) + '&before_hour=' + beforeHour;
                var parseSessionId = 'ps_' + Date.now() + '_' + Math.random().toString(36).slice(2, 10);
                var parseDoneMeta = { batchIdx: 0, logsDone: 0, total: 0 };

                fetch(queueUrl, { credentials: 'same-origin' })
                    .then(parseJsonFromResponse)
                    .then(function(qres) {
                        if (qres.code !== 200) throw new Error(qres.message || '无法获取待解析条数');
                        var initialTotal = Number((qres.data && qres.data.total != null) ? qres.data.total : 0) || 0;
                        parseDoneMeta.total = initialTotal;
                        if (initialTotal === 0) {
                            hideParseProgressModal();
                            finishParseUi();
                            alert('当前时间范围内没有待解析消息');
                            return null;
                        }
                        setParseProgressUI({
                            pct: 2,
                            msg: formatParseProgressMsg(0, initialTotal, initialTotal),
                            detail: '',
                        });
                        var allItems = [];
                        var prevQueueRem = initialTotal;
                        parseDoneMeta.batchIdx = 0;
                        parseDoneMeta.logsDone = 0;

                        function runOneBatch() {
                            parseDoneMeta.batchIdx++;
                            if (parseDoneMeta.batchIdx > MAX_PARSE_BATCHES) {
                                throw new Error('解析批次数超过上限（' + MAX_PARSE_BATCHES + '），已中止。请重试解析或联系本地维护者。');
                            }
                            var parseReq = {
                                date: dateStr,
                                before_hour: beforeHour,
                                limit: PARSE_BATCH_LIMIT,
                                session_id: parseSessionId,
                                batch_no: parseDoneMeta.batchIdx,
                            };
                            return fetch(parseUrl, {
                                method: 'POST',
                                credentials: 'same-origin',
                                headers: { 'Content-Type': 'application/json' },
                                body: JSON.stringify(parseReq),
                            })
                                .then(parseJsonFromResponse)
                                .then(function(res) {
                                    if (res.code !== 200) throw new Error(res.message || '解析失败');
                                    var payload = res.data;
                                    var items;
                                    var queueRem;
                                    var batchProc;
                                    if (Array.isArray(payload)) {
                                        items = payload;
                                        queueRem = 0;
                                        batchProc = items.length;
                                    } else {
                                        items = payload.items || [];
                                        queueRem = payload.queue_remaining != null ? payload.queue_remaining : 0;
                                        batchProc = payload.batch_processed != null ? payload.batch_processed : items.length;
                                    }
                                    for (var i = 0; i < items.length; i++) allItems.push(items[i]);
                                    parseDoneMeta.logsDone += batchProc > 0 ? batchProc : items.length;
                                    var doneCount = Math.min(
                                        initialTotal,
                                        Math.max(initialTotal - queueRem, parseDoneMeta.logsDone)
                                    );
                                    var pct = initialTotal > 0 ? Math.min(100, Math.round(100 * doneCount / initialTotal)) : (queueRem === 0 ? 100 : 0);
                                    setParseProgressUI({
                                        pct: pct,
                                        msg: formatParseProgressMsg(doneCount, initialTotal, queueRem),
                                        detail: '',
                                    });
                                    if (queueRem === 0) return allItems;
                                    if (batchProc === 0) {
                                        throw new Error('本轮未处理任何消息，但队列仍有剩余。请重试或查看服务器日志。');
                                    }
                                    if (queueRem >= prevQueueRem && parseDoneMeta.batchIdx > 1) {
                                        throw new Error('待解析条数未减少（仍为 ' + queueRem + '），可能解析未写库。请重启后端，请重试解析。');
                                    }
                                    prevQueueRem = queueRem;
                                    return runOneBatch();
                                });
                        }

                        return runOneBatch();
                    })
                    .then(function(allItems) {
                        if (allItems == null) return;
                        finishParseUi();
                        var total = parseDoneMeta.total || 0;
                        setParseProgressUI({
                            pct: 100,
                            msg: formatParseProgressMsg(total, total, 0),
                            detail: '',
                        });
                        var bar = document.getElementById('parseProgressBar');
                        if (bar) bar.classList.remove('progress-bar-striped', 'progress-bar-animated');
                        if (currentRoomId) {
                            loadParseResults(currentRoomId);
                            loadBondPanel(currentRoomId);
                        } else {
                            renderParseResultList(allItems);
                        }
                        setTimeout(function() {
                            hideParseProgressModal();
                        }, 600);
                    })
                    .catch(function(e) {
                        console.error('[bond-quote] parse failed', e);
                        finishParseUi();
                        var msg = (e && e.message) ? e.message : '请求失败';
                        setParseProgressUI({
                            pct: 0,
                            msg: '解析中断',
                            detail: '',
                            isError: true,
                            errorText: msg,
                        });
                        var bar = document.getElementById('parseProgressBar');
                        if (bar) bar.classList.remove('progress-bar-striped', 'progress-bar-animated');
                    });
            });
        }
        var btnExport = document.getElementById('btnExportExcel');
        if (btnExport) {
            btnExport.addEventListener('click', function() {
                if (!currentRoomId) {
                    alert('请先选择左侧群聊');
                    return;
                }
                window.open(API_BASE + '/bond/room/' + encodeURIComponent(currentRoomId) + '/export-excel', '_blank');
            });
        }
        var btnReset = document.getElementById('btnResetInit');
        if (btnReset) {
            // 演示环境禁用恢复初始化写操作
            btnReset.addEventListener('click', function() {
                alert('演示环境已禁用「恢复初始化」写操作。如需本地调试请联系维护者。');
            });
        }
        document.getElementById('traderParseResultList').addEventListener('click', function(e) {
            var editParseBtn = e.target && e.target.classList && e.target.classList.contains('trader-btn-parse-edit') ? e.target : (e.target.closest && e.target.closest('.trader-btn-parse-edit'));
            if (editParseBtn) {
                var block = editParseBtn.closest('.trader-parse-block');
                var adoptBtn = block ? block.querySelector('.trader-btn-adopt') : null;
                if (!adoptBtn) return;
                window._traderParseEditCtx = { adoptBtn: adoptBtn, block: block };
                document.getElementById('traderParseEditInstitution').value = adoptBtn.getAttribute('data-institution') || '';
                var accEl = document.getElementById('traderParseEditAccount');
                if (accEl) accEl.value = adoptBtn.getAttribute('data-account') || '';
                document.getElementById('traderParseEditTranche').value = adoptBtn.getAttribute('data-tranche') || '';
                document.getElementById('traderParseEditRate').value = adoptBtn.getAttribute('data-rate') || '';
                document.getElementById('traderParseEditQty').value = adoptBtn.getAttribute('data-qty') || '';
                document.getElementById('traderParseEditLimit').value = adoptBtn.getAttribute('data-limit') || '';
                document.getElementById('traderParseEditAvoid').value = adoptBtn.getAttribute('data-avoid') || '';
                document.getElementById('traderParseEditRemark').value = adoptBtn.getAttribute('data-remark') || '';
                if (window.bootstrap && typeof window.bootstrap.Modal !== 'undefined') {
                    var modalEl = document.getElementById('traderParseEditModal');
                    var modal = new window.bootstrap.Modal(modalEl);
                    modal.show();
                }
                return;
            }
            var rejBtn = e.target && e.target.classList && e.target.classList.contains('trader-btn-parse-reject') ? e.target : (e.target.closest && e.target.closest('.trader-btn-parse-reject'));
            if (rejBtn) {
                var pr = rejBtn.getAttribute('data-parse-result-id');
                var cl = rejBtn.getAttribute('data-chatlogid');
                if (!currentRoomId || !pr || !cl) return;
                var rs = window.prompt('拒绝原因（可选，将记入反样本）', '') || '';
                fetch(API_BASE + '/bond/room/' + encodeURIComponent(currentRoomId) + '/flywheel/reject', {
                    method: 'POST',
                    credentials: 'same-origin',
                    headers: { 'Content-Type': 'application/json' },
                    body: JSON.stringify({ chat_log_id: parseInt(cl, 10), parse_result_id: parseInt(pr, 10), reject_reason: rs })
                })
                    .then(function(r) { return r.json(); })
                    .then(function(res) {
                        if (res.code === 200) alert(res.message || '已记录');
                        else alert(res.message || '记录失败');
                    })
                    .catch(function(err) { alert('请求失败：' + (err.message || '')); });
                return;
            }
            var btn = e.target && e.target.classList && e.target.classList.contains('trader-btn-adopt') ? e.target : (e.target.closest && e.target.closest('.trader-btn-adopt'));
            if (!btn) return;
            var wxid = btn.getAttribute('data-wxid');
            var institution = (btn.getAttribute('data-institution') || '').trim();
            var tranche = btn.getAttribute('data-tranche');
            var rate = btn.getAttribute('data-rate');
            var qty = btn.getAttribute('data-qty');
            var volraw = btn.getAttribute('data-volraw');
            var limit = btn.getAttribute('data-limit');
            var remark = btn.getAttribute('data-remark');
            var holding = btn.getAttribute('data-holding');
            var avoid = btn.getAttribute('data-avoid');
            var account = btn.getAttribute('data-account');
            var chatLogId = btn.getAttribute('data-chatlogid');
            var parseResultId = btn.getAttribute('data-parse-result-id');
            var editedFlag = (btn.getAttribute('data-flywheel-edited') || '0') === '1';
            var payload = { tranche_name: tranche, trader_wxid: wxid, institution_name: institution };
            if (account) payload.account = account;
            if (rate !== '' && rate !== null) payload.bid_rate = parseFloat(rate);
            if (qty !== '' && qty !== null) payload.bid_quantity = parseFloat(qty);
            if (volraw) payload.volume_raw = volraw;
            if (limit) payload.limit_ratio = limit;
            if (remark) payload.custom_remark = remark;
            if (holding) payload.holding_type = holding;
            if (avoid) payload.avoid_institution = avoid;
            if (chatLogId !== '' && chatLogId != null) payload.last_chat_log_id = parseInt(chatLogId, 10);
            if (parseResultId !== '' && parseResultId != null) payload.last_parse_result_id = parseInt(parseResultId, 10);
            payload.flywheel_polarity = editedFlag ? 2 : 1;
            payload.flywheel_action = editedFlag ? 'adopt_edited' : 'adopt_raw';
            doAdopt(payload);
        });
        var parseEditSave = document.getElementById('traderParseEditSave');
        if (parseEditSave) {
            parseEditSave.addEventListener('click', function() {
                var ctx = window._traderParseEditCtx;
                if (!ctx || !ctx.adoptBtn || !ctx.block) return;
                var institution = document.getElementById('traderParseEditInstitution').value.trim();
                var accountVal = (document.getElementById('traderParseEditAccount') && document.getElementById('traderParseEditAccount').value.trim()) || '';
                var tranche = document.getElementById('traderParseEditTranche').value.trim();
                var rate = document.getElementById('traderParseEditRate').value.trim();
                var qty = document.getElementById('traderParseEditQty').value.trim();
                var limit = document.getElementById('traderParseEditLimit').value.trim();
                var avoid = document.getElementById('traderParseEditAvoid').value.trim();
                var remark = document.getElementById('traderParseEditRemark').value.trim();
                ctx.adoptBtn.setAttribute('data-institution', institution);
                ctx.adoptBtn.setAttribute('data-account', accountVal);
                ctx.adoptBtn.setAttribute('data-tranche', tranche);
                ctx.adoptBtn.setAttribute('data-rate', rate);
                ctx.adoptBtn.setAttribute('data-qty', qty);
                ctx.adoptBtn.setAttribute('data-limit', limit);
                ctx.adoptBtn.setAttribute('data-avoid', avoid);
                ctx.adoptBtn.setAttribute('data-remark', remark);
                ctx.adoptBtn.setAttribute('data-flywheel-edited', '1');
                var table = ctx.block && ctx.block.querySelector ? ctx.block.querySelector('.trader-parse-fields-table') : null;
                if (table) {
                    var rows = table.querySelectorAll('tr');
                    if (rows.length >= 2) rows[1].querySelector('td').textContent = institution;
                    if (rows.length >= 3) rows[2].querySelector('td').textContent = accountVal;
                    if (rows.length >= 4) rows[3].querySelector('td').textContent = tranche;
                    if (rows.length >= 5) rows[4].querySelector('td').textContent = rate ? rate + '%' : '';
                    if (rows.length >= 6) rows[5].querySelector('td').textContent = qty || '';
                    if (rows.length >= 7) rows[6].querySelector('td').textContent = limit;
                    if (rows.length >= 8) rows[7].querySelector('td').textContent = remark.substring(0, 80);
                }
                window._traderParseEditCtx = null;
                if (window.bootstrap && typeof window.bootstrap.Modal !== 'undefined') {
                    var modalEl = document.getElementById('traderParseEditModal');
                    var modal = window.bootstrap.Modal.getInstance(modalEl);
                    if (modal) modal.hide();
                }
            });
        }
        var tableWrap = document.getElementById('traderQuoteTableWrap');
        if (tableWrap) {
            tableWrap.addEventListener('click', function(e) {
                var editBtn = e.target && e.target.classList && e.target.classList.contains('trader-btn-edit') ? e.target : (e.target.closest && e.target.closest('.trader-btn-edit'));
                var delBtn = e.target && e.target.classList && e.target.classList.contains('trader-btn-delete') ? e.target : (e.target.closest && e.target.closest('.trader-btn-delete'));
                if (editBtn) {
                    openEditModal({
                        id: editBtn.getAttribute('data-id'),
                        last_chat_log_id: editBtn.getAttribute('data-chat-log-id'),
                        last_parse_result_id: editBtn.getAttribute('data-parse-result-id'),
                        trader_wxid: editBtn.getAttribute('data-wxid'),
                        trader_name: editBtn.getAttribute('data-name'),
                        institution_name: editBtn.getAttribute('data-institution'),
                        account: editBtn.getAttribute('data-account'),
                        tranche_name: editBtn.getAttribute('data-tranche'),
                        bid_rate: editBtn.getAttribute('data-rate'),
                        bid_quantity: editBtn.getAttribute('data-qty'),
                        limit_ratio: editBtn.getAttribute('data-limit'),
                        avoid_institution: editBtn.getAttribute('data-avoid'),
                        custom_remark: editBtn.getAttribute('data-remark')
                    });
                } else if (delBtn) {
                    var quoteId = delBtn.getAttribute('data-id');
                    if (!quoteId || !currentRoomId) return;
                    if (!confirm('确定删除这条报价记录？')) return;
                    fetch(API_BASE + '/bond/room/' + encodeURIComponent(currentRoomId) + '/quotes/' + quoteId, { method: 'DELETE', credentials: 'same-origin' })
                        .then(function(r) { return r.json(); })
                        .then(function(res) {
                            if (res.code === 200) {
                                loadQuotes();
                                if (currentRoomId) {
                                    loadParseResults(currentRoomId, { preserveScroll: true, silent: true });
                                }
                            } else alert(res.message || '删除失败');
                        })
                        .catch(function(err) { alert('请求失败：' + (err.message || '')); });
                }
            });
        }
        var editModal = document.getElementById('traderQuoteEditModal');
        var editSave = document.getElementById('traderQuoteEditSave');
        if (editModal && editSave) {
            editSave.addEventListener('click', function() {
                var wxid = document.getElementById('traderQuoteEditTraderName').getAttribute('data-wxid') || '';
                var institution = (document.getElementById('traderQuoteEditInstitution').value || '').trim();
                var accountEd = (document.getElementById('traderQuoteEditAccount') && document.getElementById('traderQuoteEditAccount').value || '').trim();
                var tranche = (document.getElementById('traderQuoteEditTranche').value || '').trim();
                var rate = document.getElementById('traderQuoteEditRate').value.trim();
                var qty = document.getElementById('traderQuoteEditQty').value.trim();
                var limit = document.getElementById('traderQuoteEditLimit').value.trim();
                var avoid = document.getElementById('traderQuoteEditAvoid').value.trim();
                var remark = document.getElementById('traderQuoteEditRemark').value.trim();
                if (!institution || !tranche) { alert('机构名称和券不能为空'); return; }
                var payload = { tranche_name: tranche, trader_wxid: wxid, institution_name: institution };
                if (accountEd) payload.account = accountEd;
                if (rate !== '') payload.bid_rate = parseFloat(rate);
                if (qty !== '') payload.bid_quantity = parseFloat(qty);
                if (limit) payload.limit_ratio = limit;
                if (avoid) payload.avoid_institution = avoid;
                if (remark) payload.custom_remark = remark;
                var clEl = document.getElementById('traderQuoteEditChatLogId');
                var prEl = document.getElementById('traderQuoteEditParseResultId');
                if (clEl && clEl.value) payload.last_chat_log_id = parseInt(clEl.value, 10);
                if (prEl && prEl.value) payload.last_parse_result_id = parseInt(prEl.value, 10);
                payload.flywheel_polarity = 2;
                payload.flywheel_action = 'final_quote_edit';
                if (window._traderFinalQuoteFlywheelOriginal) payload.flywheel_model_snapshot = window._traderFinalQuoteFlywheelOriginal;
                doAdopt(payload);
                if (window.bootstrap && typeof window.bootstrap.Modal !== 'undefined') {
                    var modal = window.bootstrap.Modal.getInstance(editModal);
                    if (modal) modal.hide();
                }
            });
        }
    }

    function openEditModal(row) {
        document.getElementById('traderQuoteEditId').value = row.id || '';
        var clH = document.getElementById('traderQuoteEditChatLogId');
        var prH = document.getElementById('traderQuoteEditParseResultId');
        if (clH) clH.value = row.last_chat_log_id != null && row.last_chat_log_id !== '' ? String(row.last_chat_log_id) : '';
        if (prH) prH.value = row.last_parse_result_id != null && row.last_parse_result_id !== '' ? String(row.last_parse_result_id) : '';
        window._traderFinalQuoteFlywheelOriginal = {
            institution_name: row.institution_name || '',
            account: row.account || '',
            tranche_name: row.tranche_name || '',
            bid_rate: row.bid_rate,
            bid_quantity: row.bid_quantity,
            limit_ratio: row.limit_ratio || '',
            avoid_institution: row.avoid_institution || '',
            custom_remark: row.custom_remark || ''
        };
        var nameEl = document.getElementById('traderQuoteEditTraderName');
        nameEl.value = row.trader_name || row.trader_wxid || '';
        nameEl.setAttribute('data-wxid', row.trader_wxid || '');
        document.getElementById('traderQuoteEditInstitution').value = row.institution_name || '';
        var qAcc = document.getElementById('traderQuoteEditAccount');
        if (qAcc) qAcc.value = row.account || '';
        document.getElementById('traderQuoteEditTranche').value = row.tranche_name || '';
        document.getElementById('traderQuoteEditRate').value = row.bid_rate != null && row.bid_rate !== '' ? row.bid_rate : '';
        document.getElementById('traderQuoteEditQty').value = row.bid_quantity != null && row.bid_quantity !== '' ? row.bid_quantity : '';
        document.getElementById('traderQuoteEditLimit').value = row.limit_ratio || '';
        document.getElementById('traderQuoteEditAvoid').value = row.avoid_institution || '';
        document.getElementById('traderQuoteEditRemark').value = row.custom_remark || '';
        if (window.bootstrap && typeof window.bootstrap.Modal !== 'undefined') {
            var modalEl = document.getElementById('traderQuoteEditModal');
            var modal = new window.bootstrap.Modal(modalEl);
            modal.show();
        }
    }

    function bindSearch() {
        var searchEl = document.getElementById('traderRoomSearch');
        if (searchEl) {
            searchEl.addEventListener('input', function() { renderRoomList(); });
            searchEl.addEventListener('keyup', function() { renderRoomList(); });
        }
    }

    function init() {
        loadRooms();
        bindSearch();
        bindButtons();
    }

    function boot() {
        if (document.readyState === 'loading') {
            document.addEventListener('DOMContentLoaded', init);
        } else {
            init();
        }
    }

    if (window.BondAuth && typeof window.BondAuth.requireAuthPage === 'function') {
        window.BondAuth.requireAuthPage(boot);
    } else {
        boot();
    }
})();

