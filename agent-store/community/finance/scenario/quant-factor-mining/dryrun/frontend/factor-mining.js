/**
 * 量化因子挖掘 - 独立脚本：创建任务 / 历史任务 / 图表
 */
(function () {
    'use strict';
    /** 打开调试：在控制台执行 window.DEBUG_FACTOR_MINING = true 后刷新 */
    var DEBUG_MODE = !!(typeof window !== 'undefined' && window.DEBUG_FACTOR_MINING);

    function debugLog() {
        /* dryrun 公开发布：不向终端用户控制台输出内部耗时/诊断细节 */
        return;
    }

    /** 标的池列表（GET /api/factor-mining/pools），由服务端 data/factor_mining_pools.json 维护 */
    var poolState = { rows: [] };

    function apiBase() {
        return '/api';
    }

    /** 创建页：三路回测图表实例 */
    var chartCreate = { Ls: { hist: null, eq: null }, St: { hist: null, eq: null }, Acc: { hist: null, eq: null } };
    var chartCreateRendered = { Ls: false, St: false, Acc: false };
    var lastCreatePayload = null;
    /** 历史任务详情：三路回测图表实例（与创建页隔离） */
    var chartHistory = { Ls: { hist: null, eq: null }, St: { hist: null, eq: null }, Acc: { hist: null, eq: null } };
    var chartHistoryRendered = { Ls: false, St: false, Acc: false };
    var lastHistoryPayload = null;

    var COMPARE_IDS_KEY = 'fm_compare_task_ids_v1';
    var COMPARE_META_KEY = 'fm_compare_task_meta_v1';

    /** 当前页最近一次 GET /api/factor-mining/prompt-examples 的结果（非 localStorage，仅供本页筛选/渲染） */
    var lastFetchedPromptExamples = [];

    function loadCompareIds() {
        try {
            var j = localStorage.getItem(COMPARE_IDS_KEY);
            var arr = j ? JSON.parse(j) : [];
            return Array.isArray(arr) ? arr.filter(function (id) { return id; }) : [];
        } catch (e) {
            return [];
        }
    }

    function saveCompareIds(ids) {
        localStorage.setItem(COMPARE_IDS_KEY, JSON.stringify(ids || []));
    }

    function loadCompareMeta() {
        try {
            var j = localStorage.getItem(COMPARE_META_KEY);
            var o = j ? JSON.parse(j) : {};
            return o && typeof o === 'object' ? o : {};
        } catch (e2) {
            return {};
        }
    }

    function saveCompareMeta(meta) {
        localStorage.setItem(COMPARE_META_KEY, JSON.stringify(meta || {}));
    }

    function updateCompareBadge() {
        var n = loadCompareIds().length;
        var b = document.getElementById('fmCompareBadge');
        if (!b) return;
        b.textContent = n > 0 ? String(n) : '';
    }

    function poolLabelForId(poolId) {
        var pid = (poolId || '').trim();
        if (!pid) return '—';
        var found = (poolState.rows || []).filter(function (p) { return p.id === pid; })[0];
        if (found) {
            return found.name + (found.index_code ? '（' + found.index_code + '）' : '');
        }
        if (pid.indexOf('CUSTOM_') === 0) return '自定义（' + pid + '）';
        return pid;
    }

    /** 是否需提示「标的池不同」：有明确信息且不一致时返回 false（不兼容） */
    function poolsCompatible(ref, incoming) {
        var rp = (ref.pool_id || '').trim();
        var ip = (incoming.pool_id || '').trim();
        if (rp && ip) return rp === ip;
        var ru = (ref.universe || '').trim();
        var iu = (incoming.universe || '').trim();
        if (ru && iu) return ru === iu;
        return true;
    }

    function rememberTaskMeta(taskId, meta) {
        var m = loadCompareMeta();
        m[taskId] = {
            pool_id: (meta.pool_id || '').trim(),
            universe: (meta.universe || '').trim()
        };
        saveCompareMeta(m);
    }

    function forgetTaskMeta(taskId) {
        var m = loadCompareMeta();
        delete m[taskId];
        saveCompareMeta(m);
    }

    function tryAddToCompare(taskId, listTaskMeta) {
        if (!taskId) return;
        if (!listTaskMeta || listTaskMeta.status !== 'ok') {
            alert('仅成功任务可加入对比池');
            return;
        }
        var ids = loadCompareIds();
        if (ids.indexOf(taskId) >= 0) {
            alert('该任务已在对比池中');
            return;
        }
        var incoming = {
            pool_id: listTaskMeta.pool_id,
            universe: listTaskMeta.universe
        };
        if (ids.length) {
            var firstId = ids[0];
            var meta = loadCompareMeta();
            var ref = meta[firstId] || {};
            if (!poolsCompatible(ref, incoming)) {
                var msg =
                    '当前对比池中的方案与本次任务的标的池不一致（不同标的池下的回测指标不宜直接可比）。\n\n' +
                    '仍要加入对比池吗？';
                if (!window.confirm(msg)) return;
            }
        }
        ids.push(taskId);
        saveCompareIds(ids);
        rememberTaskMeta(taskId, incoming);
        updateCompareBadge();
        if (document.getElementById('fmPaneCompare') && document.getElementById('fmPaneCompare').classList.contains('active')) {
            renderComparePane();
        }
    }

    function removeFromCompare(taskId) {
        if (!taskId) return;
        var ids = loadCompareIds().filter(function (x) { return x !== taskId; });
        saveCompareIds(ids);
        forgetTaskMeta(taskId);
        updateCompareBadge();
        renderComparePane();
    }

    function bestColumnIndices(values, higherIsBetter) {
        var nums = [];
        values.forEach(function (v, i) {
            if (v != null && typeof v === 'number' && !isNaN(v)) nums.push({ v: v, i: i });
        });
        if (nums.length <= 1) return [];
        if (higherIsBetter) {
            var mx = Math.max.apply(null, nums.map(function (x) { return x.v; }));
            return nums.filter(function (x) { return x.v === mx; }).map(function (x) { return x.i; });
        }
        var mn = Math.min.apply(null, nums.map(function (x) { return x.v; }));
        return nums.filter(function (x) { return x.v === mn; }).map(function (x) { return x.i; });
    }

    function metricCellClass(colIdx, bestSet) {
        return bestSet[colIdx] ? 'fm-compare-best' : '';
    }

    function renderComparePane() {
        var root = document.getElementById('fmCompareRoot');
        if (!root) return;
        var ids = loadCompareIds();
        if (!ids.length) {
            root.innerHTML = '<p class="fm-empty-hint mb-0">对比池为空，请在历史任务列表中点击「添加对比」。</p>';
            return;
        }
        root.innerHTML = '<p class="fm-empty-hint mb-0">加载中…</p>';
        Promise.all(ids.map(function (id) {
            return fetch(apiBase() + '/factor-mining/tasks/' + encodeURIComponent(id) + '?lite=1', {
                headers: { Accept: 'application/json' }
            })
                .then(function (r) { return r.json(); })
                .then(function (res) {
                    if (!res || res.code !== 200 || !res.data) return { id: id, err: '加载失败' };
                    return { id: id, task: res.data };
                })
                .catch(function () {
                    return { id: id, err: '网络错误' };
                });
        }))
            .then(function (results) {
                var cols = results.map(function (r) {
                    if (r.err) {
                        return { id: r.id, err: r.err };
                    }
                    var t = r.task;
                    var d = t.data || {};
                    if (t.status !== 'ok' || !d) {
                        return { id: r.id, err: t.message || '任务无数据' };
                    }
                    ensureBacktestsOnPayload(d);
                    return { id: r.id, task: t, data: d };
                });
                cols.forEach(function (c) {
                    if (!c.err && c.data) {
                        rememberTaskMeta(c.id, { pool_id: c.data.pool_id, universe: c.data.universe });
                    }
                });

                function rowHtml(dim, cells, bestSet) {
                    var tr = '<tr>';
                    tr += '<td class="fm-compare-dim">' + escapeHtml(dim) + '</td>';
                    cells.forEach(function (c, i) {
                        var cls = metricCellClass(i, bestSet);
                        tr += '<td class="' + cls + '">' + c + '</td>';
                    });
                    tr += '</tr>';
                    return tr;
                }

                function sectionRowHtml(title, ncols) {
                    var tr = '<tr class="fm-compare-section">';
                    tr += '<td class="fm-compare-dim">' + escapeHtml(title) + '</td>';
                    for (var i = 0; i < ncols; i++) {
                        tr += '<td></td>';
                    }
                    tr += '</tr>';
                    return tr;
                }

                var n = cols.length;
                var thead = '<thead><tr><th class="fm-compare-dim">对比维度</th>';
                cols.forEach(function (c) {
                    thead += '<th class="fm-compare-col-head">';
                    if (c.err) {
                        thead += '<div class="fm-compare-head-title text-danger">加载失败</div>';
                        thead += '<div class="fm-compare-head-meta">' + escapeHtml(c.id || '') + '</div>';
                    } else {
                        thead += '<div class="fm-compare-head-title">' + escapeHtml(c.task.created_at || '') + '</div>';
                        thead += '<div class="fm-compare-head-meta">' + escapeHtml(c.task.prompt || '') + '</div>';
                    }
                    thead += '<button type="button" class="btn btn-sm btn-outline-secondary mt-2 fm-compare-remove" data-id="' +
                        escapeHtml(c.id) + '">从对比池移除</button>';
                    thead += '</th>';
                });
                thead += '</tr></thead>';

                var body = '<tbody>';

                var rowPrompt = cols.map(function (c) {
                    if (c.err) return '<span class="text-danger">' + escapeHtml(c.err) + '</span>';
                    return '<span class="fm-compare-prompt-wrap">' + escapeHtml(c.task.prompt || '') + '</span>';
                });
                var poolIds = cols.map(function (c) {
                    if (c.err) return '—';
                    var pid = (c.data.pool_id || '').trim();
                    return escapeHtml(pid ? poolLabelForId(pid) : (c.data.universe || '—'));
                });
                var universes = cols.map(function (c) {
                    if (c.err) return '—';
                    return escapeHtml(c.data.universe || '—');
                });
                var ranges = cols.map(function (c) {
                    if (c.err) return '—';
                    var sd = c.data.start_date || '';
                    var ed = c.data.end_date || '';
                    if (sd.length === 8) sd = sd.slice(0, 4) + '-' + sd.slice(4, 6) + '-' + sd.slice(6, 8);
                    if (ed.length === 8) ed = ed.slice(0, 4) + '-' + ed.slice(4, 6) + '-' + ed.slice(6, 8);
                    return escapeHtml(sd && ed ? sd + ' ~ ' + ed : '—');
                });

                body += rowHtml('创建时间', cols.map(function (c) {
                    if (c.err) return '—';
                    return escapeHtml(c.task.created_at || '—');
                }), []);
                body += rowHtml('需求摘要', rowPrompt, []);
                body += rowHtml('标的池', poolIds, []);
                body += rowHtml('标的说明', universes, []);
                body += rowHtml('回测区间', ranges, []);

                var modes = [
                    { key: 'long_short', title: '截面多空' },
                    { key: 'sim_trade', title: '组合模拟' },
                    { key: 'account_sim', title: '模拟账户' }
                ];

                modes.forEach(function (mode) {
                    body += sectionRowHtml(mode.title, n);
                    var metricsRows = [
                        { label: '累计收益率', key: 'total_return', higher: true },
                        { label: '夏普比率', key: 'sharpe', higher: true },
                        { label: '最大回撤', key: 'max_drawdown', higher: true }
                    ];
                    metricsRows.forEach(function (mr) {
                        var rawVals = cols.map(function (c) {
                            if (c.err) return null;
                            var bt = c.data.backtests && c.data.backtests[mode.key];
                            if (!bt || bt.error || !bt.metrics) return null;
                            var v = bt.metrics[mr.key];
                            return (v != null && !isNaN(Number(v))) ? Number(v) : null;
                        });
                        var disp = rawVals.map(function (v, i) {
                            if (cols[i].err) return '—';
                            if (v == null) return '—';
                            return mr.key === 'max_drawdown' ? fmtPct(v) : (mr.key === 'total_return' ? fmtPct(v) : fmtNum(v, 4));
                        });
                        var best = [];
                        if (rawVals.every(function (x) { return x == null; })) {
                            best = rawVals.map(function () { return false; });
                        } else {
                            var idx = bestColumnIndices(rawVals, mr.higher);
                            best = rawVals.map(function (_, i) { return idx.indexOf(i) >= 0; });
                        }
                        body += rowHtml(mr.label, disp, best);
                    });
                });

                body += '</tbody>';
                root.innerHTML =
                    '<div class="fm-compare-scroll"><table class="table table-bordered table-sm fm-compare-table">' +
                    thead + body + '</table></div>' +
                    '<p class="small text-muted mt-2 mb-0">同一行内<strong class="text-danger">标红</strong>为该项更优（多方案并列时可能多列同时标红）。三种回测口径不同，请勿跨区块混比。</p>';

                document.querySelectorAll('.fm-compare-remove').forEach(function (btn) {
                    btn.addEventListener('click', function () {
                        var id = btn.getAttribute('data-id');
                        if (id) removeFromCompare(id);
                    });
                });
            })
            .catch(function () {
                root.innerHTML = '<p class="text-danger mb-0">对比数据加载失败，请稍后重试。</p>';
            });
    }

    var stepLogs = [[], [], [], [], [], []];
    var stepListDelegationBound = false;

    var STEP_DEFS = [
        { title: '校验参数与标的池' },
        { title: '调用大模型生成因子（JSON）' },
        { title: '拉取行情与成分数据' },
        { title: '计算因子序列' },
        { title: '三种回测并行计算' },
        { title: '汇总结果与图表数据' }
    ];

    function pad2(n) {
        return n < 10 ? '0' + n : String(n);
    }

    function todayDateInputValue() {
        var d = new Date();
        return d.getFullYear() + '-' + pad2(d.getMonth() + 1) + '-' + pad2(d.getDate());
    }

    function setDefaultDates() {
        var s = document.getElementById('fmStart');
        var e = document.getElementById('fmEnd');
        if (s && !s.value) s.value = '2020-01-01';
        if (e && !e.value) e.value = todayDateInputValue();
    }

    function renderStepsPlaceholder() {
        var ul = document.getElementById('fmStepList');
        if (!ul) return;
        ul.innerHTML = '<li class="small text-muted py-2">尚未开始，请点击「生成因子并回测」。</li>';
    }

    function resetStepLogs() {
        stepLogs = STEP_DEFS.map(function () {
            return [];
        });
    }

    function appendStepLog(index, line) {
        if (index < 0 || index >= STEP_DEFS.length) return;
        var ts = new Date().toISOString().slice(11, 23);
        stepLogs[index].push('[' + ts + '] ' + String(line));
        var li = document.getElementById('fmStep_' + index);
        if (!li) return;
        var pre = li.querySelector('.fm-step-log');
        if (pre) pre.textContent = stepLogs[index].join('\n');
    }

    function ensureStepListDelegation() {
        if (stepListDelegationBound) return;
        var ul = document.getElementById('fmStepList');
        if (!ul) return;
        stepListDelegationBound = true;
        ul.addEventListener('click', function (ev) {
            var btn = ev.target.closest('.fm-step-head');
            if (!btn || !ul.contains(btn)) return;
            ev.preventDefault();
            var li = btn.closest('.fm-step-item');
            if (li) li.classList.toggle('fm-step-open');
        });
    }

    function initStepsPending() {
        var ul = document.getElementById('fmStepList');
        if (!ul) return;
        resetStepLogs();
        ul.innerHTML = '';
        ensureStepListDelegation();
        STEP_DEFS.forEach(function (def, i) {
            var li = document.createElement('li');
            li.className = 'fm-step-item fm-step-pending';
            li.id = 'fmStep_' + i;
            li.innerHTML =
                '<button type="button" class="fm-step-head" aria-expanded="false">' +
                '<span class="fm-step-chevron" aria-hidden="true">▶</span>' +
                '<span class="fm-step-title">' + escapeHtml(def.title) + '</span>' +
                '<span class="fm-step-detail"></span>' +
                '</button>' +
                '<div class="fm-step-panel">' +
                '<pre class="fm-step-log"></pre>' +
                '</div>';
            ul.appendChild(li);
        });
    }

    function setStepStatus(index, status, detail) {
        var li = document.getElementById('fmStep_' + index);
        if (!li) return;
        var wasOpen = li.classList.contains('fm-step-open');
        li.className = 'fm-step-item fm-step-' + status;
        if (status === 'error' || wasOpen) {
            li.classList.add('fm-step-open');
        }
        var det = li.querySelector('.fm-step-detail');
        if (det) det.textContent = detail || '';
    }

    function fmtPct(x) {
        if (x == null || isNaN(x)) return '—';
        return (x * 100).toFixed(2) + '%';
    }

    function fmtNum(x, d) {
        d = d || 4;
        if (x == null || isNaN(x)) return '—';
        return Number(x).toFixed(d);
    }

    function destroyChartsCreate() {
        ['Ls', 'St', 'Acc'].forEach(function (s) {
            if (chartCreate[s].hist) {
                chartCreate[s].hist.destroy();
                chartCreate[s].hist = null;
            }
            if (chartCreate[s].eq) {
                chartCreate[s].eq.destroy();
                chartCreate[s].eq = null;
            }
        });
        chartCreateRendered = { Ls: false, St: false, Acc: false };
    }

    function destroyChartsHistory() {
        ['Ls', 'St', 'Acc'].forEach(function (s) {
            if (chartHistory[s].hist) {
                chartHistory[s].hist.destroy();
                chartHistory[s].hist = null;
            }
            if (chartHistory[s].eq) {
                chartHistory[s].eq.destroy();
                chartHistory[s].eq = null;
            }
        });
        chartHistoryRendered = { Ls: false, St: false, Acc: false };
        lastHistoryPayload = null;
    }

    function renderChartsOnCanvas(canvasHist, canvasEq, d) {
        var dist = d.factor_distribution || {};
        var labels = dist.labels || [];
        var counts = dist.counts || [];
        var ch = null;
        var ce = null;
        if (canvasHist && labels.length) {
            ch = new window.Chart(canvasHist.getContext('2d'), {
                type: 'bar',
                data: {
                    labels: labels,
                    datasets: [{
                        label: '频数',
                        data: counts,
                        backgroundColor: 'rgba(99, 102, 241, 0.65)',
                        borderColor: 'rgba(79, 70, 229, 0.9)',
                        borderWidth: 1
                    }]
                },
                options: {
                    responsive: true,
                    maintainAspectRatio: false,
                    plugins: { legend: { display: false } },
                    scales: {
                        x: { ticks: { maxRotation: 45, minRotation: 45, font: { size: 9 } } },
                        y: { beginAtZero: true }
                    }
                }
            });
        }
        var curve = d.equity_curve || [];
        var bench = d.benchmark_curve || [];
        if (canvasEq && curve.length) {
            var labels = curve.map(function (p) { return p.date; });
            var stratLabel = '策略净值';
            if (d.backtest_mode === 'account_sim') {
                stratLabel = '账户净值（模拟）';
            } else if (d.backtest_mode === 'sim_trade') {
                stratLabel = '多头组合（等权·组合模拟）';
            } else if (d.backtest_mode === 'long_short') {
                stratLabel = '多空组合（因子分层）';
            }
            var datasets = [{
                label: stratLabel,
                data: curve.map(function (p) { return p.equity; }),
                borderColor: 'rgb(16, 185, 129)',
                backgroundColor: 'rgba(16, 185, 129, 0.08)',
                fill: true,
                tension: 0.15,
                pointRadius: 0
            }];
            if (bench.length === curve.length && bench.length > 0) {
                datasets.push({
                    label: d.benchmark_label || '基准指数',
                    data: bench.map(function (p) { return p.equity; }),
                    borderColor: 'rgb(100, 116, 139)',
                    backgroundColor: 'transparent',
                    fill: false,
                    tension: 0.12,
                    pointRadius: 0,
                    borderDash: [5, 4]
                });
            }
            ce = new window.Chart(canvasEq.getContext('2d'), {
                type: 'line',
                data: {
                    labels: labels,
                    datasets: datasets
                },
                options: {
                    responsive: true,
                    maintainAspectRatio: false,
                    plugins: {
                        legend: {
                            display: datasets.length > 1,
                            position: 'bottom',
                            labels: { boxWidth: 10, font: { size: 11 }, padding: 12 }
                        }
                    },
                    scales: { x: { ticks: { maxTicksLimit: 12 } } }
                }
            });
        }
        return { ch: ch, ce: ce };
    }

    function _fmtMoney(x) {
        if (x == null || isNaN(x)) return '—';
        return '¥' + Number(x).toLocaleString('zh-CN', { minimumFractionDigits: 2, maximumFractionDigits: 2 });
    }

    function _fillsSummaryHtml(fills, total) {
        var buyCount = 0;
        var sellCount = 0;
        var buyAmount = 0;
        var sellAmount = 0;
        var feeAmount = 0;
        var codeMap = {};
        var firstDate = '';
        var lastDate = '';
        fills.forEach(function (f) {
            var side = String(f.side || '').toLowerCase();
            var amt = Number(f.amount || 0);
            var fee = Number(f.fee || 0);
            var td = String(f.trade_date || '');
            var code = String(f.ts_code || '');
            if (side === 'buy') {
                buyCount += 1;
                buyAmount += amt;
            } else if (side === 'sell') {
                sellCount += 1;
                sellAmount += amt;
            }
            feeAmount += fee;
            if (code) codeMap[code] = true;
            if (!firstDate || td < firstDate) firstDate = td;
            if (!lastDate || td > lastDate) lastDate = td;
        });
        var uniqueCodes = Object.keys(codeMap).length;
        var netFlow = sellAmount - buyAmount - feeAmount;
        return '<div class="table-responsive mb-2 fm-fills-summary-responsive"><table class="table table-bordered table-sm fm-fills-summary-table mb-0">' +
            '<thead class="table-light"><tr><th>成交总笔数</th><th>买入笔数</th><th>卖出笔数</th><th>涉及股票数</th><th>买入成交额</th><th>卖出成交额</th><th>总费用</th><th>净流入（卖-买-费）</th><th>成交区间</th></tr></thead>' +
            '<tbody><tr><td>' + total + '</td><td class="text-danger">' + buyCount + '</td><td class="text-success">' + sellCount + '</td><td>' + uniqueCodes + '</td><td>' + _fmtMoney(buyAmount) + '</td><td>' + _fmtMoney(sellAmount) + '</td><td>' + _fmtMoney(feeAmount) + '</td><td title="仅统计已成交现金流水；期末持仓市值不计入">' + _fmtMoney(netFlow) + '</td><td>' + (firstDate && lastDate ? (escapeHtml(firstDate) + ' ~ ' + escapeHtml(lastDate)) : '—') + '</td></tr></tbody></table></div>';
    }

    function _fillRowHtml(f) {
        var qtyDisp = (f.qty != null && Math.abs(f.qty - Math.round(f.qty)) < 1e-6) ? String(Math.round(f.qty)) : fmtNum(f.qty, 2);
        var dir = (f.side === 'buy') ? '买' : '卖';
        var rowCls = (f.side === 'buy') ? 'fm-fill-row-buy' : 'fm-fill-row-sell';
        var sideBadgeCls = (f.side === 'buy') ? 'fm-fill-side-buy' : 'fm-fill-side-sell';
        var stockName = (f.stock_name || f.name || '').trim();
        var codeCell = '<div class="fm-fill-code">' + escapeHtml(f.ts_code || '') + '</div>';
        if (stockName) {
            codeCell += '<div class="fm-fill-name">' + escapeHtml(stockName) + '</div>';
        }
        var pnlCell = '—';
        if (String(f.side || '').toLowerCase() === 'sell' && f.realized_pnl != null && !isNaN(Number(f.realized_pnl))) {
            var rp = Number(f.realized_pnl);
            var pnlCls = rp >= 0 ? 'fm-fill-pnl-pos' : 'fm-fill-pnl-neg';
            pnlCell = '<span class="' + pnlCls + '">' + _fmtMoney(rp) + '</span>';
        }
        return '<tr class="' + rowCls + '"><td><span class="fm-fill-side ' + sideBadgeCls + '">' + escapeHtml(dir) + '</span></td><td>' + codeCell + '</td><td>' + qtyDisp + '</td><td>' +
            fmtNum(f.price, 4) + '</td><td>' + fmtNum(f.amount, 2) + '</td><td>' + fmtNum(f.fee, 2) + '</td><td class="text-end">' + pnlCell + '</td></tr>';
    }

    function mergeHistoryAccountFillsPayload(dataObj, payload) {
        if (!dataObj || !payload) return;
        var bt = dataObj.backtests || (dataObj.backtests = {});
        var acc = bt.account_sim || {};
        acc = Object.assign({}, acc);
        acc.account_fills = payload.account_fills || [];
        if (payload.fills_total != null) {
            acc.fills_total = payload.fills_total;
        }
        delete acc.fills_deferred;
        bt.account_sim = acc;
        dataObj.backtests = bt;
        if (Object.prototype.hasOwnProperty.call(dataObj, 'account_fills')) {
            dataObj.account_fills = acc.account_fills;
        }
        delete dataObj.fills_deferred;
    }

    function fillAccountFills(d, containerId) {
        var w = document.getElementById(containerId);
        if (!w) return;
        if (d.backtest_mode !== 'account_sim') {
            w.style.display = 'none';
            w.innerHTML = '';
            return;
        }
        var fills = d.account_fills || [];
        if (d.fills_deferred && (!fills || !fills.length)) {
            w.style.display = 'block';
            var totalHint = (d.fills_total != null) ? String(d.fills_total) : '—';
            w.innerHTML = '<div class="fm-account-fills"><p class="small text-muted mb-0">成交明细（共 ' +
                escapeHtml(totalHint) + ' 笔）正在加载…</p></div>';
            return;
        }
        if (!fills.length) {
            w.style.display = 'none';
            w.innerHTML = '';
            return;
        }
        w.style.display = 'block';
        var total = d.fills_total != null ? d.fills_total : fills.length;
        var byDate = {};
        fills.forEach(function (f) {
            var td = String(f.trade_date || '');
            if (!byDate[td]) byDate[td] = [];
            byDate[td].push(f);
        });
        var tree = {};
        Object.keys(byDate).forEach(function (td) {
            if (td.length < 8) return;
            var y = td.slice(0, 4);
            var m = td.slice(4, 6);
            var day = td.slice(6, 8);
            if (!tree[y]) tree[y] = {};
            if (!tree[y][m]) tree[y][m] = {};
            tree[y][m][day] = byDate[td];
        });

        var html = '<div class="fm-account-fills"><p class="small fw-semibold mb-2">成交明细（共 ' + total + ' 笔）</p>';
        html += _fillsSummaryHtml(fills, total);
        html += '<div class="fm-fills-scroll-area"><div class="fm-fills-tree">';
        var years = Object.keys(tree).sort().reverse();
        years.forEach(function (year) {
            html += '<details class="fm-fills-year"><summary class="fm-fills-summary">' + escapeHtml(year) + ' 年</summary><div class="fm-fills-nested">';
            var months = Object.keys(tree[year]).sort().reverse();
            months.forEach(function (month) {
                html += '<details class="fm-fills-month"><summary class="fm-fills-summary">' + escapeHtml(year) + '-' + escapeHtml(month) + '</summary><div class="fm-fills-nested">';
                var days = Object.keys(tree[year][month]).sort().reverse();
                days.forEach(function (day) {
                    var td = year + month + day;
                    var rows = tree[year][month][day];
                    html += '<details class="fm-fills-day"><summary class="fm-fills-summary">' + escapeHtml(td) + ' · ' + rows.length + ' 笔</summary>';
                    html += '<div class="table-responsive px-2 pb-2"><table class="table table-sm table-bordered mb-0 fm-fills-detail-table">';
                    html += '<thead class="table-light"><tr><th>方向</th><th>代码/名称</th><th>数量</th><th>成交价</th><th>成交额</th><th>费用</th><th>收益额（卖出）</th></tr></thead><tbody>';
                    rows.forEach(function (f) {
                        html += _fillRowHtml(f);
                    });
                    html += '</tbody></table></div></details>';
                });
                html += '</div></details>';
            });
            html += '</div></details>';
        });
        html += '</div></div></div>';
        w.innerHTML = html;
    }

    function ensureBacktestsOnPayload(d) {
        if (!d || d.backtests) return d;
        var mode = d.backtest_mode || 'long_short';
        var block = {
            backtest_mode: mode,
            backtest_mode_label: d.backtest_mode_label,
            metrics: d.metrics,
            equity_curve: d.equity_curve,
            benchmark_curve: d.benchmark_curve,
            benchmark_label: d.benchmark_label,
            account_fills: d.account_fills,
            fills_total: d.fills_total,
            initial_capital: d.initial_capital,
            account_exec_note: d.account_exec_note
        };
        d.backtests = {};
        d.backtests[mode] = block;
        ['long_short', 'sim_trade', 'account_sim'].forEach(function (k) {
            if (k !== mode) {
                d.backtests[k] = { error: '该历史任务为旧版格式，仅保存了当时所选单一回测方式。请重新运行任务以查看三种回测。' };
            }
        });
        return d;
    }

    function mergedForTab(d, tabKey) {
        var bt = d.backtests && d.backtests[tabKey];
        if (!bt || bt.error) return null;
        return Object.assign({}, bt, {
            factor_distribution: d.factor_distribution,
            backtest_mode: tabKey
        });
    }

    function backtestPaneIds(suffix, panePrefix) {
        if (panePrefix === 'history') {
            return {
                err: 'fmHBtErr' + suffix,
                body: 'fmHBtBody' + suffix,
                meta: 'fmHUniverseMeta' + suffix,
                mRet: 'fmHMRet' + suffix,
                mSharpe: 'fmHMSharpe' + suffix,
                mDd: 'fmHMDd' + suffix,
                fillsWrap: 'fmHAccountFillsWrapAcc'
            };
        }
        return {
            err: 'fmBtErr' + suffix,
            body: 'fmBtBody' + suffix,
            meta: 'fmUniverseMeta' + suffix,
            mRet: 'fmMRet' + suffix,
            mSharpe: 'fmMSharpe' + suffix,
            mDd: 'fmMDd' + suffix,
            fillsWrap: 'fmAccountFillsWrapAcc'
        };
    }

    function fillOneBacktestPane(d, suffix, tabKey, panePrefix) {
        panePrefix = panePrefix || 'create';
        var ids = backtestPaneIds(suffix, panePrefix);
        var bt = d.backtests && d.backtests[tabKey];
        var errEl = document.getElementById(ids.err);
        var bodyEl = document.getElementById(ids.body);
        if (!bt || bt.error) {
            if (errEl) {
                errEl.textContent = (bt && bt.error) ? bt.error : '无回测数据';
                errEl.classList.remove('d-none');
            }
            if (bodyEl) bodyEl.classList.add('d-none');
            if (suffix === 'Acc') {
                var wAcc = document.getElementById(ids.fillsWrap);
                if (wAcc) {
                    wAcc.style.display = 'none';
                    wAcc.innerHTML = '';
                }
            }
            return;
        }
        if (errEl) errEl.classList.add('d-none');
        if (bodyEl) bodyEl.classList.remove('d-none');
        var extraIc = '';
        if (tabKey === 'account_sim') {
            if (bt.initial_capital != null) {
                extraIc += '起始资金 ¥' + Number(bt.initial_capital).toLocaleString('zh-CN') + ' · ';
            }
            if (bt.account_exec_note) {
                extraIc += bt.account_exec_note + ' · ';
            }
        }
        var metaEl = document.getElementById(ids.meta);
        if (metaEl) {
            metaEl.textContent =
                extraIc + (bt.backtest_mode_label ? bt.backtest_mode_label + ' · ' : '') + (d.universe || '') + ' · 区间 ' + (d.start_date || '') + ' ~ ' + (d.end_date || '');
        }
        var m = bt.metrics || {};
        var elR = document.getElementById(ids.mRet);
        var elS = document.getElementById(ids.mSharpe);
        var elD = document.getElementById(ids.mDd);
        if (elR) elR.textContent = fmtPct(m.total_return);
        if (elS) elS.textContent = fmtNum(m.sharpe, 4);
        if (elD) elD.textContent = fmtPct(m.max_drawdown);
        if (suffix === 'Acc') {
            var mergedAcc = mergedForTab(d, 'account_sim');
            if (mergedAcc) fillAccountFills(mergedAcc, ids.fillsWrap);
        }
    }

    function fillFactorBlockCreate(d) {
        document.getElementById('fmFactorCodeOut').textContent = d.factor_code || d.formula || '';
        document.getElementById('fmExplainOut').textContent = d.factor_explanation || d.explanation || '';
        document.getElementById('fmRiskOut').textContent = d.risk_reminder || '—';
        var fr = document.getElementById('fmResult');
        fr.style.display = 'flex';
        fr.style.flexDirection = 'column';
        fr.style.gap = '1rem';
    }

    function fillResultTextCreate(d) {
        ensureBacktestsOnPayload(d);
        fillFactorBlockCreate(d);
        fillOneBacktestPane(d, 'Ls', 'long_short', 'create');
        fillOneBacktestPane(d, 'St', 'sim_trade', 'create');
        fillOneBacktestPane(d, 'Acc', 'account_sim', 'create');
    }

    function ensureChartsForSuffix(suffix, tabKey, context) {
        context = context || 'create';
        var payload = context === 'history' ? lastHistoryPayload : lastCreatePayload;
        if (!payload) return;
        var d = payload;
        if (typeof window.Chart === 'undefined') {
            throw new Error('Chart.js 未加载。请确认页面已引入 /common/js/vendor/chart.umd.min.js 后刷新。');
        }
        var rendered = context === 'history' ? chartHistoryRendered : chartCreateRendered;
        var charts = context === 'history' ? chartHistory : chartCreate;
        var idPre = context === 'history' ? 'fmHChart' : 'fmChart';
        if (rendered[suffix]) {
            if (charts[suffix].hist && charts[suffix].hist.resize) charts[suffix].hist.resize();
            if (charts[suffix].eq && charts[suffix].eq.resize) charts[suffix].eq.resize();
            return;
        }
        var merged = mergedForTab(d, tabKey);
        if (!merged) return;
        var canvasH = document.getElementById(idPre + 'Hist' + suffix);
        var canvasE = document.getElementById(idPre + 'Equity' + suffix);
        var o = renderChartsOnCanvas(canvasH, canvasE, merged);
        charts[suffix].hist = o.ch;
        charts[suffix].eq = o.ce;
        rendered[suffix] = true;
    }

    function fillResultChartsCreate(d) {
        if (typeof window.Chart === 'undefined') {
            throw new Error('Chart.js 未加载。请确认页面已引入 /common/js/vendor/chart.umd.min.js 后刷新。');
        }
        destroyChartsCreate();
        lastCreatePayload = d;
        ensureChartsForSuffix('Ls', 'long_short', 'create');
    }

    function fillResultCreate(d) {
        fillResultTextCreate(d);
        fillResultChartsCreate(d);
    }

    function fillFactorBlockHistory(d) {
        document.getElementById('fmHFactorCodeOut').textContent = d.factor_code || '';
        document.getElementById('fmHExplainOut').textContent = d.factor_explanation || '';
        document.getElementById('fmHRiskOut').textContent = d.risk_reminder || '—';
    }

    function fillResultTextHistory(d) {
        ensureBacktestsOnPayload(d);
        document.getElementById('fmHistoryDetail').style.display = 'flex';
        fillFactorBlockHistory(d);
        fillOneBacktestPane(d, 'Ls', 'long_short', 'history');
        fillOneBacktestPane(d, 'St', 'sim_trade', 'history');
        fillOneBacktestPane(d, 'Acc', 'account_sim', 'history');
        var tabBtn = document.getElementById('fmHTabBtnLs');
        if (tabBtn && typeof window.bootstrap !== 'undefined' && window.bootstrap.Tab) {
            try {
                window.bootstrap.Tab.getOrCreateInstance(tabBtn).show();
            } catch (e1) {
                tabBtn.click();
            }
        } else if (tabBtn) {
            tabBtn.click();
        }
    }

    function fillResultChartsHistory(d) {
        if (typeof window.Chart === 'undefined') {
            throw new Error('Chart.js 未加载。请确认页面已引入 /common/js/vendor/chart.umd.min.js 后刷新。');
        }
        ensureBacktestsOnPayload(d);
        destroyChartsHistory();
        lastHistoryPayload = d;
        ensureChartsForSuffix('Ls', 'long_short', 'history');
    }

    function fillResultHistory(d) {
        fillResultChartsHistory(d);
        fillResultTextHistory(d);
    }

    function clearError() {
        var errEl = document.getElementById('fmError');
        errEl.style.display = 'none';
        errEl.textContent = '';
    }

    function showError(msg) {
        var errEl = document.getElementById('fmError');
        errEl.textContent = msg || '请求失败';
        errEl.style.display = 'block';
    }

    function switchPane(which) {
        var navCreate = document.getElementById('fmNavCreate');
        var navPool = document.getElementById('fmNavPool');
        var navExamples = document.getElementById('fmNavExamples');
        var navHistory = document.getElementById('fmNavHistory');
        var navCompare = document.getElementById('fmNavCompare');
        var paneCreate = document.getElementById('fmPaneCreate');
        var panePool = document.getElementById('fmPanePool');
        var paneExamples = document.getElementById('fmPaneExamples');
        var paneHistory = document.getElementById('fmPaneHistory');
        var paneCompare = document.getElementById('fmPaneCompare');
        function deactivateAllNav() {
            [navCreate, navPool, navExamples, navHistory, navCompare].forEach(function (el) {
                if (el) el.classList.remove('active');
            });
        }
        function deactivateAllPanes() {
            [paneCreate, panePool, paneExamples, paneHistory, paneCompare].forEach(function (el) {
                if (el) el.classList.remove('active');
            });
        }
        deactivateAllNav();
        deactivateAllPanes();
        if (which === 'create') {
            if (navCreate) navCreate.classList.add('active');
            if (paneCreate) paneCreate.classList.add('active');
        } else if (which === 'pool') {
            if (navPool) navPool.classList.add('active');
            if (panePool) panePool.classList.add('active');
            renderPoolConfig();
        } else if (which === 'examples') {
            if (navExamples) navExamples.classList.add('active');
            if (paneExamples) paneExamples.classList.add('active');
            renderExamplesConfigPane();
        } else if (which === 'compare') {
            if (navCompare) navCompare.classList.add('active');
            if (paneCompare) paneCompare.classList.add('active');
            renderComparePane();
        } else {
            if (navHistory) navHistory.classList.add('active');
            if (paneHistory) paneHistory.classList.add('active');
            loadTaskList();
        }
    }

    function _deletableTrue(v) {
        if (v === false || v === 0) return false;
        if (v === true || v === 1) return true;
        return true;
    }

    function poolDeletable(p) {
        if (!p || typeof p !== 'object') return false;
        return _deletableTrue(p.deletable);
    }

    function poolIsPreset(p) {
        if (!p || typeof p !== 'object') return false;
        return p.deletable === false || p.deletable === 0;
    }

    function exampleDeletable(ex) {
        if (!ex || typeof ex !== 'object') return false;
        return _deletableTrue(ex.deletable);
    }

    function exampleIsPreset(ex) {
        if (!ex || typeof ex !== 'object') return false;
        return ex.deletable === false || ex.deletable === 0;
    }

    function fetchPoolsFromServer(forSelectOnly) {
        var q = forSelectOnly ? '?for_select=1' : '';
        return fetch(apiBase() + '/factor-mining/pools' + q, {
            credentials: 'same-origin',
            headers: { Accept: 'application/json' }
        })
            .then(function (r) { return r.json(); })
            .then(function (res) {
                if (res && res.code === 200 && res.data && Array.isArray(res.data.pools)) {
                    poolState.rows = res.data.pools;
                } else {
                    poolState.rows = [];
                }
                return poolState.rows;
            })
            .catch(function () {
                poolState.rows = [];
                return [];
            });
    }

    function allPools() {
        return poolState.rows || [];
    }

    function enabledPools() {
        return allPools().filter(function (p) {
            return p.enabled !== false;
        });
    }

    function showPoolMessage(msg, isErr) {
        var el = document.getElementById('fmPoolMsg');
        if (!el) return;
        el.style.display = 'block';
        el.className = 'small mt-2 ' + (isErr ? 'text-danger' : 'text-success');
        el.textContent = msg;
    }

    function refreshPoolSelect() {
        var sel = document.getElementById('fmPoolSelect');
        if (!sel) return;
        var olds = sel.value;
        var pools = enabledPools();
        sel.innerHTML = '';
        if (!pools.length) {
            var opEmpty = document.createElement('option');
            opEmpty.value = '';
            opEmpty.textContent = '请先在「标的池」页启用至少一个标的池';
            sel.appendChild(opEmpty);
            return;
        }
        pools.forEach(function (p) {
            var op = document.createElement('option');
            op.value = p.id;
            op.textContent = p.name + (p.index_code ? '（' + p.index_code + '）' : '');
            sel.appendChild(op);
        });
        if (olds && pools.some(function (p) { return p.id === olds; })) {
            sel.value = olds;
        }
    }

    function renderPoolConfig() {
        var wrap = document.getElementById('fmPoolList');
        if (!wrap) return;
        wrap.innerHTML = '<p class="fm-empty-hint mb-0">加载中…</p>';
        fetchPoolsFromServer(false).then(function (pools) {
            wrap.innerHTML = '';
            if (!pools.length) {
                wrap.innerHTML = '<p class="fm-empty-hint mb-0">暂无标的池，请在库表 factor_mining_pools 中维护数据</p>';
                return;
            }
            pools.forEach(function (p) {
                var item = document.createElement('div');
                item.className = 'fm-pool-item';
                var checked = p.enabled !== false ? 'checked' : '';
                var isPreset = poolIsPreset(p);
                var delBtn = poolDeletable(p)
                    ? '<button type="button" class="btn btn-sm btn-outline-danger fm-pool-del" data-id="' + escapeHtml(p.id) + '">删除</button>'
                    : '';
                var tag = isPreset ? '内置' : '自定义';
                var tagClass = isPreset ? '' : 'custom';
                var meta = escapeHtml(p.index_code || '-') + ' · ' + escapeHtml(p.desc || '无说明');
                item.innerHTML =
                    '<div class="d-flex justify-content-between align-items-start gap-2">' +
                        '<div class="flex-grow-1 min-w-0">' +
                            '<div class="name">' + escapeHtml(p.name || p.id) + ' <span class="fm-pool-tag ' + tagClass + '">' + tag + '</span></div>' +
                            '<div class="meta mt-1">' + meta + '</div>' +
                            '<button type="button" class="btn btn-sm btn-link p-0 mt-1 fm-pool-const-btn" data-id="' + escapeHtml(p.id) + '">' +
                            '<i class="fas fa-list-ul me-1"></i>查看成分股</button>' +
                        '</div>' +
                        '<div class="ops">' +
                            '<div class="form-check form-switch m-0">' +
                                '<input class="form-check-input fm-pool-toggle" type="checkbox" data-id="' + escapeHtml(p.id) + '" ' + checked + '>' +
                            '</div>' +
                            delBtn +
                        '</div>' +
                    '</div>';
                wrap.appendChild(item);
            });
            bindPoolActions();
            bindPoolConstituentButtons();
        });
    }

    function bindPoolActions() {
        document.querySelectorAll('.fm-pool-toggle').forEach(function (el) {
            el.addEventListener('change', function () {
                var id = el.getAttribute('data-id');
                fetch(apiBase() + '/factor-mining/pools/' + encodeURIComponent(id), {
                    method: 'PATCH',
                    credentials: 'same-origin',
                    headers: { 'Content-Type': 'application/json', Accept: 'application/json' },
                    body: JSON.stringify({ enabled: !!el.checked })
                })
                    .then(function (r) { return r.json().then(function (j) { return { ok: r.ok, body: j }; }); })
                    .then(function (res) {
                        if (!res.ok || !res.body || res.body.code !== 200) {
                            el.checked = !el.checked;
                            alert((res.body && res.body.message) ? res.body.message : '更新失败');
                            return;
                        }
                        fetchPoolsFromServer(false).then(function () {
                            refreshPoolSelect();
                            refreshAllExampleSelects();
                        });
                    })
                    .catch(function () {
                        el.checked = !el.checked;
                        alert('网络错误');
                    });
            });
        });
        document.querySelectorAll('.fm-pool-del').forEach(function (btn) {
            btn.addEventListener('click', function () {
                var id = btn.getAttribute('data-id');
                if (!window.confirm('确定删除该自定义标的池？')) return;
                fetch(apiBase() + '/factor-mining/pools/' + encodeURIComponent(id), {
                    method: 'DELETE',
                    credentials: 'same-origin',
                    headers: { Accept: 'application/json' }
                })
                    .then(function (r) { return r.json().then(function (j) { return { ok: r.ok, body: j }; }); })
                    .then(function (res) {
                        if (res.body && res.body.code === 403) {
                            alert(res.body.message || '该标的池不允许删除');
                            return;
                        }
                        if (!res.ok || !res.body || res.body.code !== 200) {
                            alert((res.body && res.body.message) ? res.body.message : '删除失败');
                            return;
                        }
                        renderPoolConfig();
                        fetchPoolsFromServer(true).then(function () {
                            refreshPoolSelect();
                            refreshAllExampleSelects();
                        });
                    })
                    .catch(function () {
                        alert('网络错误');
                    });
            });
        });
    }

    function fmtNum(v, d) {
        if (v == null || typeof v !== 'number' || isNaN(v)) return '—';
        return v.toFixed(d != null ? d : 2);
    }

    function openPoolConstituentsDrawer(poolId) {
        var ocEl = document.getElementById('fmPoolConstituentsOffcanvas');
        var metaEl = document.getElementById('fmPoolConstituentsMeta');
        var tbody = document.getElementById('fmPoolConstituentsTbody');
        var loadEl = document.getElementById('fmPoolConstituentsLoading');
        if (!ocEl || !tbody) return;
        document.getElementById('fmPoolConstituentsLabel').textContent = '成分股';
        metaEl.textContent = '加载中…';
        tbody.innerHTML = '';
        if (loadEl) loadEl.style.display = 'block';
        var oc = null;
        if (typeof bootstrap !== 'undefined') {
            oc = bootstrap.Offcanvas.getInstance(ocEl) || new bootstrap.Offcanvas(ocEl);
        }
        if (oc) oc.show();
        fetch(apiBase() + '/factor-mining/pools/' + encodeURIComponent(poolId) + '/constituents?limit=800', {
            credentials: 'same-origin',
            headers: { Accept: 'application/json' }
        })
            .then(function (r) { return r.json(); })
            .then(function (res) {
                if (loadEl) loadEl.style.display = 'none';
                if (!res || res.code !== 200 || !res.data) {
                    metaEl.textContent = (res && res.message) ? res.message : '加载失败';
                    return;
                }
                var d = res.data;
                document.getElementById('fmPoolConstituentsLabel').textContent =
                    (d.pool_name || poolId) + ' · 成分股';
                metaEl.textContent =
                    '指数 ' + (d.index_code || '') + ' · 行情日期 ' + (d.trade_date || '') +
                    ' · 本页展示 ' + (d.total_shown || 0) + ' 只（A 股）';
                (d.stocks || []).forEach(function (s) {
                    var tr = document.createElement('tr');
                    var pct = s.pct_chg;
                    var pctStr = pct == null ? '—' : fmtNum(pct, 2);
                    tr.innerHTML =
                        '<td class="text-nowrap"><code class="small">' + escapeHtml(s.ts_code || '') + '</code></td>' +
                        '<td>' + escapeHtml(s.name || '') + '</td>' +
                        '<td class="text-end">' + fmtNum(s.close, 3) + '</td>' +
                        '<td class="text-end">' + pctStr + '</td>';
                    tbody.appendChild(tr);
                });
            })
            .catch(function () {
                if (loadEl) loadEl.style.display = 'none';
                metaEl.textContent = '网络错误';
            });
    }

    function bindPoolConstituentButtons() {
        document.querySelectorAll('.fm-pool-const-btn').forEach(function (btn) {
            btn.addEventListener('click', function () {
                var id = btn.getAttribute('data-id');
                if (id) openPoolConstituentsDrawer(id);
            });
        });
    }

    function bindPoolCreate() {
        var btn = document.getElementById('fmAddPoolBtn');
        if (!btn) return;
        btn.addEventListener('click', function () {
            var nameEl = document.getElementById('fmCustomPoolName');
            var idxEl = document.getElementById('fmCustomPoolIndexCode');
            var descEl = document.getElementById('fmCustomPoolDesc');
            var name = (nameEl.value || '').trim();
            var indexCode = (idxEl.value || '').trim();
            var desc = (descEl.value || '').trim();
            if (!name) {
                showPoolMessage('请输入标的池名称', true);
                return;
            }
            if (!indexCode) {
                showPoolMessage('请输入指数代码（Tushare）', true);
                return;
            }
            btn.disabled = true;
            fetch(apiBase() + '/factor-mining/pools', {
                method: 'POST',
                credentials: 'same-origin',
                headers: { 'Content-Type': 'application/json', Accept: 'application/json' },
                body: JSON.stringify({ name: name, index_code: indexCode, desc: desc || undefined })
            })
                .then(function (r) { return r.json().then(function (j) { return { ok: r.ok, body: j }; }); })
                .then(function (res) {
                    btn.disabled = false;
                    if (!res.ok || !res.body || res.body.code !== 200) {
                        showPoolMessage((res.body && res.body.message) ? res.body.message : '添加失败', true);
                        return;
                    }
                    nameEl.value = '';
                    idxEl.value = '';
                    descEl.value = '';
                    showPoolMessage('已保存至服务端', false);
                    renderPoolConfig();
                    fetchPoolsFromServer(true).then(function () {
                        refreshPoolSelect();
                        refreshAllExampleSelects();
                    });
                })
                .catch(function () {
                    btn.disabled = false;
                    showPoolMessage('网络错误', true);
                });
        });
    }

    function normalizePromptExampleRow(row) {
        if (!row || typeof row !== 'object') return null;
        var delOk = _deletableTrue(row.deletable);
        return {
            id: row.id,
            source: row.source != null ? String(row.source) : 'user',
            pool_id: row.pool_id,
            title: row.title != null ? String(row.title) : '',
            requirement: row.requirement != null ? String(row.requirement) : '',
            created_at: row.created_at != null ? String(row.created_at) : '',
            category_id: row.category_id != null ? String(row.category_id) : '',
            category_label: row.category_label != null ? String(row.category_label) : '',
            deletable: delOk
        };
    }

    /** 从服务端拉取全部样例（唯一数据源）；结果写入 lastFetchedPromptExamples 并 resolve 数组 */
    function fetchPromptExamples() {
        return fetch(apiBase() + '/factor-mining/prompt-examples', {
            credentials: 'same-origin',
            headers: { Accept: 'application/json' }
        })
            .then(function (r) { return r.json(); })
            .then(function (res) {
                var arr = [];
                if (res && res.code === 200 && res.data && Array.isArray(res.data.examples)) {
                    arr = res.data.examples.map(normalizePromptExampleRow).filter(Boolean);
                }
                lastFetchedPromptExamples = arr;
                return arr;
            })
            .catch(function () {
                lastFetchedPromptExamples = [];
                return [];
            });
    }

    function exampleDisplayTitle(ex) {
        var t = (ex.title || '').trim();
        if (t) return t;
        var r = (ex.requirement || '').trim().replace(/\s+/g, ' ');
        if (r.length > 48) return r.slice(0, 48) + '…';
        return r || '（无标题）';
    }

    function refreshExampleFormPoolSelect() {
        var sel = document.getElementById('fmExampleFormPool');
        if (!sel) return;
        var keep = sel.value;
        sel.innerHTML = '';
        var pools = allPools();
        if (!pools.length) {
            var op0 = document.createElement('option');
            op0.value = '';
            op0.textContent = '暂无标的池';
            sel.appendChild(op0);
            return;
        }
        pools.forEach(function (p) {
            var op = document.createElement('option');
            op.value = p.id;
            op.textContent = p.name + (p.index_code ? '（' + p.index_code + '）' : '');
            sel.appendChild(op);
        });
        if (keep && pools.some(function (p) { return p.id === keep; })) {
            sel.value = keep;
        }
    }

    function refreshExampleFilterPoolSelect() {
        var sel = document.getElementById('fmExampleFilterPool');
        if (!sel) return;
        var keep = sel.value;
        sel.innerHTML = '';
        var opAll = document.createElement('option');
        opAll.value = '';
        opAll.textContent = '全部标的池';
        sel.appendChild(opAll);
        allPools().forEach(function (p) {
            var op = document.createElement('option');
            op.value = p.id;
            var off = p.enabled === false;
            op.textContent = p.name + (p.index_code ? '（' + p.index_code + '）' : '') + (off ? '（已停用）' : '');
            sel.appendChild(op);
        });
        if (keep !== undefined && keep !== null && Array.from(sel.options).some(function (o) { return o.value === keep; })) {
            sel.value = keep;
        }
    }

    function refreshAllExampleSelects() {
        refreshExampleFormPoolSelect();
        refreshExampleFilterPoolSelect();
    }

    function closeExampleOffcanvas() {
        var el = document.getElementById('fmExampleOffcanvas');
        if (!el || typeof bootstrap === 'undefined') return;
        var inst = bootstrap.Offcanvas.getInstance(el);
        if (inst) inst.hide();
    }

    function applyExampleToCreate(ex) {
        var poolSel = document.getElementById('fmPoolSelect');
        var pid = (ex.pool_id || '').trim();
        var promptEl = document.getElementById('fmPrompt');
        if (promptEl) promptEl.value = ex.requirement || '';
        if (poolSel && pid) {
            var ok = Array.from(poolSel.options).some(function (o) { return o.value === pid; });
            if (ok) {
                poolSel.value = pid;
            } else {
                alert('该样例对应的标的池未在当前创建任务下拉里可选（可能已在「标的池」页停用）。需求描述已填入，请手动选择标的池或先启用该池。');
            }
        }
        closeExampleOffcanvas();
    }

    function renderExamplePickListBody(optList) {
        var root = document.getElementById('fmExamplePickList');
        var filterEl = document.getElementById('fmExampleFilterPool');
        if (!root || !filterEl) return;
        var base = optList != null ? optList : lastFetchedPromptExamples;
        var filterPool = (filterEl.value || '').trim();
        var list = (base || []).filter(function (ex) {
            return !filterPool || ex.pool_id === filterPool;
        });
        if (!list.length) {
            root.innerHTML = '<p class="fm-empty-hint mb-0">没有符合条件的样例。可到「样例配置」添加自定义样例，或切换筛选标的池。</p>';
            return;
        }
        root.innerHTML = '';
        list.forEach(function (ex) {
            var div = document.createElement('div');
            div.className = 'fm-example-item';
            var badge = exampleIsPreset(ex)
                ? '<span class="badge bg-secondary fm-example-badge">内置</span>'
                : '<span class="badge bg-primary fm-example-badge">自定义</span>';
            var catLine = (ex.category_label || '').trim()
                ? '<div class="small text-muted mb-1">' + escapeHtml(ex.category_label) + '</div>'
                : '';
            div.innerHTML = catLine +
                '<div class="fm-example-item-head">' +
                    '<span class="fm-example-item-title">' + escapeHtml(exampleDisplayTitle(ex)) + '</span>' +
                    '<span class="fm-example-item-pool">' + escapeHtml(poolLabelForId(ex.pool_id)) + '</span>' +
                '</div>' +
                '<div class="fm-example-item-body">' + escapeHtml(ex.requirement || '') + '</div>' +
                '<div class="fm-example-item-actions">' + badge +
                    '<button type="button" class="btn btn-sm btn-primary fm-example-apply-btn">使用此样例</button>' +
                '</div>';
            root.appendChild(div);
            var applyBtn = div.querySelector('.fm-example-apply-btn');
            if (applyBtn) {
                applyBtn.addEventListener('click', function () {
                    applyExampleToCreate(ex);
                });
            }
        });
    }

    function renderExamplePickList() {
        var root = document.getElementById('fmExamplePickList');
        if (!root) return;
        root.innerHTML = '<p class="fm-empty-hint mb-0">加载中…</p>';
        fetchPoolsFromServer(false).then(function () {
            fetchPromptExamples().then(function (ex) {
                refreshExampleFilterPoolSelect();
                renderExamplePickListBody(ex);
            });
        });
    }

    function showExampleFormMessage(msg, isErr) {
        var el = document.getElementById('fmExampleFormMsg');
        if (!el) return;
        el.style.display = 'block';
        el.className = 'small mt-2 ' + (isErr ? 'text-danger' : 'text-success');
        el.textContent = msg;
    }

    function renderExamplesConfigPaneBody(list) {
        var root = document.getElementById('fmExampleListRoot');
        if (!root) return;
        var rows = list || lastFetchedPromptExamples;
        if (!rows.length) {
            root.innerHTML = '<p class="fm-empty-hint mb-0">暂无样例</p>';
            return;
        }
        root.innerHTML = '';
        rows.forEach(function (ex) {
            var div = document.createElement('div');
            div.className = 'fm-example-item';
            var delBtn = exampleDeletable(ex)
                ? '<button type="button" class="btn btn-sm btn-outline-danger fm-example-del-btn">删除</button>'
                : '';
            var badge = exampleIsPreset(ex)
                ? '<span class="badge bg-secondary fm-example-badge">内置</span>'
                : '<span class="badge bg-primary fm-example-badge">自定义</span>';
            var catLine = (ex.category_label || '').trim()
                ? '<div class="small text-muted mb-1">' + escapeHtml(ex.category_label) + '</div>'
                : '';
            div.innerHTML = catLine +
                '<div class="fm-example-item-head">' +
                    '<span class="fm-example-item-title">' + escapeHtml(exampleDisplayTitle(ex)) + '</span>' +
                    '<span class="fm-example-item-pool">' + escapeHtml(poolLabelForId(ex.pool_id)) + '</span>' +
                '</div>' +
                '<div class="fm-example-item-body">' + escapeHtml(ex.requirement || '') + '</div>' +
                '<div class="fm-example-item-actions">' + badge + delBtn +
                    '<button type="button" class="btn btn-sm btn-outline-primary fm-example-fill-create-btn">填入创建任务</button>' +
                '</div>';
            root.appendChild(div);
            var del = div.querySelector('.fm-example-del-btn');
            if (del) {
                del.addEventListener('click', function () {
                    if (!window.confirm('确定从服务器删除该自定义样例？')) return;
                    fetch(apiBase() + '/factor-mining/prompt-examples/' + encodeURIComponent(ex.id), {
                        method: 'DELETE',
                        credentials: 'same-origin',
                        headers: { Accept: 'application/json' }
                    })
                        .then(function (r) { return r.json().then(function (j) { return { ok: r.ok, body: j }; }); })
                        .then(function (res) {
                            if (res.body && res.body.code === 403) {
                                alert(res.body.message || '该样例不允许删除');
                                return;
                            }
                            if (!res.ok || !res.body || res.body.code !== 200) {
                                alert((res.body && res.body.message) ? res.body.message : '删除失败');
                                return;
                            }
                            renderExamplesConfigPane();
                            refreshExampleFilterPoolSelect();
                        })
                        .catch(function () {
                            alert('网络错误，删除失败');
                        });
                });
            }
            var fillBtn = div.querySelector('.fm-example-fill-create-btn');
            if (fillBtn) {
                fillBtn.addEventListener('click', function () {
                    switchPane('create');
                    applyExampleToCreate(ex);
                });
            }
        });
    }

    function renderExamplesConfigPane() {
        var root = document.getElementById('fmExampleListRoot');
        if (!root) return;
        root.innerHTML = '<p class="fm-empty-hint mb-0">加载中…</p>';
        fetchPoolsFromServer(false).then(function () {
            refreshExampleFormPoolSelect();
            fetchPromptExamples().then(function (ex) {
                renderExamplesConfigPaneBody(ex);
            });
        });
    }

    function bindExampleForm() {
        var btn = document.getElementById('fmExampleAddBtn');
        if (!btn) return;
        btn.addEventListener('click', function () {
            var title = (document.getElementById('fmExampleFormTitle').value || '').trim();
            var poolId = (document.getElementById('fmExampleFormPool').value || '').trim();
            var req = (document.getElementById('fmExampleFormReq').value || '').trim();
            if (!poolId) {
                showExampleFormMessage('请选择标的池', true);
                return;
            }
            if (!req) {
                showExampleFormMessage('请填写自然语言因子需求', true);
                return;
            }
            btn.disabled = true;
            var payload = { pool_id: poolId, requirement: req };
            if (title) payload.title = title;
            fetch(apiBase() + '/factor-mining/prompt-examples', {
                method: 'POST',
                credentials: 'same-origin',
                headers: { 'Content-Type': 'application/json', Accept: 'application/json' },
                body: JSON.stringify(payload)
            })
                .then(function (r) { return r.json().then(function (j) { return { ok: r.ok, body: j }; }); })
                .then(function (res) {
                    btn.disabled = false;
                    if (!res.ok || !res.body || res.body.code !== 200) {
                        showExampleFormMessage((res.body && res.body.message) ? res.body.message : '保存失败', true);
                        return;
                    }
                    document.getElementById('fmExampleFormReq').value = '';
                    document.getElementById('fmExampleFormTitle').value = '';
                    showExampleFormMessage('已保存至服务器（factor_mining/data）', false);
                    renderExamplesConfigPane();
                    refreshExampleFilterPoolSelect();
                })
                .catch(function () {
                    btn.disabled = false;
                    showExampleFormMessage('网络错误，保存失败', true);
                });
        });
    }

    function escapeHtml(text) {
        if (text == null) return '';
        var div = document.createElement('div');
        div.textContent = text;
        return div.innerHTML;
    }

    function loadTaskList() {
        var listEl = document.getElementById('fmTaskList');
        listEl.innerHTML = '<p class="fm-empty-hint mb-0">加载中…</p>';
        fetch(apiBase() + '/factor-mining/tasks?limit=50', { headers: { Accept: 'application/json' } })
            .then(function (r) { return r.json(); })
            .then(function (res) {
                if (!res || res.code !== 200) {
                    listEl.innerHTML = '<p class="fm-empty-hint mb-0">加载失败</p>';
                    return;
                }
                var tasks = (res.data && res.data.tasks) || [];
                if (!tasks.length) {
                    listEl.innerHTML = '<p class="fm-empty-hint mb-0">暂无历史任务</p>';
                    return;
                }
                listEl.innerHTML = '';
                tasks.forEach(function (t) {
                    var li = document.createElement('li');
                    li.className = 'fm-task-item';
                    li.setAttribute('data-id', t.id);
                    var badge = t.status === 'ok'
                        ? '<span class="badge fm-badge-ok rounded-pill">成功</span>'
                        : '<span class="badge fm-badge-err rounded-pill">失败</span>';
                    var sm = t.summary || {};
                    var cmpDisabled = t.status !== 'ok' ? ' disabled title="仅成功任务可加入对比"' : '';
                    li.innerHTML =
                        '<div class="d-flex justify-content-between align-items-center gap-2">' +
                        '<div class="d-flex align-items-center gap-2">' + badge +
                        '<span class="fm-task-meta">' + escapeHtml(t.created_at || '') + '</span></div>' +
                        '<div class="fm-task-actions">' +
                        '<button type="button" class="btn btn-sm btn-outline-primary fm-task-compare"' + cmpDisabled +
                        ' data-id="' + escapeHtml(t.id || '') + '">添加对比</button>' +
                        '<button type="button" class="btn btn-sm btn-outline-danger fm-task-delete" data-id="' + escapeHtml(t.id || '') + '">删除</button>' +
                        '</div></div>' +
                        '<div class="fm-task-prompt">' + escapeHtml(t.prompt || '') + '</div>' +
                        '<div class="fm-task-meta mt-1">收益 ' + fmtPct(sm.total_return) +
                        ' · 夏普 ' + fmtNum(sm.sharpe, 3) + '</div>';
                    li.addEventListener('click', function () {
                        document.querySelectorAll('.fm-task-item').forEach(function (x) {
                            x.classList.remove('active');
                        });
                        li.classList.add('active');
                        loadTaskDetail(t.id);
                    });
                    var cmpBtn = li.querySelector('.fm-task-compare');
                    if (cmpBtn && !cmpBtn.disabled) {
                        cmpBtn.addEventListener('click', function (ev) {
                            ev.stopPropagation();
                            tryAddToCompare(t.id, t);
                        });
                    }
                    listEl.appendChild(li);
                });
                bindDeleteButtons();
            })
            .catch(function () {
                listEl.innerHTML = '<p class="fm-empty-hint mb-0">网络错误</p>';
            });
    }

    function bindDeleteButtons() {
        document.querySelectorAll('.fm-task-delete').forEach(function (btn) {
            btn.addEventListener('click', function (ev) {
                ev.stopPropagation();
                var taskId = btn.getAttribute('data-id') || '';
                if (!taskId) return;
                if (!window.confirm('确认删除该历史任务吗？')) return;
                fetch(apiBase() + '/factor-mining/tasks/' + encodeURIComponent(taskId), {
                    method: 'DELETE',
                    headers: { Accept: 'application/json' }
                })
                    .then(function (r) { return r.json().then(function (j) { return { ok: r.ok, body: j }; }); })
                    .then(function (res) {
                        if (!res.ok || !res.body || res.body.code !== 200) {
                            alert((res.body && res.body.message) ? res.body.message : '删除失败');
                            return;
                        }
                        var cmpIds = loadCompareIds();
                        if (cmpIds.indexOf(taskId) >= 0) {
                            removeFromCompare(taskId);
                        }
                        destroyChartsHistory();
                        var hintEl = document.getElementById('fmHistoryDetailHint');
                        var bodyEl = document.getElementById('fmHistoryDetail');
                        bodyEl.style.display = 'none';
                        hintEl.style.display = 'block';
                        hintEl.innerHTML = '<div class="card-body fm-empty-hint mb-0">请选择左侧一条任务</div>';
                        loadTaskList();
                    })
                    .catch(function () {
                        alert('网络错误，删除失败');
                    });
            });
        });
    }

    function loadTaskDetail(taskId) {
        destroyChartsHistory();
        var hintEl = document.getElementById('fmHistoryDetailHint');
        var bodyEl = document.getElementById('fmHistoryDetail');
        hintEl.style.display = 'block';
        bodyEl.style.display = 'none';
        hintEl.innerHTML = '<div class="card-body fm-empty-hint mb-0">加载中…</div>';
        var tReq0 = performance.now();
        var tFetchStart = new Date().toISOString();
        fetch(apiBase() + '/factor-mining/tasks/' + encodeURIComponent(taskId) + '?lite=1', {
            headers: { Accept: 'application/json' }
        })
            .then(function (r) {
                var tTtfb = performance.now() - tReq0;
                var srvProc = r.headers.get('X-Server-Process-Ms');
                var srvGet = r.headers.get('X-Server-Get-Ms');
                var netApprox = (srvProc != null && !isNaN(Number(srvProc)))
                    ? Math.max(0, tTtfb - Number(srvProc))
                    : null;
                debugLog(
                    '[因子挖掘][历史详情][首包lite] 请求开始(ISO)=' + tFetchStart +
                    ' | TTFB≈' + tTtfb.toFixed(0) + 'ms（含网络往返+服务端处理至首字节）' +
                    (srvProc != null ? ' | 服务端X-Server-Process-Ms=' + srvProc + 'ms' : '') +
                    (srvGet != null ? ' | 服务端X-Server-Get-Ms=' + srvGet + 'ms（读任务/磁盘）' : '') +
                    (netApprox != null ? ' | 粗估网络+序列化等≈' + netApprox.toFixed(0) + 'ms（TTFB−服务端Process）' : '')
                );
                return r.json().then(function (body) {
                    var tAfterJson = performance.now() - tReq0;
                    debugLog(
                        '[因子挖掘][历史详情] JSON解析+至可用=' + tAfterJson.toFixed(0) + 'ms' +
                        ' | 解析段≈' + (tAfterJson - tTtfb).toFixed(0) + 'ms'
                    );
                    return body;
                });
            })
            .then(function (res) {
                if (!res || res.code !== 200) {
                    hintEl.innerHTML = '<div class="card-body"><div class="alert alert-danger mb-0">无法加载任务</div></div>';
                    return;
                }
                var task = res.data || {};
                if (task.status !== 'ok' || !task.data) {
                    hintEl.style.display = 'block';
                    bodyEl.style.display = 'none';
                    hintEl.innerHTML = '<div class="card-body"><div class="alert alert-warning mb-0">' +
                        escapeHtml(task.message || '任务失败') + '</div></div>';
                    return;
                }
                hintEl.style.display = 'none';
                bodyEl.style.display = 'flex';
                try {
                    fillResultChartsHistory(task.data);
                } catch (err) {
                    alert('图表渲染失败：' + ((err && err.message) ? err.message : String(err)));
                    return;
                }
                fillResultTextHistory(task.data);
                debugLog(
                    '[因子挖掘][历史详情][首包lite] 图表+文本填充完成，自请求起≈' +
                    (performance.now() - tReq0).toFixed(0) + 'ms（不含成交明细；与 TTFB 的差值主要为 Chart/ DOM）'
                );
                var d0 = task.data || {};
                var needFills = !!(d0.fills_deferred ||
                    (d0.backtests && d0.backtests.account_sim && d0.backtests.account_sim.fills_deferred));
                if (needFills) {
                    var tFills0 = performance.now();
                    fetch(apiBase() + '/factor-mining/tasks/' + encodeURIComponent(task.id || taskId) + '/account-fills', {
                        headers: { Accept: 'application/json' }
                    })
                        .then(function (r) { return r.json(); })
                        .then(function (fillsRes) {
                            if (!fillsRes || fillsRes.code !== 200 || !lastHistoryPayload) {
                                return;
                            }
                            mergeHistoryAccountFillsPayload(lastHistoryPayload, fillsRes.data || {});
                            var merged = mergedForTab(lastHistoryPayload, 'account_sim');
                            if (merged) {
                                fillAccountFills(merged, 'fmHAccountFillsWrapAcc');
                            }
                            debugLog(
                                '[因子挖掘][历史详情][成交明细] 第二段加载完成，自第二段请求起≈' +
                                (performance.now() - tFills0).toFixed(0) + 'ms'
                            );
                        })
                        .catch(function () {
                            var wAcc = document.getElementById('fmHAccountFillsWrapAcc');
                            if (wAcc) {
                                wAcc.style.display = 'block';
                                wAcc.innerHTML = '<div class="fm-account-fills"><p class="small text-danger mb-0">成交明细加载失败，请稍后重试</p></div>';
                            }
                        });
                }
            })
            .catch(function () {
                hintEl.style.display = 'block';
                bodyEl.style.display = 'none';
                hintEl.innerHTML = '<div class="card-body"><div class="alert alert-danger mb-0">网络错误</div></div>';
            });
    }

    document.addEventListener('DOMContentLoaded', function () {
        document.getElementById('fmNavCreate').addEventListener('click', function () {
            switchPane('create');
        });
        document.getElementById('fmNavPool').addEventListener('click', function () {
            switchPane('pool');
        });
        document.getElementById('fmNavHistory').addEventListener('click', function () {
            switchPane('history');
        });
        var navEx = document.getElementById('fmNavExamples');
        if (navEx) {
            navEx.addEventListener('click', function () {
                switchPane('examples');
            });
        }
        var navCmp = document.getElementById('fmNavCompare');
        if (navCmp) {
            navCmp.addEventListener('click', function () {
                switchPane('compare');
            });
        }
        updateCompareBadge();
        bindPoolCreate();
        fetchPoolsFromServer(false).then(function () {
            refreshPoolSelect();
            refreshAllExampleSelects();
        });
        bindExampleForm();
        var ocEl = document.getElementById('fmExampleOffcanvas');
        if (ocEl) {
            ocEl.addEventListener('shown.bs.offcanvas', function () {
                renderExamplePickList();
            });
        }
        var filterPoolEl = document.getElementById('fmExampleFilterPool');
        if (filterPoolEl) {
            filterPoolEl.addEventListener('change', function () {
                renderExamplePickListBody(null);
            });
        }
        setDefaultDates();
        renderStepsPlaceholder();

        var tabBtns = document.querySelectorAll('#fmBacktestTabs [data-bs-toggle="tab"]');
        tabBtns.forEach(function (btn) {
            btn.addEventListener('shown.bs.tab', function (ev) {
                var t = ev.target.getAttribute('data-bs-target') || '';
                if (t === '#fmTabPaneLs') ensureChartsForSuffix('Ls', 'long_short', 'create');
                else if (t === '#fmTabPaneSt') ensureChartsForSuffix('St', 'sim_trade', 'create');
                else if (t === '#fmTabPaneAcc') ensureChartsForSuffix('Acc', 'account_sim', 'create');
            });
        });

        var tabBtnsH = document.querySelectorAll('#fmHBacktestTabs [data-bs-toggle="tab"]');
        tabBtnsH.forEach(function (btn) {
            btn.addEventListener('shown.bs.tab', function (ev) {
                var t = ev.target.getAttribute('data-bs-target') || '';
                if (t === '#fmHTabPaneLs') ensureChartsForSuffix('Ls', 'long_short', 'history');
                else if (t === '#fmHTabPaneSt') ensureChartsForSuffix('St', 'sim_trade', 'history');
                else if (t === '#fmHTabPaneAcc') ensureChartsForSuffix('Acc', 'account_sim', 'history');
            });
        });

        document.getElementById('fmRunBtn').addEventListener('click', function () {
            var prompt = (document.getElementById('fmPrompt').value || '').trim();
            clearError();
            document.getElementById('fmResult').style.display = 'none';
            destroyChartsCreate();

            if (!prompt) {
                showError('请填写因子需求描述');
                return;
            }

            var poolId = (document.getElementById('fmPoolSelect').value || '').trim();
            if (!poolId) {
                showError('请先在「标的池」页启用至少一个标的池');
                return;
            }

            var body = { prompt: prompt, pool_id: poolId };
            var capEl = document.getElementById('fmInitialCapital');
            var cap = capEl ? parseFloat(capEl.value, 10) : NaN;
            if (!isNaN(cap) && cap >= 10000) {
                body.initial_capital = cap;
            }
            var s = document.getElementById('fmStart').value;
            var e = document.getElementById('fmEnd').value;
            if (s) body.start_date = s.replace(/-/g, '');
            if (e) body.end_date = e.replace(/-/g, '');
            var mx = parseInt(document.getElementById('fmMaxStocks').value, 10);
            if (!isNaN(mx)) body.max_stocks = mx;

            initStepsPending();
            appendStepLog(0, 'pool_id=' + poolId + '，三路回测并行，日期 ' + (s || '—') + ' ~ ' + (e || '—') + '，max_stocks=' + (body.max_stocks != null ? body.max_stocks : '默认'));
            setStepStatus(0, 'running', '检查中…');
            appendStepLog(1, '准备 POST /api/factor-mining/run');

            var btn = document.getElementById('fmRunBtn');
            var loadEl = document.getElementById('fmLoading');
            btn.disabled = true;
            loadEl.style.display = 'inline';

            var t0 = setTimeout(function () {
                setStepStatus(0, 'done', '通过');
                setStepStatus(1, 'running', '请求后端…');
            }, 120);

            fetch(apiBase() + '/factor-mining/run', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json', Accept: 'application/json' },
                body: JSON.stringify(body)
            })
                .then(function (r) {
                    return r.text().then(function (text) {
                        var ct = (r.headers.get('content-type') || '').toLowerCase();
                        if (ct.indexOf('application/json') >= 0) {
                            try {
                                return text ? JSON.parse(text) : {};
                            } catch (e) {
                                throw new Error('响应不是合法 JSON：' + (e && e.message ? e.message : String(e)));
                            }
                        }
                        var hint = (r.status === 504 || r.status === 502)
                            ? '网关超时或上游不可用（HTTP ' + r.status + '）。请稍后重试或联系本地维护者调整代理超时。'
                            : '服务器返回了非 JSON（HTTP ' + r.status + '），无法解析任务结果。';
                        throw new Error(hint);
                    });
                })
                .then(function (data) {
                    clearTimeout(t0);
                    btn.disabled = false;
                    loadEl.style.display = 'none';
                    setStepStatus(0, 'done', '通过');
                    if (!data || data.code !== 200) {
                        setStepStatus(1, 'error', (data && data.message) ? data.message : '失败');
                        appendStepLog(1, '响应 code=' + (data && data.code) + ' msg=' + (data && data.message));
                        showError((data && data.message) ? data.message : '请求失败');
                        return;
                    }
                    appendStepLog(1, 'HTTP 200，后端任务成功');
                    appendStepLog(2, '数据与成分在同一请求内由后端完成（此处为阶段说明）');
                    appendStepLog(3, '因子已写入 df[\'factor\']');
                    appendStepLog(4, '截面多空 / 组合模拟 / 模拟账户 三种回测已计算');
                    setStepStatus(1, 'done', '已生成 JSON');
                    setStepStatus(2, 'done', '已拉取');
                    setStepStatus(3, 'done', '已计算');
                    setStepStatus(4, 'done', '已完成');
                    setStepStatus(5, 'running', '渲染图表…');
                    var payload = data.data || {};
                    try {
                        fillResultTextCreate(payload);
                        appendStepLog(5, '因子代码、说明与回测指标已写入下方区域');
                        fillResultChartsCreate(payload);
                        appendStepLog(5, 'Chart.js 已绘制分布柱状图与净值曲线');
                        setStepStatus(5, 'done', '已就绪');
                    } catch (err) {
                        setStepStatus(5, 'error', (err && err.message) ? err.message : '图表失败');
                        appendStepLog(5, (err && err.stack) ? err.stack : String(err));
                        showError('图表渲染失败：' + ((err && err.message) ? err.message : '未知错误'));
                    }
                })
                .catch(function (e) {
                    clearTimeout(t0);
                    btn.disabled = false;
                    loadEl.style.display = 'none';
                    setStepStatus(0, 'done', '通过');
                    setStepStatus(1, 'error', e && e.message ? e.message : '网络错误');
                    appendStepLog(1, 'fetch 异常：' + (e && e.message ? e.message : String(e)));
                    showError(e && e.message ? e.message : '网络错误');
                });
        });
    });
})();
