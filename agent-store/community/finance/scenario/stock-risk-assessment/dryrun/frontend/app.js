/**
 * 股票组合风险评估与计量 - 前端交互逻辑
 * 原生JavaScript, IIFE模式, Fetch API
 */
(function () {
    'use strict';

    // ---------- DOM 缓存 ----------
    var $ = function (sel) { return document.querySelector(sel); };
    var $$ = function (sel) { return document.querySelectorAll(sel); };

    var holdingList = $('#holding-list');
    var addHoldingBtn = $('#add-holding');
    var btnEvaluate = $('#btn-evaluate');
    var btnRefreshQuotes = $('#btn-refresh-quotes');
    var loadingIndicator = $('#loading-indicator');
    var emptyState = $('#empty-state');
    var resultArea = $('#result-area');
    var metricsCards = $('#metrics-cards');
    var scoreArea = $('#score-area');
    var riskArea = $('#risk-area');
    var adviceArea = $('#advice-area');
    var llmAnalysisArea = $('#llm-analysis-area');
    var btnLlmAnalysis = $('#btn-llm-analysis');
    var rollingArea = $('#rolling-area');
    var quotesPanel = $('#quotes-panel');
    var quotesList = $('#quotes-list');
    var currentDateEl = $('#current-date');

    // ---------- 持仓行管理 ----------
    function createHoldingRow(symbol, weight) {
        var row = document.createElement('div');
        row.className = 'holding-row row g-2 mb-2';
        row.innerHTML =
            '<div class="col-4">' +
            '<input type="text" class="form-control form-control-sm holding-symbol" placeholder="股票代码" value="' + (symbol || '') + '">' +
            '<span class="holding-name small text-muted"></span>' +
            '</div>' +
            '<div class="col-2">' +
            '<input type="number" class="form-control form-control-sm holding-cost" placeholder="成本价" value="" step="0.01" style="font-size:0.75rem;">' +
            '<span class="holding-return small"></span>' +
            '</div>' +
            '<div class="col-4">' +
            '<div class="input-group input-group-sm">' +
            '<input type="number" class="form-control form-control-sm holding-weight" value="' + (weight || '') + '" min="0" max="100" step="0.1">' +
            '<span class="input-group-text">%</span>' +
            '</div>' +
            '</div>' +
            '<div class="col-2">' +
            '<button class="btn btn-sm btn-outline-danger remove-holding" title="删除">&times;</button>' +
            '</div>';
        return row;
    }

    function addHolding(symbol, weight) {
        var row = createHoldingRow(symbol, weight);
        holdingList.appendChild(row);
        bindRemoveButtons();
    }

    function bindRemoveButtons() {
        var buttons = holdingList.querySelectorAll('.remove-holding');
        buttons.forEach(function (btn) {
            btn.onclick = function () {
                var rows = holdingList.querySelectorAll('.holding-row');
                if (rows.length > 1) {
                    btn.closest('.holding-row').remove();
                }
            };
        });
    }

    addHoldingBtn.onclick = function () {
        addHolding('', '');
    };

    // 初始绑定
    bindRemoveButtons();

    // 权重合计显示
    var weightTotalEl = $('#weight-total');

    function updateWeightTotal() {
        var inputs = holdingList.querySelectorAll('.holding-weight');
        var total = 0;
        for (var i = 0; i < inputs.length; i++) {
            var v = parseFloat(inputs[i].value);
            if (!isNaN(v) && v > 0) total += v;
        }
        if (weightTotalEl) {
            var diff = (100 - total).toFixed(1);
            if (Math.abs(diff) < 0.05) {
                weightTotalEl.innerHTML = '合计 <strong class="text-success">' + total.toFixed(1) + '%</strong> ✓';
            } else if (diff > 0) {
                weightTotalEl.innerHTML = '合计 <strong class="text-warning">' + total.toFixed(1) + '%</strong> (还差 ' + diff + '%)';
            } else {
                weightTotalEl.innerHTML = '合计 <strong class="text-danger">' + total.toFixed(1) + '%</strong> (超出 ' + Math.abs(diff) + '%)';
            }
        }
    }

    // 绑定权重输入事件
    function bindWeightInput() {
        var inputs = holdingList.querySelectorAll('.holding-weight');
        inputs.forEach(function (input) {
            if (!input._weightBound) {
                input._weightBound = true;
                input.addEventListener('input', updateWeightTotal);
            }
        });
    }
    bindWeightInput();
    updateWeightTotal();

    // ---------- 实时行情 ----------
    // 显示当前日期
    function updateCurrentDate() {
        var now = new Date();
        var yyyy = now.getFullYear();
        var mm = String(now.getMonth() + 1).padStart(2, '0');
        var dd = String(now.getDate()).padStart(2, '0');
        if (currentDateEl) {
            currentDateEl.textContent = yyyy + '-' + mm + '-' + dd;
        }
    }
    updateCurrentDate();

    // 获取输入的股票代码列表
    function getSymbols() {
        var inputs = holdingList.querySelectorAll('.holding-symbol');
        var symbols = [];
        for (var i = 0; i < inputs.length; i++) {
            var val = inputs[i].value.trim();
            if (val && /^\d{6}\.(SH|SZ)$/i.test(val)) {
                symbols.push(val.toUpperCase());
            }
        }
        return symbols;
    }

    // 渲染行情数据
    function renderQuotes(date, quotes) {
        var symbols = getSymbols();
        if (symbols.length === 0) {
            quotesPanel.style.display = 'none';
            return;
        }

        var html = '<div class="quote-header">' +
            '<span class="quote-symbol">代码</span>' +
            '<span class="quote-name">名称</span>' +
            '<span class="quote-price">现价</span>' +
            '<span class="quote-prev">昨收</span>' +
            '<span class="quote-change">涨跌幅</span>' +
            '</div>';
        var hasData = false;

        for (var i = 0; i < symbols.length; i++) {
            var sym = symbols[i];
            var q = quotes[sym] || {};
            var name = q.name || '--';
            var price = q.price != null ? q.price.toFixed(2) : '--';
            var prevClose = q.prev_close != null ? q.prev_close.toFixed(2) : '--';
            var changePct = q.change_pct != null ? q.change_pct.toFixed(2) : '--';
            var changeClass = '';
            if (q.change_pct != null) {
                changeClass = q.change_pct >= 0 ? 'text-danger' : 'text-success';
            }

            if (q.price != null) hasData = true;

            var changeText = changePct;
            if (q.change_pct != null) {
                changeText = (q.change_pct >= 0 ? '+' : '') + changePct + '%';
            }

            html += '<div class="quote-row">' +
                '<span class="quote-symbol">' + sym + '</span>' +
                '<span class="quote-name">' + name + '</span>' +
                '<span class="quote-price"><strong>' + price + '</strong></span>' +
                '<span class="quote-prev">' + prevClose + '</span>' +
                '<span class="quote-change ' + changeClass + '">' + changeText + '</span>' +
                '</div>';
        }

        if (hasData) {
            quotesPanel.style.display = '';
            quotesList.innerHTML = html;
        } else {
            quotesPanel.style.display = 'none';
        }

        // 缓存行情数据
        _cachedQuotes = quotes;
        // 同步更新持仓行中的股票名称
        var rows = holdingList.querySelectorAll('.holding-row');
        for (var r = 0; r < rows.length; r++) {
            var symbolInput = rows[r].querySelector('.holding-symbol');
            var nameLabel = rows[r].querySelector('.holding-name');
            if (!symbolInput || !nameLabel) continue;
            var sym = symbolInput.value.trim().toUpperCase();
            var q = quotes[sym] || {};
            if (q.name && q.name !== '--') {
                nameLabel.textContent = q.name;
            }
        }
        // 行情更新后重新计算成本收益率
        if (Object.keys(_cachedCosts).length > 0) {
            updateCostDisplay(_cachedCosts);
        }
    }

    // 获取实时行情
    function fetchQuotes() {
        var symbols = getSymbols();
        if (symbols.length === 0) {
            quotesPanel.style.display = 'none';
            return;
        }

        btnRefreshQuotes.disabled = true;
        btnRefreshQuotes.textContent = '刷新中...';

        apiCall('/api/stocks/quotes', { symbols: symbols })
            .then(function (resp) {
                if (resp.success) {
                    renderQuotes(resp.date, resp.quotes);
                    if (resp.date) {
                        currentDateEl.textContent = resp.date;
                    }
                }
                btnRefreshQuotes.disabled = false;
                btnRefreshQuotes.textContent = '刷新行情';
            })
            .catch(function () {
                // 网络错误时静默处理，不阻塞页面
                btnRefreshQuotes.disabled = false;
                btnRefreshQuotes.textContent = '刷新行情';
            });
    }

    // 代码输入框失焦：刷新行情+自动获取成本价+名称
    function bindSymbolBlur() {
        var inputs = holdingList.querySelectorAll('.holding-symbol');
        inputs.forEach(function (input) {
            if (!input._blurBound) {
                input._blurBound = true;
                input.addEventListener('blur', function () {
                    var row = input.closest('.holding-row');
                    var sym = input.value.trim().toUpperCase();
                    // 自动获取该股票的名称
                    if (sym && /^\d{6}\.(SH|SZ)$/i.test(sym)) {
                        // 先从缓存取
                        var q = _cachedQuotes[sym] || {};
                        var nameLabel = row ? row.querySelector('.holding-name') : null;
                        if (q.name && nameLabel) {
                            nameLabel.textContent = q.name;
                        }
                        // 全量刷新行情
                        fetchQuotes();
                        // 为新股票获取成本价
                        fetchCostPrices();
                    }
                });
            }
        });
    }

    // 成本价输入：自动计算收益率
    function bindCostInput() {
        var inputs = holdingList.querySelectorAll('.holding-cost');
        inputs.forEach(function (input) {
            if (!input._costBound) {
                input._costBound = true;
                input.addEventListener('input', function () {
                    var row = input.closest('.holding-row');
                    var symInput = row ? row.querySelector('.holding-symbol') : null;
                    var returnLabel = row ? row.querySelector('.holding-return') : null;
                    if (!symInput || !returnLabel) return;
                    var sym = symInput.value.trim().toUpperCase();
                    var costVal = parseFloat(input.value);
                    if (isNaN(costVal) || costVal <= 0) {
                        returnLabel.innerHTML = '';
                        return;
                    }
                    // 从行情获取当前价
                    var q = _cachedQuotes[sym] || {};
                    var curPrice = q.price;
                    // 缓存没有则从DOM取
                    if (curPrice == null) {
                        var quoteRows = quotesList.querySelectorAll('.quote-row');
                        quoteRows.forEach(function (qr) {
                            var s = qr.querySelector('.quote-symbol');
                            if (s && s.textContent.trim() === sym) {
                                var p = qr.querySelector('.quote-price strong');
                                if (p) curPrice = parseFloat(p.textContent);
                            }
                        });
                    }
                    if (curPrice != null && !isNaN(curPrice)) {
                        var rpct = ((curPrice - costVal) / costVal * 100).toFixed(2);
                        var rclass = parseFloat(rpct) >= 0 ? 'text-danger' : 'text-success';
                        returnLabel.innerHTML = '<span class="' + rclass + '">' +
                            (parseFloat(rpct) >= 0 ? '+' : '') + rpct + '%</span>';
                    }
                });
            }
        });
    }

    btnRefreshQuotes.onclick = function () {
        fetchQuotes();
    };

    // ---------- 历史成本价 ----------
    function fetchCostPrices() {
        var symbols = getSymbols();
        if (symbols.length === 0) return;

        apiCall('/api/stocks/cost', { symbols: symbols })
            .then(function (resp) {
                if (resp.success && resp.costs) {
                    _cachedCosts = resp.costs;
                    updateCostDisplay(resp.costs);
                }
            })
            .catch(function () {
                // 静默处理
            });
    }

    function updateCostDisplay(costs) {
        var rows = holdingList.querySelectorAll('.holding-row');
        rows.forEach(function (row) {
            var symInput = row.querySelector('.holding-symbol');
            var costInput = row.querySelector('.holding-cost');
            var returnLabel = row.querySelector('.holding-return');
            if (!symInput || !costInput) return;
            var sym = symInput.value.trim().toUpperCase();
            var c = costs[sym] || {};
            if (c.cost_price) {
                costInput.value = c.cost_price.toFixed(2);
                costInput.title = '成本日期: ' + (c.cost_date || '--');
                // 从实时行情获取当前价计算收益率
                var quoteRow = Array.from(document.querySelectorAll('.quote-row')).filter(function (r) {
                    var s = r.querySelector('.quote-symbol');
                    return s && s.textContent.trim() === sym;
                })[0];
                if (quoteRow) {
                    var priceEl = quoteRow.querySelector('.quote-price strong');
                    if (priceEl && returnLabel) {
                        var curPrice = parseFloat(priceEl.textContent);
                        var costPrice = c.cost_price;
                        if (!isNaN(curPrice) && costPrice > 0) {
                            var rpct = ((curPrice - costPrice) / costPrice * 100).toFixed(2);
                            var rclass = parseFloat(rpct) >= 0 ? 'text-danger' : 'text-success';
                            returnLabel.innerHTML = '<span class="' + rclass + '">' +
                                (parseFloat(rpct) >= 0 ? '+' : '') + rpct + '%</span>';
                        }
                    }
                }
            }
        });
    }

    // 页面加载时自动获取成本价
    fetchCostPrices();

    // ---------- 个股多维分析 ----------
    var _cachedAnalysis = {};

    function fetchStockAnalysis() {
        var symbols = getSymbols();
        if (symbols.length === 0) return;
        apiCall('/api/stocks/analysis', { symbols: symbols }, 15000)
            .then(function (resp) {
                if (resp.success && resp.analysis) {
                    _cachedAnalysis = resp.analysis;
                }
            })
            .catch(function () {});
    }

    fetchStockAnalysis();

    // 新添加行后绑定blur事件、刷新行情
    var _origAddHolding = addHolding;
    addHolding = function (symbol, weight) {
        _origAddHolding(symbol, weight);
        bindSymbolBlur();
        bindCostInput();
        bindWeightInput();
        updateWeightTotal();
        fetchQuotes();
        fetchCostPrices();
    };

    // 全局缓存：成本价数据 + 行情数据（供异步渲染时互访）
    var _cachedCosts = {};
    var _cachedQuotes = {};

    // ---------- 页面初始化：随机抽取A股10只个股 ----------
    function populateHoldings(stocks) {
        holdingList.innerHTML = '';
        for (var i = 0; i < stocks.length; i++) {
            var row = createHoldingRow(stocks[i].symbol, 10);
            holdingList.appendChild(row);
            var nameLabel = row.querySelector('.holding-name');
            if (nameLabel && stocks[i].name) {
                nameLabel.textContent = stocks[i].name;
            }
        }
        // 重新绑定事件并刷新行情 / 成本价 / 个股分析
        bindRemoveButtons();
        bindSymbolBlur();
        bindCostInput();
        bindWeightInput();
        updateWeightTotal();
        fetchQuotes();
        fetchCostPrices();
        fetchStockAnalysis();
    }

    function initHoldings() {
        apiCall('/api/stocks/random', { count: 10 }, 10000)
            .then(function (resp) {
                if (resp.success && resp.stocks && resp.stocks.length > 0) {
                    populateHoldings(resp.stocks);
                }
            })
            .catch(function () {
                // 后端不可用时保持空持仓，用户可手动添加股票
            });
    }

    initHoldings();

    // ---------- 获取持仓数据 ----------
    function getHoldings() {
        var holdings = [];
        var symbols = holdingList.querySelectorAll('.holding-symbol');
        var weights = holdingList.querySelectorAll('.holding-weight');

        for (var i = 0; i < symbols.length; i++) {
            var symbol = symbols[i].value.trim();
            var weight = parseFloat(weights[i].value);
            if (symbol && !isNaN(weight) && weight > 0) {
                holdings.push({
                    symbol: symbol,
                    weight: weight / 100  // 转为小数
                });
            }
        }
        return holdings;
    }

    // ---------- API 请求 ----------
    function apiCall(url, data, timeoutMs) {
        timeoutMs = timeoutMs || 30000;
        var controller = new AbortController();
        var timer = setTimeout(function () { controller.abort(); }, timeoutMs);

        return fetch(url, {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify(data),
            signal: controller.signal
        }).then(function (resp) {
            clearTimeout(timer);
            if (!resp.ok) {
                return resp.json().then(function (err) {
                    throw new Error(err.error || '请求失败: ' + resp.status);
                });
            }
            return resp.json();
        }).catch(function (err) {
            clearTimeout(timer);
            if (err.name === 'AbortError') {
                throw new Error('请求超时，请检查网络后重试');
            }
            throw err;
        });
    }

    // ---------- 评估流程 ----------
    btnEvaluate.onclick = function () {
        var holdings = getHoldings();
        if (holdings.length === 0) {
            alert('请至少输入一只股票及权重');
            return;
        }

        // 检查权重总和
        var totalWeight = holdings.reduce(function (sum, h) { return sum + h.weight; }, 0);
        if (Math.abs(totalWeight - 1.0) > 0.01) {
            alert('持仓权重总和应为 100%，当前为 ' + (totalWeight * 100).toFixed(1) + '%');
        }

        // 显示加载状态 + 进度条
        loadingIndicator.style.display = '';
        emptyState.style.display = 'none';
        resultArea.style.display = 'none';
        var loadText = $('#loading-text');
        var progressBar = $('#loading-progress');
        if (loadText) loadText.textContent = '正在计算中，请稍候...';
        if (progressBar) {
            progressBar.style.width = '0%';
        }
        var progressInterval = setInterval(function () {
            if (progressBar) {
                var w = parseFloat(progressBar.style.width) || 0;
                if (w < 85) {
                    progressBar.style.width = (w + Math.random() * 15) + '%';
                }
            }
        }, 400);

        // 收集行情数据（优先用缓存，其次从DOM取）
        var quotesInfo = {};
        var symbols = [];
        var symbolInputs = holdingList.querySelectorAll('.holding-symbol');
        symbolInputs.forEach(function (inp) {
            var v = inp.value.trim().toUpperCase();
            if (v) symbols.push(v);
        });
        symbols.forEach(function (sym) {
            // 优先从全局缓存取
            var cached = _cachedQuotes[sym] || {};
            var name = cached.name || '';
            var changePct = cached.change_pct;
            // 兜底1: 从持仓行的名称标签读
            if (!name) {
                var rows2 = holdingList.querySelectorAll('.holding-row');
                rows2.forEach(function (r2) {
                    var si = r2.querySelector('.holding-symbol');
                    var nl = r2.querySelector('.holding-name');
                    if (si && nl && si.value.trim().toUpperCase() === sym && nl.textContent.trim()) {
                        name = nl.textContent.trim();
                    }
                });
            }
            // 兜底2: 缓存没有则从行情DOM补充
            if (!name || changePct == null) {
                var rows = quotesList.querySelectorAll('.quote-row');
                rows.forEach(function (row) {
                    var s = row.querySelector('.quote-symbol');
                    if (s && s.textContent.trim() === sym) {
                        var n = row.querySelector('.quote-name');
                        if (n && !name) name = n.textContent.trim();
                        var c = row.querySelector('.quote-change');
                        if (c && changePct == null) {
                            var ct = c.textContent.trim().replace('%', '');
                            changePct = parseFloat(ct);
                        }
                    }
                });
            }
            if (changePct != null && !isNaN(changePct)) {
                quotesInfo[sym] = { change_pct: changePct, name: name };
            } else {
                // 没有涨跌幅也至少传名称
                quotesInfo[sym] = { change_pct: 0, name: name };
            }
        });

        // 收集成本价数据（含K线，供后端计算真实收益率）
        var costData = {};
        var costRows = holdingList.querySelectorAll('.holding-row');
        costRows.forEach(function (row) {
            var symInput = row.querySelector('.holding-symbol');
            var costInput = row.querySelector('.holding-cost');
            if (symInput && costInput && costInput.value) {
                var sym = symInput.value.trim().toUpperCase();
                var costVal = parseFloat(costInput.value);
                // 从缓存中获取完整K线数据
                var cached = _cachedCosts[sym] || {};
                if (!isNaN(costVal) && costVal > 0) {
                    costData[sym] = {
                        cost_price: costVal,
                        cost_date: cached.cost_date || '',
                        klines: cached.klines || []
                    };
                }
            }
        });

        var requestData = {
            holdings: holdings,
            benchmark: $('#benchmark').value,
            window: parseInt($('#window').value),
            use_robust: $('#use-robust').value === 'true',
            use_synthetic: $('#use-synthetic').value === 'true',
            quotes_info: quotesInfo,
            cost_data: costData
        };

        apiCall('/api/portfolio/evaluate', requestData, 60000)
            .then(function (resp) {
                clearInterval(progressInterval);
                if (progressBar) progressBar.style.width = '100%';
                if (loadText) loadText.textContent = '计算完成';
                setTimeout(function () {
                    loadingIndicator.style.display = 'none';
                    resultArea.style.display = '';
                    renderResults(resp);
                }, 300);
            })
            .catch(function (err) {
                clearInterval(progressInterval);
                loadingIndicator.style.display = 'none';
                resultArea.style.display = '';
                metricsCards.innerHTML = '<div class="alert alert-danger">' +
                    '<strong>评估失败</strong>: ' + err.message +
                    '<br><small class="text-muted">请重启Flask服务后重试。如持续失败请刷新页面(Ctrl+F5)。</small>' +
                    '</div>';
            });
    };

    // ---------- 结果渲染 ----------
    var _lastEvalResult = null;

    function renderResults(resp) {
        _lastEvalResult = resp;
        // 数据来源标志
        var warningBanner = '';
        if (resp.data_source === 'synthetic') {
            warningBanner = '<div class="alert alert-warning small py-2 mb-2" role="alert">' +
                '<strong>⚠ 模拟数据</strong> — 无实时行情，使用随机收益率，结果仅供参考。' +
                '</div>';
        } else if (resp.data_source === 'historical') {
            warningBanner = '<div class="alert alert-success small py-2 mb-2" role="alert">' +
                '<strong>✓ 实盘评估</strong> — 基于真实历史成本价 + 实时行情计算。' +
                '</div>';
        } else if (resp.data_source === 'realtime') {
            warningBanner = '<div class="alert alert-info small py-2 mb-2" role="alert">' +
                '<strong>◉ 实时评估</strong> — 基于当前行情数据。' +
                '</div>';
        }

        renderMetricsCards(resp, warningBanner);
        renderScore(resp.score);
        renderRisk(resp.risk_decomposition, resp.risk_interpretation);
        renderAdvice(resp.advice);
        renderRolling(resp.rolling, resp.regime_changes);

        // 权重校验
        if (resp.weight_validation) {
            renderWeightValidation(resp.weight_validation);
        }
    }

    function renderMetricsCards(resp, warningBanner) {
        warningBanner = warningBanner || '';
        var capm = resp.capm;
        var betaInterp = resp.beta_interpretation || {};
        var alphaInterp = resp.alpha_interpretation || {};

        var alphaClass = capm.alpha >= 0 ? 'positive' : 'negative';
        var betaClass = (capm.beta >= 0.8 && capm.beta <= 1.2) ? 'optimal' : 'warning';

        metricsCards.innerHTML = warningBanner +
            '<div class="col-md-3 col-sm-6">' +
            '<div class="metric-card ' + alphaClass + '">' +
            '<div class="metric-value">' + formatPercent(capm.alpha, 2) + '</div>' +
            '<div class="metric-label">年化 Alpha</div>' +
            '<div class="metric-desc">' + (alphaInterp.level || '') + '</div>' +
            '</div></div>' +
            '<div class="col-md-3 col-sm-6">' +
            '<div class="metric-card ' + betaClass + '">' +
            '<div class="metric-value">' + capm.beta.toFixed(4) + '</div>' +
            '<div class="metric-label">Beta 系数</div>' +
            '<div class="metric-desc">' + (betaInterp.level || '') + '</div>' +
            '</div></div>' +
            '<div class="col-md-3 col-sm-6">' +
            '<div class="metric-card">' +
            '<div class="metric-value">' + (capm.r_squared != null ? (capm.r_squared * 100).toFixed(1) + '%' : 'N/A') + '</div>' +
            '<div class="metric-label">R² 拟合优度</div>' +
            '<div class="metric-desc">' + (capm.regression_method || '') + '</div>' +
            '</div></div>' +
            '<div class="col-md-3 col-sm-6">' +
            '<div class="metric-card">' +
            '<div class="metric-value">' + capm.n_observations + '</div>' +
            '<div class="metric-label">有效观测数</div>' +
            '<div class="metric-desc">' + (capm.dw_statistic != null ? 'DW=' + capm.dw_statistic.toFixed(2) : '') + '</div>' +
            '</div></div>';
    }

    function renderScore(score) {
        var colorClass = 'score-excellent';
        if (score.total_score < 60) colorClass = 'score-poor';
        else if (score.total_score < 80) colorClass = 'score-qualified';

        scoreArea.innerHTML =
            '<div class="row align-items-center mb-3">' +
            '<div class="col-auto">' +
            '<div class="score-circle ' + colorClass + '">' + score.total_score + '</div>' +
            '</div>' +
            '<div class="col">' +
            '<div class="score-rating ' + colorClass + '">' + score.rating + '</div>' +
            '<div class="text-muted small">' + (score.rating_description || '') + '</div>' +
            '</div>' +
            '</div>' +
            '<div class="row g-2 score-details">' +
            '<div class="col-4"><div class="score-item"><span class="score-label">Alpha 得分</span><span class="score-val">' + score.alpha_score + '/50</span></div></div>' +
            '<div class="col-4"><div class="score-item"><span class="score-label">Beta 得分</span><span class="score-val">' + score.beta_score + '/30</span></div></div>' +
            '<div class="col-4"><div class="score-item"><span class="score-label">风险稳定</span><span class="score-val">' + score.risk_stability_score + '/20</span></div></div>' +
            '</div>';
    }

    function renderRisk(risk, interp) {
        var sysPct = (risk.systematic_ratio * 100).toFixed(1);
        var idioPct = (risk.idiosyncratic_ratio * 100).toFixed(1);

        riskArea.innerHTML =
            '<div class="row mb-2">' +
            '<div class="col-md-6">' +
            '<div class="risk-bar-container">' +
            '<div class="small text-muted mb-1">系统性风险 ' + sysPct + '%</div>' +
            '<div class="risk-bar"><div class="risk-bar-fill sys" style="width:' + sysPct + '%"></div></div>' +
            '</div></div>' +
            '<div class="col-md-6">' +
            '<div class="risk-bar-container">' +
            '<div class="small text-muted mb-1">非系统性风险 ' + idioPct + '%</div>' +
            '<div class="risk-bar"><div class="risk-bar-fill idio" style="width:' + idioPct + '%"></div></div>' +
            '</div></div>' +
            '</div>' +
            '<div class="risk-stats small">' +
            '<span>总风险 (年化波动): <strong>' + formatPercent(risk.total_volatility, 2) + '</strong></span>' +
            '<span class="ms-3">市场波动: <strong>' + formatPercent(risk.market_volatility, 2) + '</strong></span>' +
            '<span class="ms-3">特质波动 (年化): <strong>' + formatPercent(risk.idiosyncratic_volatility, 2) + '</strong></span>' +
            '</div>' +
            '<div class="mt-2 small text-muted">' + (interp.summary || '') + '</div>';
    }

    function renderAdvice(advice) {
        var html = '<div class="diagnosis-box mb-3">' +
            '<strong>核心诊断：</strong>' + (advice.diagnosis || '') +
            '</div>';

        // ---------- 个股操作建议 ----------
        var recs = advice.stock_recommendations || [];
        if (recs.length > 0) {
            html += '<h6 class="strategy-title mb-2">个股操作建议</h6>';
            html += '<div class="stock-recs-table">';
            for (var i = 0; i < recs.length; i++) {
                var r = recs[i];
                var actionClass = 'rec-hold';
                if (r.action.indexOf('减仓') >= 0 || r.action.indexOf('替换') >= 0) actionClass = 'rec-sell';
                else if (r.action.indexOf('关注') >= 0 || r.action.indexOf('控制') >= 0) actionClass = 'rec-warn';
                var nameLine = r.name ? '<br><small class="text-muted">' + r.name + '</small>' : '';
                // 个股多维分析数据
                var analysis = _cachedAnalysis[r.symbol] || {};
                var fa = analysis.fundamental || {};
                var ta = analysis.technical || {};
                var ca = analysis.capital || {};
                var pa = analysis.policy || {};
                var hasAnalysis = fa.pe != null || ca.main_net_inflow || ta.price;

                var analysisHtml = '';
                if (hasAnalysis) {
                    analysisHtml = '<details class="rec-analysis mt-1"><summary class="small text-muted" style="cursor:pointer">个股详情</summary>' +
                        '<div class="analysis-grid small">';
                    if (fa.pe != null) {
                        analysisHtml += '<div><span class="text-muted">基本面</span> PE:' + fa.pe +
                            ' <span class="' + (fa.pe_level === '低估' || fa.pe_level === '合理' ? 'text-success' : 'text-warning') + '">' + (fa.pe_level || '') + '</span>';
                        if (fa.pb != null) analysisHtml += ' PB:' + fa.pb + ' ' + (fa.pb_level || '');
                        if (fa.market_cap) analysisHtml += ' 市值:' + fa.market_cap;
                        if (fa.pe_note) analysisHtml += '<br><span class="text-muted">' + fa.pe_note + '</span>';
                        if (fa.pb_note) analysisHtml += '<br><span class="text-muted">' + fa.pb_note + '</span>';
                        analysisHtml += '</div>';
                    }
                    if (ca.main_net_inflow) {
                        analysisHtml += '<div><span class="text-muted">资金面</span> 主力净流入:' + ca.main_net_inflow;
                        if (ca.main_inflow_ratio) analysisHtml += ' 占比:' + ca.main_inflow_ratio;
                        analysisHtml += '</div>';
                    }
                    if (ta.price) {
                        analysisHtml += '<div><span class="text-muted">行情面</span> 现价:' + ta.price + ' 日内位置:' + (ta.day_position || '--') + '%';
                        if (ta.day_note) analysisHtml += ' <span class="text-warning">' + ta.day_note + '</span>';
                        analysisHtml += '</div>';
                    }
                    if (pa.sector) {
                        analysisHtml += '<div><span class="text-muted">政策/行业</span> ' + pa.sector;
                        if (pa.sector_note) analysisHtml += '<br><span class="text-muted small">' + pa.sector_note + '</span>';
                        analysisHtml += '</div>';
                    }
                    analysisHtml += '</div></details>';
                }

                html += '<div class="stock-rec-row ' + actionClass + '">' +
                    '<div class="rec-top">' +
                    '<span class="rec-symbol">' + r.symbol + nameLine + '</span>' +
                    '<span class="rec-weight">权重 ' + formatPercent(r.weight, 1) + '</span>' +
                    '<span class="rec-action ' + actionClass + '">' + r.action + '</span>' +
                    '</div>' +
                    '<div class="rec-reason small text-muted">' + r.reason + '</div>' +
                    '<div class="rec-suggestion small">→ ' + r.suggestion + '</div>' +
                    analysisHtml +
                    '</div>';
            }
            html += '</div>';
        }

        // ---------- 个股诊断详情（可折叠） ----------
        var diags = advice.stock_analysis || [];
        if (diags.length > 0) {
            html += '<details class="mt-2 mb-2"><summary class="small text-muted" style="cursor:pointer">个股诊断详情</summary>';
            html += '<div class="stock-diag-table small mt-1">';
            html += '<div class="diag-header">' +
                '<span>代码</span><span>Alpha</span><span>Beta</span><span>特质波动</span><span>风险贡献</span><span>评级</span>' +
                '</div>';
            for (var j = 0; j < diags.length; j++) {
                var d = diags[j];
                var flagIcon = d.flag === 'warn' ? '⚠' : '✓';
                var flagColor = d.flag === 'warn' ? 'text-warning' : 'text-success';
                var diagLabel = d.symbol;
                if (d.name) diagLabel = d.symbol + '\n' + d.name;
                html += '<div class="diag-row">' +
                    '<span title="' + (d.name || '') + '">' + d.symbol + (d.name ? '<br><small class="text-muted">' + d.name + '</small>' : '') + '</span>' +
                    '<span>' + formatPercent(d.alpha, 2) + '</span>' +
                    '<span>' + (d.beta != null ? d.beta.toFixed(2) : '--') + '</span>' +
                    '<span>' + formatPercent(d.idio_vol, 1) + '</span>' +
                    '<span>' + (d.risk_contribution_pct != null ? d.risk_contribution_pct.toFixed(1) + '%' : '--') + '</span>' +
                    '<span class="' + flagColor + '">' + flagIcon + ' ' + (d.alpha_level || '--') + '</span>' +
                    '</div>';
                if (d.issues && d.issues.length > 0) {
                    for (var k = 0; k < d.issues.length; k++) {
                        html += '<div class="diag-issue">  ⤷ ' + d.issues[k] + '</div>';
                    }
                }
            }
            html += '</div></details>';
        }

        // ---------- 组合策略 ----------
        var strategies = advice.strategies || {};
        var stratNames = { conservative: '保守策略', moderate: '稳健策略', aggressive: '进取策略' };
        var hasStrats = false;
        for (var key in stratNames) {
            if ((strategies[key] || []).length > 0) { hasStrats = true; break; }
        }
        if (hasStrats) {
            html += '<h6 class="strategy-title mb-2 mt-2">组合策略建议</h6>';
            for (var key2 in stratNames) {
                var items = strategies[key2] || [];
                if (items.length > 0) {
                    html += '<div class="strategy-section mb-1"><strong class="small">' + stratNames[key2] + '</strong>' +
                        '<ul class="strategy-list small mb-1">';
                    for (var m = 0; m < items.length; m++) {
                        html += '<li>' + items[m] + '</li>';
                    }
                    html += '</ul></div>';
                }
            }
        }

        if (advice.warnings && advice.warnings.length > 0) {
            html += '<div class="alert alert-warning small mb-0 mt-2">';
            for (var n = 0; n < advice.warnings.length; n++) {
                html += '⚠ ' + advice.warnings[n] + '<br>';
            }
            html += '</div>';
        }

        adviceArea.innerHTML = html;
    }

    function renderRolling(rolling, changes) {
        var summary = rolling.summary || {};
        var html = '<div class="row g-2 small">' +
            '<div class="col-4"><span class="text-muted">Beta均值:</span> <strong>' + (summary.beta_mean != null ? summary.beta_mean.toFixed(4) : 'N/A') + '</strong></div>' +
            '<div class="col-4"><span class="text-muted">Beta最新:</span> <strong>' + (summary.beta_latest != null ? summary.beta_latest.toFixed(4) : 'N/A') + '</strong></div>' +
            '<div class="col-4"><span class="text-muted">Beta趋势:</span> <strong>' + (summary.beta_trend || 'N/A') + '</strong></div>' +
            '<div class="col-4"><span class="text-muted">Beta稳定性:</span> <strong>' + (summary.beta_stability || 'N/A') + '</strong></div>' +
            '<div class="col-4"><span class="text-muted">Alpha均值:</span> <strong>' + (summary.alpha_mean != null ? formatPercent(summary.alpha_mean, 2) : 'N/A') + '</strong></div>' +
            '<div class="col-4"><span class="text-muted">R²均值:</span> <strong>' + (summary.r_squared_mean != null ? (summary.r_squared_mean * 100).toFixed(1) + '%' : 'N/A') + '</strong></div>' +
            '</div>';

        if (changes && changes.length > 0) {
            html += '<div class="mt-2 small"><strong>风格切换事件:</strong></div>';
            for (var i = 0; i < changes.length; i++) {
                var c = changes[i];
                html += '<div class="small text-muted">' + c.date + ': Beta从 ' +
                    c.beta_before + ' → ' + c.beta_after + ' (' + c.interpretation + ')</div>';
            }
        }

        rollingArea.innerHTML = html;
    }

    function renderWeightValidation(validation) {
        var card = $('#weight-validation-card');
        var content = $('#weight-validation-content');

        if (validation.warnings && validation.warnings.length > 0) {
            card.style.display = '';
            var html = '<div class="small"><strong>HHI集中度:</strong> ' + validation.concentration_hhi +
                ' | <strong>标的数:</strong> ' + validation.n_stocks +
                ' | <strong>最大单权重:</strong> ' + (validation.max_single_weight * 100).toFixed(1) + '%</div>';
            for (var i = 0; i < validation.warnings.length; i++) {
                html += '<div class="small text-warning">⚠ ' + validation.warnings[i] + '</div>';
            }
            content.innerHTML = html;
        } else {
            card.style.display = 'none';
        }
    }

    // ---------- 大模型智能分析 ----------
    function markdownToHtml(md) {
        // 极简 Markdown 渲染：标题 / 列表 / 粗体 / 换行
        if (!md) return '';
        var esc = md.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;');
        var lines = esc.split('\n');
        var html = '';
        var inList = false;
        for (var i = 0; i < lines.length; i++) {
            var line = lines[i].trim();
            if (!line) {
                if (inList) { html += '</ul>'; inList = false; }
                html += '<br>';
                continue;
            }
            var h = line.match(/^##\s+(.*)$/);
            if (h) {
                if (inList) { html += '</ul>'; inList = false; }
                html += '<h6 class="mb-2 mt-3">' + h[1] + '</h6>';
                continue;
            }
            var li = line.match(/^[-*]\s+(.*)$/);
            if (li) {
                if (!inList) { html += '<ul class="small mb-1">'; inList = true; }
                html += '<li>' + li[1] + '</li>';
                continue;
            }
            if (inList) { html += '</ul>'; inList = false; }
            html += '<div>' + line + '</div>';
        }
        if (inList) html += '</ul>';
        html = html.replace(/\*\*(.+?)\*\*/g, '<strong>$1</strong>');
        return '<div class="small">' + html + '</div>';
    }

    function renderLlmAnalysis(data) {
        var badge = data.source === 'llm'
            ? '<span class="badge bg-success">🤖 大模型</span>'
            : '<span class="badge bg-secondary">⚠️ 内置规则</span>';
        var modelLine = data.model
            ? ' <span class="small text-muted">模型: ' + data.model + '</span>'
            : '';
        llmAnalysisArea.innerHTML =
            '<div class="mb-2">' + badge + modelLine + '</div>' +
            markdownToHtml(data.analysis);
    }

    function loadLlmAnalysis() {
        if (!_lastEvalResult) {
            llmAnalysisArea.innerHTML =
                '<div class="alert alert-warning small">请先点击「开始评估」完成组合评估。</div>';
            return;
        }
        btnLlmAnalysis.disabled = true;
        btnLlmAnalysis.textContent = '分析中...';
        llmAnalysisArea.innerHTML =
            '<p class="text-muted text-center py-3">正在调用大模型分析，请稍候...</p>';

        apiCall('/api/report/llm-analysis', { eval_result: _lastEvalResult }, 180000)
            .then(function (resp) {
                if (resp.success) {
                    renderLlmAnalysis(resp);
                } else {
                    llmAnalysisArea.innerHTML =
                        '<div class="alert alert-danger small">分析失败: ' + (resp.error || '未知错误') + '</div>';
                }
                btnLlmAnalysis.disabled = false;
                btnLlmAnalysis.textContent = '生成智能分析';
            })
            .catch(function (err) {
                llmAnalysisArea.innerHTML =
                    '<div class="alert alert-danger small">分析失败: ' + err.message + '</div>';
                btnLlmAnalysis.disabled = false;
                btnLlmAnalysis.textContent = '生成智能分析';
            });
    }

    if (btnLlmAnalysis) {
        btnLlmAnalysis.onclick = loadLlmAnalysis;
    }

    // ---------- 工具函数 ----------
    function formatPercent(value, decimals) {
        if (value == null || isNaN(value)) return 'N/A';
        return (value * 100).toFixed(decimals || 2) + '%';
    }

})();
