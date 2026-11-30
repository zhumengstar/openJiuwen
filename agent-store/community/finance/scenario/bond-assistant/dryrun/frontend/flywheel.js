/**
 * 债券报价 — 数据飞轮：正反样本 + 解析耗时统计
 */
(function() {
    'use strict';

    var API_BASE = (function() {
        if (window.location && window.location.protocol && window.location.protocol.indexOf('http') === 0) {
            return window.location.origin + '/api';
        }
        // 非 http 预览时用相对路径，避免硬编码内网回环地址
        return '/api';
    })();

    var state = { page: 1, pageSize: 12, polarity: null, total: 0, activeTab: 'samples' };

    var FW_COMPARE_FIELDS = [
        { key: 'institution_name', label: '机构' },
        { key: 'account', label: '账户' },
        { key: 'tranche_name', label: '券' },
        { key: 'bid_rate', label: '标位', fmt: function(v) { return v != null && v !== '' ? String(v) + '%' : ''; } },
        { key: 'bid_quantity', label: '投标量' },
        { key: 'volume_raw', label: '量原文' },
        { key: 'limit_ratio', label: '限比' },
        { key: 'avoid_institution', label: '避开' },
        { key: 'custom_remark', label: '备注' },
        { key: 'holding_type', label: '持仓类型' }
    ];

    function escapeHtml(s) {
        if (s == null) return '';
        var div = document.createElement('div');
        div.textContent = s;
        return div.innerHTML;
    }

    function polarityLabel(p) {
        if (p === 1) return '<span class="fw-badge-pos"><i class="fas fa-check" style="font-size:0.65rem"></i> 正</span>';
        if (p === 2) return '<span class="fw-badge-neg">反</span>';
        return '—';
    }

    function actionLabel(a) {
        var map = { adopt_raw: '直接采纳', adopt_edited: '改后采纳', reject: '拒绝', final_quote_edit: '改已采纳' };
        return map[a] || escapeHtml(a || '');
    }

    function formatMs(ms) {
        var n = Number(ms);
        if (!isFinite(n) || n < 0) return '—';
        if (n < 1000) return n + ' ms';
        if (n < 60000) return (n / 1000).toFixed(1) + ' s';
        var m = Math.floor(n / 60000);
        var s = Math.round((n % 60000) / 1000);
        return m + ' 分 ' + s + ' 秒';
    }

    function parseFlywheelJson(val) {
        if (val == null || val === '') return null;
        if (typeof val === 'object') return val;
        try { return JSON.parse(val); } catch (e) { return null; }
    }

    function fieldDisplayVal(obj, field) {
        if (!obj) return '';
        var v = obj[field.key];
        if (field.fmt) return field.fmt(v);
        if (v == null) return '';
        return String(v).trim();
    }

    function buildFlywheelCompareTable(modelObj, humanObj, showHumanRow) {
        var cols = FW_COMPARE_FIELDS.map(function(f) { return f.label; });
        var modelVals = FW_COMPARE_FIELDS.map(function(f) { return fieldDisplayVal(modelObj, f); });
        var humanVals = FW_COMPARE_FIELDS.map(function(f) { return fieldDisplayVal(humanObj, f); });
        var html = '<table class="fw-compare-table"><thead><tr><th class="fw-col-label">来源</th>';
        cols.forEach(function(c) { html += '<th>' + escapeHtml(c) + '</th>'; });
        html += '</tr></thead><tbody>';
        html += '<tr class="fw-row-model"><td class="fw-col-label">大模型解析</td>';
        modelVals.forEach(function(v, i) {
            var cls = showHumanRow && humanVals[i] !== v ? 'fw-diff' : '';
            html += '<td' + (cls ? ' class="' + cls + '"' : '') + '>' + escapeHtml(v || '—') + '</td>';
        });
        html += '</tr>';
        if (showHumanRow) {
            html += '<tr class="fw-row-human"><td class="fw-col-label">人工确认/修改</td>';
            humanVals.forEach(function(v, i) {
                var cls = humanVals[i] !== modelVals[i] ? 'fw-diff' : '';
                html += '<td' + (cls ? ' class="' + cls + '"' : '') + '>' + escapeHtml(v || '—') + '</td>';
            });
            html += '</tr>';
        }
        html += '</tbody></table>';
        return html;
    }

    function setTab(tab) {
        state.activeTab = tab;
        var samplesBtn = document.getElementById('fwTabSamples');
        var statsBtn = document.getElementById('fwTabStats');
        var successBtn = document.getElementById('fwTabSuccess');
        var panelSamples = document.getElementById('fwPanelSamples');
        var panelStats = document.getElementById('fwPanelStats');
        var panelSuccess = document.getElementById('fwPanelSuccess');
        if (samplesBtn) samplesBtn.classList.toggle('active', tab === 'samples');
        if (statsBtn) statsBtn.classList.toggle('active', tab === 'stats');
        if (successBtn) successBtn.classList.toggle('active', tab === 'success');
        if (panelSamples) panelSamples.classList.toggle('active', tab === 'samples');
        if (panelStats) panelStats.classList.toggle('active', tab === 'stats');
        if (panelSuccess) panelSuccess.classList.toggle('active', tab === 'success');
        if (tab === 'stats') loadParseStats();
        if (tab === 'success') loadParseSuccessStats();
    }

    function loadSummary() {
        fetch(API_BASE + '/bond/flywheel/summary', { credentials: 'same-origin' })
            .then(function(r) { return r.json(); })
            .then(function(res) {
                if (res.code !== 200 || !res.data) return;
                document.getElementById('fwCntPos').textContent = res.data.positive != null ? res.data.positive : 0;
                document.getElementById('fwCntNeg').textContent = res.data.negative != null ? res.data.negative : 0;
                document.getElementById('fwCntTot').textContent = res.data.total != null ? res.data.total : 0;
            })
            .catch(function() {});
    }

    function sampleShowHumanRow(row, modelObj, humanObj) {
        var action = row.action_type || '';
        if (action === 'adopt_raw') return false;
        if (action === 'adopt_edited' || action === 'final_quote_edit' || action === 'reject') return true;
        if (humanObj && modelObj) {
            return FW_COMPARE_FIELDS.some(function(f) {
                return fieldDisplayVal(modelObj, f) !== fieldDisplayVal(humanObj, f);
            });
        }
        return !!humanObj;
    }

    function buildFieldsGrid(obj, diffAgainst) {
        obj = obj || {};
        var html = '<div class="fw-field-grid-wrap"><div class="fw-field-grid">';
        FW_COMPARE_FIELDS.forEach(function(f) {
            var v = fieldDisplayVal(obj, f);
            var empty = !v;
            var diff = !empty && diffAgainst && fieldDisplayVal(diffAgainst, f) !== v;
            html += '<div class="fw-field-item' + (diff ? ' fw-field-diff' : '') + (empty ? ' fw-field-empty' : '') + '">';
            html += '<span class="fw-field-label">' + escapeHtml(f.label) + '</span>';
            html += '<span class="fw-field-value">' + (empty ? '—' : escapeHtml(v)) + '</span></div>';
        });
        html += '</div></div>';
        return html;
    }

    function buildSampleCard(row) {
        var modelObj = parseFlywheelJson(row.model_json);
        var humanObj = parseFlywheelJson(row.human_json);
        var showHuman = sampleShowHumanRow(row, modelObj, humanObj);
        var isNeg = row.sample_polarity === 2;
        var ts = (row.create_time || '').toString().replace('T', ' ').substring(0, 19);
        var raw = (row.raw_message || '').trim();
        if (!raw && modelObj && modelObj.original_text) raw = String(modelObj.original_text);
        raw = raw.substring(0, 800);

        var html = '<article class="fw-sample-card' + (isNeg ? ' neg' : '') + '">';
        html += '<div class="fw-sample-meta">';
        html += '<span class="fw-meta-id">#' + escapeHtml(String(row.id)) + '</span>';
        html += polarityLabel(row.sample_polarity);
        html += '<span class="fw-meta-sep">·</span><span>' + actionLabel(row.action_type) + '</span>';
        html += '<span class="fw-meta-sep">·</span><span>' + escapeHtml(row.room_id || '—') + '</span>';
        if (row.chat_log_id != null) {
            html += '<span class="fw-meta-sep">·</span><span class="text-muted">语料 ' + escapeHtml(String(row.chat_log_id)) + '</span>';
        }
        html += '<span class="fw-meta-time">' + escapeHtml(ts) + '</span></div>';
        if (raw) {
            html += '<div class="fw-sample-raw"><div class="fw-sample-raw-label">聊天原文</div>';
            html += '<div class="fw-sample-raw-text">' + escapeHtml(raw) + '</div></div>';
        }
        html += '<div class="fw-sample-row fw-sample-row-model">';
        html += '<div class="fw-sample-row-head"><i class="fas fa-robot"></i> 大模型解析</div>';
        html += buildFieldsGrid(modelObj, null);
        html += '</div>';
        if (showHuman && humanObj) {
            html += '<div class="fw-sample-row fw-sample-row-human">';
            html += '<div class="fw-sample-row-head"><i class="fas fa-user-edit"></i> 人工确认</div>';
            html += buildFieldsGrid(humanObj, modelObj);
            html += '</div>';
        } else if (row.reject_reason) {
            html += '<div class="fw-sample-row fw-sample-row-human">';
            html += '<div class="fw-sample-row-head"><i class="fas fa-ban"></i> 拒绝原因</div>';
            html += '<div class="fw-sample-raw-text">' + escapeHtml(row.reject_reason) + '</div></div>';
        }
        html += '</article>';
        return html;
    }

    function loadSamples() {
        var q = '?page=' + state.page + '&page_size=' + state.pageSize;
        if (state.polarity === 1 || state.polarity === 2) q += '&polarity=' + state.polarity;
        fetch(API_BASE + '/bond/flywheel/samples' + q, { credentials: 'same-origin' })
            .then(function(r) { return r.json(); })
            .then(function(res) {
                var listEl = document.getElementById('fwSampleList');
                if (!listEl) return;
                if (res.code !== 200 || !res.data || !Array.isArray(res.data.items)) {
                    listEl.innerHTML = '<div class="fw-sample-empty">加载失败或无数据</div>';
                    return;
                }
                state.total = res.data.total || 0;
                var items = res.data.items;
                if (items.length === 0) {
                    listEl.innerHTML = '<div class="fw-sample-empty">暂无样本记录</div>';
                } else {
                    listEl.innerHTML = items.map(function(row) { return buildSampleCard(row); }).join('');
                }
                var pages = Math.max(1, Math.ceil(state.total / state.pageSize));
                document.getElementById('fwPageInfo').textContent =
                    '第 ' + state.page + ' / ' + pages + ' 页，共 ' + state.total + ' 条';
                document.getElementById('fwPrev').disabled = state.page <= 1;
                document.getElementById('fwNext').disabled = state.page >= pages;
            })
            .catch(function() {
                var listEl = document.getElementById('fwSampleList');
                if (listEl) listEl.innerHTML = '<div class="fw-sample-empty text-danger">请求失败</div>';
            });
    }

    function loadParseStats() {
        fetch(API_BASE + '/bond/parse-stats', { credentials: 'same-origin' })
            .then(function(r) { return r.json(); })
            .then(function(res) {
                if (res.code !== 200) {
                    var hint = res.message || '加载失败';
                    if (/bond_parse_timing_log|doesn.t exist|1146/i.test(hint)) {
                        hint = '本地演示库缺少必要数据表，请按 dryrun 文档初始化数据库后重试';
                    }
                    renderParseStatsEmpty(hint);
                    return;
                }
                if (!res.data) {
                    renderParseStatsEmpty('暂无数据');
                    return;
                }
                renderParseStats(res.data);
            })
            .catch(function() {
                renderParseStatsEmpty('请求失败（请确认已 git pull 并重启后端）');
            });
    }

    function renderParseStatsEmpty(msg) {
        ['fwParseCount', 'fwParseAvg', 'fwParseMax', 'fwParseMin'].forEach(function(id) {
            var el = document.getElementById(id);
            if (el) el.textContent = msg || '—';
        });
        var sub = document.getElementById('fwParseAvgSub');
        if (sub) sub.textContent = '';
        var modelBody = document.getElementById('fwModelStatsBody');
        if (modelBody) modelBody.innerHTML = '<tr><td colspan="5" class="text-center text-muted py-4">' + escapeHtml(msg || '暂无数据') + '</td></tr>';
        var tbody = document.getElementById('fwRecentParseBody');
        if (tbody) tbody.innerHTML = '<tr><td colspan="5" class="text-center text-muted py-4">' + escapeHtml(msg || '暂无数据') + '</td></tr>';
    }

    function renderParseStats(data) {
        var agg = data.llm_call || data.session || {};
        var count = agg.count || 0;

        document.getElementById('fwParseCount').textContent = count;
        document.getElementById('fwParseAvg').textContent = count ? formatMs(agg.avg_ms) : '—';
        document.getElementById('fwParseMax').textContent = count ? formatMs(agg.max_ms) : '—';
        document.getElementById('fwParseMin').textContent = count ? formatMs(agg.min_ms) : '—';
        var avgSub = document.getElementById('fwParseAvgSub');
        if (avgSub) avgSub.textContent = count ? ('约 ' + Math.round(agg.avg_ms || 0) + ' ms / 次调用') : '完成解析并调用大模型后才有数据';

        var modelBody = document.getElementById('fwModelStatsBody');
        if (modelBody) {
            modelBody.innerHTML = '';
            var byModel = data.by_model || [];
            var choices = data.model_choices || [];
            if (byModel.length === 0 && choices.length) {
                choices.forEach(function(mid) {
                    byModel.push({ model_id: mid, count: 0, min_ms: 0, max_ms: 0, avg_ms: 0 });
                });
            }
            if (byModel.length === 0) {
                modelBody.innerHTML = '<tr><td colspan="5" class="text-center text-muted py-4">暂无按模型统计，请先在助手页选择模型并解析</td></tr>';
            } else {
                byModel.forEach(function(row) {
                    var tr = document.createElement('tr');
                    var c = row.count || 0;
                    tr.innerHTML =
                        '<td><strong>' + escapeHtml(row.model_id || '—') + '</strong></td>' +
                        '<td>' + escapeHtml(String(c)) + '</td>' +
                        '<td>' + escapeHtml(c ? formatMs(row.avg_ms) : '—') + '</td>' +
                        '<td>' + escapeHtml(c ? formatMs(row.max_ms) : '—') + '</td>' +
                        '<td>' + escapeHtml(c ? formatMs(row.min_ms) : '—') + '</td>';
                    modelBody.appendChild(tr);
                });
            }
        }

        var tbody = document.getElementById('fwRecentParseBody');
        if (!tbody) return;
        tbody.innerHTML = '';
        var recent = data.recent_llm_calls || data.recent_sessions || [];
        if (recent.length === 0) {
            tbody.innerHTML = '<tr><td colspan="5" class="text-center text-muted py-4">暂无大模型调用记录，请先在助手页点击「开始解析」</td></tr>';
            return;
        }
        recent.forEach(function(row) {
            var tr = document.createElement('tr');
            var ts = (row.create_time || '').toString().replace('T', ' ').substring(0, 19);
            var chatId = row.chat_log_id != null ? row.chat_log_id : row.batch_no;
            tr.innerHTML =
                '<td>' + escapeHtml(ts) + '</td>' +
                '<td>' + escapeHtml(row.model_id || '—') + '</td>' +
                '<td>' + escapeHtml(row.room_id || '') + '</td>' +
                '<td>' + escapeHtml(chatId != null ? String(chatId) : '—') + '</td>' +
                '<td><span class="fw-badge-pos" style="background:#eff6ff;color:#2563eb">' + escapeHtml(formatMs(row.elapsed_ms)) + '</span></td>';
            tbody.appendChild(tr);
        });
    }

    function loadParseSuccessStats() {
        fetch(API_BASE + '/bond/parse-success-stats', { credentials: 'same-origin' })
            .then(function(r) { return r.json(); })
            .then(function(res) {
                if (res.code !== 200 || !res.data) {
                    renderParseSuccessEmpty(res.message || '加载失败');
                    return;
                }
                renderParseSuccessStats(res.data);
            })
            .catch(function() {
                renderParseSuccessEmpty('请求失败（请确认已 git pull 并重启后端）');
            });
    }

    function renderParseSuccessEmpty(msg) {
        ['fwSuccessTotal', 'fwSuccessOk', 'fwSuccessFail', 'fwSuccessRate'].forEach(function(id) {
            var el = document.getElementById(id);
            if (el) el.textContent = msg || '—';
        });
        var sub = document.getElementById('fwSuccessRateSub');
        if (sub) sub.textContent = '';
        var pie = document.getElementById('fwSuccessPie');
        if (pie) {
            pie.className = 'fw-pie fw-pie-empty';
            pie.style.background = '';
            pie.textContent = msg || '暂无数据';
        }
        var legend = document.getElementById('fwSuccessLegend');
        if (legend) legend.innerHTML = '';
        var body = document.getElementById('fwSuccessModelBody');
        if (body) body.innerHTML = '<tr><td colspan="5" class="text-center text-muted py-4">' + escapeHtml(msg || '暂无数据') + '</td></tr>';
    }

    function buildSuccessPieGradient(success, failure, unknown) {
        var total = success + failure + unknown;
        if (total <= 0) return null;
        var okPct = (success / total) * 100;
        var failPct = (failure / total) * 100;
        var okEnd = okPct;
        var failEnd = okEnd + failPct;
        var stops = [
            '#22c55e 0% ' + okEnd + '%',
            '#ef4444 ' + okEnd + '% ' + failEnd + '%',
        ];
        if (unknown > 0) {
            stops.push('#9ca3af ' + failEnd + '% 100%');
        } else {
            stops[1] = '#ef4444 ' + okEnd + '% 100%';
        }
        return 'conic-gradient(' + stops.join(', ') + ')';
    }

    function renderParseSuccessStats(data) {
        var total = data.total_calls || 0;
        var success = data.success || 0;
        var failure = data.failure || 0;
        var unknown = data.unknown || 0;

        document.getElementById('fwSuccessTotal').textContent = total;
        document.getElementById('fwSuccessOk').textContent = success;
        document.getElementById('fwSuccessFail').textContent = failure;
        var rateEl = document.getElementById('fwSuccessRate');
        if (rateEl) rateEl.textContent = data.success_rate != null ? data.success_rate + '%' : (total ? '0%' : '—');
        var rateSub = document.getElementById('fwSuccessRateSub');
        if (rateSub) {
            rateSub.textContent = total
                ? ('成功 ' + success + ' / 调用 ' + total + (unknown ? '，未归类 ' + unknown : ''))
                : '完成解析并调用大模型后才有数据';
        }

        var pie = document.getElementById('fwSuccessPie');
        var legend = document.getElementById('fwSuccessLegend');
        if (pie) {
            if (total <= 0) {
                pie.className = 'fw-pie fw-pie-empty';
                pie.style.background = '';
                pie.textContent = '暂无数据';
            } else {
                pie.className = 'fw-pie';
                pie.textContent = '';
                pie.style.background = buildSuccessPieGradient(success, failure, unknown);
            }
        }
        if (legend) {
            legend.innerHTML = '';
            var items = [
                { label: '成功', count: success, color: '#22c55e' },
                { label: '失败', count: failure, color: '#ef4444' },
            ];
            if (unknown > 0) items.push({ label: '未归类', count: unknown, color: '#9ca3af' });
            items.forEach(function(it) {
                var pct = total ? Math.round((it.count / total) * 1000) / 10 : 0;
                var li = document.createElement('li');
                li.innerHTML =
                    '<span class="fw-pie-swatch" style="background:' + it.color + '"></span>' +
                    '<span>' + escapeHtml(it.label) + ' ' + escapeHtml(String(it.count)) + ' 次</span>' +
                    '<span class="fw-pie-pct">' + escapeHtml(String(pct)) + '%</span>';
                legend.appendChild(li);
            });
        }

        var modelBody = document.getElementById('fwSuccessModelBody');
        if (!modelBody) return;
        modelBody.innerHTML = '';
        var byModel = data.by_model || [];
        var choices = data.model_choices || [];
        if (byModel.length === 0 && choices.length) {
            choices.forEach(function(mid) {
                byModel.push({ model_id: mid, total_calls: 0, success: 0, failure: 0, success_rate: null });
            });
        }
        if (byModel.length === 0) {
            modelBody.innerHTML = '<tr><td colspan="5" class="text-center text-muted py-4">暂无按模型统计，请先在助手页选择模型并解析</td></tr>';
            return;
        }
        byModel.forEach(function(row) {
            var tr = document.createElement('tr');
            var t = row.total_calls || 0;
            var rate = row.success_rate != null ? row.success_rate + '%' : (t ? '0%' : '—');
            tr.innerHTML =
                '<td><strong>' + escapeHtml(row.model_id || '—') + '</strong></td>' +
                '<td>' + escapeHtml(String(t)) + '</td>' +
                '<td>' + escapeHtml(String(row.success || 0)) + '</td>' +
                '<td>' + escapeHtml(String(row.failure || 0)) + '</td>' +
                '<td>' + escapeHtml(rate) + '</td>';
            modelBody.appendChild(tr);
        });
    }

    function clearParseStats() {
        if (!confirm('确定清空大模型解析耗时统计？此操作不可恢复。')) return;
        fetch(API_BASE + '/bond/parse-stats/clear', {
            method: 'POST',
            credentials: 'same-origin',
            headers: { 'Content-Type': 'application/json' },
        })
            .then(function(r) { return r.json(); })
            .then(function(res) {
                if (res.code === 200) {
                    loadParseStats();
                    loadParseSuccessStats();
                } else {
                    alert(res.message || '清空失败');
                }
            })
            .catch(function() { alert('请求失败'); });
    }

    function clearParseSuccessStats() {
        if (!confirm('确定清空解析成功率统计？将删除大模型调用记录，此操作不可恢复。')) return;
        fetch(API_BASE + '/bond/parse-success-stats/clear', {
            method: 'POST',
            credentials: 'same-origin',
            headers: { 'Content-Type': 'application/json' },
        })
            .then(function(r) { return r.json(); })
            .then(function(res) {
                if (res.code === 200) {
                    loadParseSuccessStats();
                    loadParseStats();
                } else {
                    alert(res.message || '清空失败');
                }
            })
            .catch(function() { alert('请求失败'); });
    }

    function showDetail(row) {
        var body = document.getElementById('fwDetailBody');
        if (!body) return;
        var modelObj = parseFlywheelJson(row.model_json);
        var humanObj = parseFlywheelJson(row.human_json);
        var action = row.action_type || '';
        var showHumanRow = action === 'adopt_edited' || action === 'final_quote_edit';
        if (!showHumanRow && humanObj && modelObj) {
            showHumanRow = FW_COMPARE_FIELDS.some(function(f) {
                return fieldDisplayVal(modelObj, f) !== fieldDisplayVal(humanObj, f);
            });
        }
        if (action === 'adopt_raw') showHumanRow = false;

        var raw = (row.raw_message || '').trim();
        if (!raw && modelObj && modelObj.original_text) raw = String(modelObj.original_text);
        raw = raw.substring(0, 4000);

        var html = '';
        html += '<div class="fw-detail-meta"><strong>极性</strong>：' + polarityLabel(row.sample_polarity)
            + ' &nbsp; <strong>动作</strong>：' + actionLabel(action) + '</div>';
        html += '<div class="fw-detail-meta"><strong>群</strong>：' + escapeHtml(row.room_id || '')
            + ' &nbsp; <strong>聊天 ID</strong>：' + escapeHtml(row.chat_log_id != null ? String(row.chat_log_id) : '—')
            + ' &nbsp; <strong>解析 ID</strong>：' + escapeHtml(row.parse_result_id != null ? String(row.parse_result_id) : '—') + '</div>';
        if (row.reject_reason) {
            html += '<div class="fw-detail-meta"><strong>拒绝原因</strong>：' + escapeHtml(row.reject_reason) + '</div>';
        }
        if (raw) {
            html += '<div class="fw-detail-section-title">聊天原文</div><div class="fw-raw-box">' + escapeHtml(raw) + '</div>';
        }
        html += '<div class="fw-detail-section-title">解析字段对比</div>';
        if (!modelObj && !humanObj) {
            html += '<p class="text-muted mb-0">暂无结构化解析快照</p>';
        } else if (!showHumanRow) {
            html += '<p class="text-muted small mb-2">正样本（直接采纳）：下表为大模型解析结果。</p>';
            html += buildFlywheelCompareTable(modelObj || humanObj, humanObj, false);
        } else {
            html += '<p class="text-muted small mb-2">反样本：第一行为大模型解析，第二行为人工修改；橙色为不一致字段。</p>';
            html += buildFlywheelCompareTable(modelObj, humanObj, true);
        }
        if (action === 'reject' && !showHumanRow) {
            html += '<p class="text-muted small mt-2 mb-0">本条为拒绝样本，仅保留模型解析结果。</p>';
        }
        body.innerHTML = html;
        if (window.bootstrap && window.bootstrap.Modal) {
            var m = new window.bootstrap.Modal(document.getElementById('fwDetailModal'));
            m.show();
        }
    }

    function setFilter(polarity) {
        state.polarity = polarity;
        state.page = 1;
        document.querySelectorAll('#fwFilterAll, #fwFilterPos, #fwFilterNeg').forEach(function(b) { b.classList.remove('active'); });
        if (polarity === null) document.getElementById('fwFilterAll').classList.add('active');
        else if (polarity === 1) document.getElementById('fwFilterPos').classList.add('active');
        else document.getElementById('fwFilterNeg').classList.add('active');
        loadSamples();
    }

    function init() {
        loadSummary();
        loadSamples();

        document.getElementById('fwTabSamples').addEventListener('click', function() { setTab('samples'); });
        document.getElementById('fwTabStats').addEventListener('click', function() { setTab('stats'); });
        var tabSuccess = document.getElementById('fwTabSuccess');
        if (tabSuccess) tabSuccess.addEventListener('click', function() { setTab('success'); });

        document.getElementById('fwRefreshSamples').addEventListener('click', function() {
            loadSummary();
            loadSamples();
        });
        var btnStats = document.getElementById('fwRefreshStats');
        if (btnStats) btnStats.addEventListener('click', loadParseStats);
        var btnClear = document.getElementById('fwClearParseStats');
        if (btnClear) btnClear.addEventListener('click', clearParseStats);
        var btnSuccess = document.getElementById('fwRefreshSuccess');
        if (btnSuccess) btnSuccess.addEventListener('click', loadParseSuccessStats);
        var btnClearSuccess = document.getElementById('fwClearParseSuccess');
        if (btnClearSuccess) btnClearSuccess.addEventListener('click', clearParseSuccessStats);

        document.getElementById('fwFilterAll').addEventListener('click', function() { setFilter(null); });
        document.getElementById('fwFilterPos').addEventListener('click', function() { setFilter(1); });
        document.getElementById('fwFilterNeg').addEventListener('click', function() { setFilter(2); });
        document.getElementById('fwPrev').addEventListener('click', function() {
            if (state.page > 1) { state.page--; loadSamples(); }
        });
        document.getElementById('fwNext').addEventListener('click', function() {
            var pages = Math.max(1, Math.ceil(state.total / state.pageSize));
            if (state.page < pages) { state.page++; loadSamples(); }
        });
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
