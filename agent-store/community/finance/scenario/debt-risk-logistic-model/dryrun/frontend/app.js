/**
 * Debt Risk Logistic Model — 前端交互脚本
 * ==========================================================
 * 债务工具违约风险评估模型 Web 演示的完整前端逻辑。
 *
 * 数据流（用户操作驱动的三步流程）:
 *   1. doSimulate()  → POST /api/simulate
 *       生成模拟债务数据 → 展示数据预览表格（前10行）及统计摘要
 *   2. doTrain()     → POST /api/train
 *       执行7步建模流水线（特征工程+Logistic回归+校准+评估+评分+图表）
 *       → 调用 renderResults() 填充5个Tab页
 *       → 自动触发 loadTextReport() 和 loadTrace()
 *   3. renderResults() → 填充5个Tab:
 *       Tab1 "分析报告" — Markdown 转 HTML 的结构化风控报告
 *       Tab2 "模型摘要" — 评估指标卡片 + 混淆矩阵 + 风险等级分布
 *       Tab3 "图表"    — 8张PNG风控图表的画廊展示
 *       Tab4 "特征分析" — 特征重要性进度条 + 系数表 + IV排序表
 *       Tab5 "高风险债务" — 违约概率Top10的高风险债务工具列表
 *   4. loadShap()    → POST /api/shap（按需触发）
 *       SHAP 全局特征重要性 + 单债项 Waterfall 解释 + 可视化图表
 *
 * 容错设计:
 *   - 所有 API 响应先经 NaN→null 正则替换再 JSON.parse
 *   - safe()/num() 对所有渲染变量做空值兜底
 *   - ES5 兼容语法（无 class/const 解构），确保老版本浏览器兼容
 */
'use strict';

// ========================================================================
// DOM 工具函数
// ========================================================================
// $/$$：封装 document.querySelector/All，简化 DOM 选择
// safe(v, fallback)：null/undefined 兜底值，避免页面显示 "null" 或 "undefined"
// num(v, decimals)：数值格式化，null 显示 "-"，否则保留指定小数位
// setStatus(el, type, text)：设置状态徽章的样式和文本
// setStep(n)：点亮步骤进度指示器（1=数据模拟完成，2=训练完成）
// ========================================================================

const $ = (sel) => document.querySelector(sel);
const $$ = (sel) => document.querySelectorAll(sel);

/** 空值兜底：v 为 null/undefined 时返回 fallback 默认值 */
function safe(v, fallback) { return (v != null) ? v : fallback; }

/** 数值格式化：null 显示 "-"，非 null 保留指定小数位 */
function num(v, decimals) {
  if (v == null) return '-';
  return Number(v).toFixed(decimals);
}

/** 设置状态徽章样式（ok/error/loading）及文本 */
function setStatus(el, type, text) {
  el.className = 'status-badge status-' + type;
  el.textContent = text;
}

/** 点亮步骤进度指示器：≤n 的步骤显示 active，<n 的显示 done */
function setStep(n) {
  $$('.step').forEach(function(el) {
    var s = parseInt(el.dataset.step);
    el.classList.toggle('active', s <= n);
    el.classList.toggle('done', s < n);
  });
}

// ========================================================================
// API 通信层
// ========================================================================
// apiPost(url, body)：统一的 POST 请求封装
//   1) fetch 发送 JSON 请求
//   2) 响应文本中执行 NaN/Infinity/-Infinity → null 正则替换
//      （双保险：后端已用 json.dumps(allow_nan=False) 处理，
//       前端再做一次容错确保不会因残留非法值导致 JSON.parse 报错）
//   3) JSON.parse 解析响应，遇非法 JSON 打印前300字符便于调试
// ========================================================================

async function apiPost(url, body) {
  var resp = await fetch(url, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(body),
  });
  if (!resp.ok) throw new Error('HTTP ' + resp.status);
  var text = await resp.text();
  // 容错：如果后端返回了非法 JSON（含 NaN/Infinity），前端自动修复
  text = text.replace(/\bNaN\b/g, 'null');
  text = text.replace(/\bInfinity\b/g, 'null');
  text = text.replace(/\b-Infinity\b/g, 'null');
  try {
    return JSON.parse(text);
  } catch (e) {
    console.error(
      'JSON parse failed even after NaN cleanup. Raw text (first 300 chars):',
      text.substring(0, 300)
    );
    throw new Error('JSON parse error: ' + e.message);
  }
}

// ========================================================================
// Step 1: 数据模拟生成
// ────────────────────────────────────────────────────────────────────────
// 触发 POST /api/simulate，根据用户输入的样本量/违约率/随机种子生成
// 模拟债务数据集。成功后：
//   a) 更新状态徽章为 "OK: N samples"
//   b) 点亮步骤进度条 Step 1
//   c) 启用"训练模型"按钮
//   d) 渲染数据预览表格（前10行，包含is_default列的状态徽章）
//   e) 显示统计摘要：总量/违约数/违约率/特征数
// ========================================================================

async function doSimulate() {
  var btn = $('#btn-simulate');
  var status = $('#status-sim');
  btn.disabled = true;
  setStatus(status, 'loading', 'Generating...');

  try {
    var resp = await apiPost('/api/simulate', {
      n_samples: parseInt($('#inp-n-samples').value) || 5000,
      default_ratio: parseFloat($('#inp-default-ratio').value) || 0.15,
      seed: parseInt($('#inp-seed').value) || 42,
    });

    if (!resp.success) {
      setStatus(status, 'error', resp.error);
      return;
    }

    setStatus(status, 'ok', 'OK: ' + resp.summary.total_samples + ' samples');
    setStep(1);
    $('#btn-train').disabled = false;

    // Preview table — use response feature_names for columns
    var preview = resp.data_preview.slice(0, 10);
    var featCols = resp.feature_names || [];
    var cols = ['debt_id'].concat(featCols).concat(['is_default']);
    var html = '<thead><tr>' + cols.map(function(c) { return '<th>' + c + '</th>'; }).join('') + '</tr></thead><tbody>';
    preview.forEach(function(row) {
      html += '<tr>' + cols.map(function(c) {
        var v = row[c];
        if (c === 'is_default') return '<td><span class="badge bg-' + (v === 1 ? 'danger' : 'success') + '">' + (v === 1 ? 'Default' : 'Normal') + '</span></td>';
        if (c === 'debt_id') return '<td>' + v + '</td>';
        if (v == null) return '<td class="text-muted">--</td>';
        if (typeof v === 'number') return '<td>' + v.toFixed(4) + '</td>';
        return '<td>' + v + '</td>';
      }).join('') + '</tr>';
    });
    html += '</tbody>';
    $('#tbl-preview').innerHTML = html;
    $('#sim-preview').style.display = '';
    $('#sim-summary-text').textContent =
      'Total: ' + resp.summary.total_samples + ' | Default: ' + resp.summary.risk_count + ' (' + (resp.summary.risk_ratio * 100).toFixed(1) + '%) | Features: ' + resp.summary.n_features;

  } catch (e) {
    setStatus(status, 'error', 'Network error: ' + e.message);
    console.error(e);
  } finally {
    btn.disabled = false;
  }
}

// ========================================================================
// Step 2: 模型训练
// ────────────────────────────────────────────────────────────────────────
// 触发 POST /api/train，执行完整7步建模流水线。
// 训练期间显示模拟进度条（每600ms随机递增，最高90%），
// 请求完成后跳到100%并渐隐。
// 成功时调用 renderResults() 渲染5个Tab页，
// 并自动触发 loadTextReport()（分析报告）和 loadTrace()（计算追溯）。
// ========================================================================

async function doTrain() {
  var btn = $('#btn-train');
  var status = $('#status-train');
  var progress = $('#train-progress-container');
  var bar = $('#train-progress');

  btn.disabled = true;
  setStatus(status, 'loading', 'Training...');
  progress.style.display = '';
  bar.style.width = '0%';

  var p = 0;
  var timer = setInterval(function() {
    p = Math.min(p + Math.random() * 30, 90);
    bar.style.width = p + '%';
  }, 600);

  try {
    var resp = await apiPost('/api/train', {
      c_value: parseFloat($('#inp-c-value').value) || 1.0,
      max_bins: parseInt($('#inp-max-bins').value) || 10,
      iv_threshold: parseFloat($('#inp-iv-threshold').value) || 0.02,
      vif_threshold: parseFloat($('#inp-vif-threshold').value) || 10.0,
      cache: false,
    });

    clearInterval(timer);
    bar.style.width = '100%';

    if (!resp.success) {
      setStatus(status, 'error', resp.error);
      progress.style.display = 'none';
      return;
    }

    setStatus(status, 'ok', 'OK - Training complete');
    setStep(2);
    setTimeout(function() { progress.style.display = 'none'; }, 500);

    renderResults(resp);
    loadTextReport();
    loadTrace();

  } catch (e) {
    clearInterval(timer);
    progress.style.display = 'none';
    setStatus(status, 'error', 'Training failed: ' + e.message);
    console.error(e);
  } finally {
    btn.disabled = false;
  }
}

// ========================================================================
// Step 3: 渲染训练结果（5个Tab页）
// ────────────────────────────────────────────────────────────────────────
// Tab1 "分析报告" — 初始显示加载动画，随后由 loadTextReport() 填充
// Tab2 "模型摘要" — 指标卡片(AUC/KS/Gini/F1/PSI/评分范围) + 模型信息表 +
//                   混淆矩阵 + 风险等级分布进度条
// Tab3 "图表"     — 8张PNG风控图表的响应式画廊（ROC/KS/违约分布/饼图/评分分布/
//                   混淆矩阵/WOE分箱/系数图），懒加载
// Tab4 "特征分析" — 三部分：特征重要性进度条、Logistic系数表(含Odds Ratio)、
//                   IV值排名表
// Tab5 "高风险债务" — 违约概率Top10列表，高/极高风险行红色背景，
//                     风险等级用Bootstrap徽章标识
// Tab6 "SHAP"    — 初始显示"Compute SHAP Analysis"按钮，点击后按需加载
// ========================================================================

function renderResults(r) {
  var ev = r.evaluation || {};
  var sc = r.scoring || {};
  var tm = r.train_metrics || {};
  var cal = r.calibration || {};
  var fe = r.feature_engineering || {};
  var defaultLevels = r.default_levels || {};
  var imp = r.feature_importance || {};
  var coef = r.coefficients || {};
  var topRisk = r.top_risk_debts || [];

  $('#section-results').style.display = '';

  // --- Metric cards ---
  var cards = [
    { label: 'AUC', value: num(ev.auc, 4), color: '#2196F3' },
    { label: 'KS', value: num(ev.ks, 4), color: '#FF9800' },
    { label: 'Gini', value: num(ev.gini, 4), color: '#9C27B0' },
    { label: 'F1', value: num(ev.f1, 4), color: '#4CAF50' },
    { label: 'PSI', value: num(ev.psi, 4), color: '#795548' },
    { label: 'Score Range', value: (sc.score_range || [0, 0]).map(function(x) { return Math.round(x); }).join(' - '), color: '#607D8B' },
  ];
  $('#metrics-cards').innerHTML = cards.map(function(c) {
    return '<div class="col-md-2"><div class="metric-card">' +
      '<div class="metric-value" style="color:' + c.color + '">' + c.value + '</div>' +
      '<div class="metric-label">' + c.label + '</div></div></div>';
  }).join('');

  // --- Tab: Summary ---
  $('#summary-content').innerHTML =
    '<div class="row">' +
    '<div class="col-md-6">' +
      '<h6>Evaluation Metrics</h6>' +
      '<table class="table table-sm">' +
        '<tr><td>AUC</td><td><b>' + num(ev.auc, 4) + '</b> <small>' + interpretAuc(ev.auc) + '</small></td></tr>' +
        '<tr><td>KS</td><td><b>' + num(ev.ks, 4) + '</b> <small>(threshold=' + num(ev.ks_threshold, 2) + ')</small></td></tr>' +
        '<tr><td>Gini</td><td><b>' + num(ev.gini, 4) + '</b></td></tr>' +
        '<tr><td>Precision</td><td>' + num(ev.precision, 4) + '</td></tr>' +
        '<tr><td>Recall</td><td>' + num(ev.recall, 4) + '</td></tr>' +
        '<tr><td>F1</td><td><b>' + num(ev.f1, 4) + '</b></td></tr>' +
        '<tr><td>Accuracy</td><td>' + num(ev.accuracy, 4) + '</td></tr>' +
        '<tr><td>PSI</td><td>' + num(ev.psi, 4) + ' <small>' + safe(ev.psi_interpretation, '') + '</small></td></tr>' +
      '</table>' +
    '</div>' +
    '<div class="col-md-6">' +
      '<h6>Model &amp; Calibration</h6>' +
      '<table class="table table-sm">' +
        '<tr><td>C Value</td><td>' + safe(tm.c_value, '-') + '</td></tr>' +
        '<tr><td>Train Accuracy</td><td>' + num(tm.train_accuracy, 4) + '</td></tr>' +
        '<tr><td>Intercept</td><td>' + num(r.intercept, 4) + '</td></tr>' +
        '<tr><td>Calibration</td><td>' + (cal.calibrated ? cal.method : 'None') + '</td></tr>' +
        '<tr><td>Brier (before/after)</td><td>' + num(cal.brier_score_before, 4) + ' / ' + num(cal.brier_score_after, 4) + '</td></tr>' +
        '<tr><td>ECE (before/after)</td><td>' + num(cal.ece_before, 4) + ' / ' + num(cal.ece_after, 4) + '</td></tr>' +
        '<tr><td>Base Score</td><td>' + safe(sc.base_score, '-') + '</td></tr>' +
        '<tr><td>Optimal Threshold</td><td>' + num(sc.optimal_threshold, 4) + '</td></tr>' +
      '</table>' +
      '<h6 class="mt-3">Default Level Distribution</h6>' +
      '<div>' + renderLevelBars(defaultLevels) + '</div>' +
    '</div>' +
    '</div>' +
    '<div class="row mt-2"><div class="col-12">' +
      '<h6>Confusion Matrix</h6>' +
      '<table class="table table-sm table-bordered" style="width:auto">' +
        '<tr><td></td><th>Pred Normal</th><th>Pred Default</th></tr>' +
        '<tr><th>Actual Normal</th><td class="bg-success bg-opacity-10">TN=' + safe(ev.confusion_matrix?.tn, 0) + '</td><td class="bg-danger bg-opacity-10">FP=' + safe(ev.confusion_matrix?.fp, 0) + '</td></tr>' +
        '<tr><th>Actual Default</th><td class="bg-danger bg-opacity-10">FN=' + safe(ev.confusion_matrix?.fn, 0) + '</td><td class="bg-success bg-opacity-10">TP=' + safe(ev.confusion_matrix?.tp, 0) + '</td></tr>' +
      '</table>' +
    '</div></div>';

  // --- Tab: Charts ---
  var chartNames = ['roc_curve', 'ks_curve', 'default_distribution', 'default_level_pie', 'score_distribution', 'confusion_matrix', 'woe_bins', 'coefficients'];
  var chartLabels = {
    'roc_curve': 'ROC Curve', 'ks_curve': 'KS Curve', 'default_distribution': 'Default Distribution',
    'default_level_pie': 'Default Level Pie', 'score_distribution': 'Score Distribution', 'confusion_matrix': 'Confusion Matrix',
    'woe_bins': 'WOE Bins', 'coefficients': 'Feature Coefficients',
  };
  var runId = '';
  if (r.charts_base_url) {
    runId = r.charts_base_url.split('/').pop();
  }
  var chartPaths = r.chart_paths || {};
  var chartHtml = '';
  chartNames.forEach(function(n) {
    if (chartPaths[n]) {
      chartHtml += '<div class="col-md-6 mb-3"><div class="chart-card">' +
        '<h6 class="chart-title">' + (chartLabels[n] || n) + '</h6>' +
        '<img src="/api/charts/' + runId + '/' + n + '.png" class="img-fluid rounded" alt="' + n + '" loading="lazy">' +
        '</div></div>';
    }
  });
  $('#charts-grid').innerHTML = chartHtml || '<p class="text-muted">Charts will appear here after training.</p>';

  // --- Tab: Features ---
  var impHtml = '<h6>Feature Importance</h6>';
  if (Object.keys(imp).length) {
    Object.entries(imp).forEach(function(entry) {
      var k = entry[0], v = entry[1];
      impHtml += '<div class="mb-1"><small>' + k + '</small>' +
        '<div class="progress" style="height:8px"><div class="progress-bar" style="width:' + (v * 100).toFixed(0) + '%"></div></div>' +
        '<small class="text-muted">' + (v * 100).toFixed(1) + '%</small></div>';
    });
  } else {
    impHtml += '<p class="text-muted">No feature importance data</p>';
  }
  $('#feature-importance-container').innerHTML = impHtml;

  var coefHtml = '<h6>Logistic Coefficients</h6>';
  if (Object.keys(coef).length) {
    var sorted = Object.entries(coef).sort(function(a, b) { return Math.abs(b[1]) - Math.abs(a[1]); });
    coefHtml += '<table class="table table-sm"><thead><tr><th>Feature</th><th>Coefficient</th><th>Odds Ratio</th></tr></thead><tbody>';
    sorted.forEach(function(entry) {
      var k = entry[0], v = entry[1];
      coefHtml += '<tr><td>' + k + '</td><td class="' + (v > 0 ? 'text-danger' : 'text-success') + '">' + v.toFixed(4) + '</td><td>' + Math.exp(v).toFixed(4) + '</td></tr>';
    });
    coefHtml += '</tbody></table>';
  } else {
    coefHtml += '<p class="text-muted">No coefficient data</p>';
  }
  $('#feature-coef-container').innerHTML = coefHtml;

  var iv = fe.iv_table || [];
  $('#iv-table-container').innerHTML = iv.length ?
    '<h6>IV Ranking</h6><table class="table table-sm"><thead><tr><th>Feature</th><th>IV</th><th>Power</th><th>Monotonic</th></tr></thead><tbody>' +
    iv.map(function(row) {
      return '<tr><td>' + row.feature + '</td><td>' + num(row.iv, 4) + '</td><td>' + safe(row.predictive_power, '') + '</td><td>' + (row.monotonic ? 'Y' : 'N') + '</td></tr>';
    }).join('') +
    '</tbody></table>' : '';

  // --- Tab: Top Risk ---
  $('#top-risk-table').innerHTML = topRisk.length ?
    '<table class="table table-sm table-hover"><thead><tr><th>#</th><th>Debt ID</th><th>Default Prob</th><th>Default Score</th><th>Default Level</th></tr></thead><tbody>' +
    topRisk.map(function(e, i) {
      var bg = e.risk_level >= 4 ? 'table-danger' : 'table-warning';
      var badgeBg = e.risk_level <= 2 ? 'success' : (e.risk_level === 3 ? 'warning' : 'danger');
      return '<tr class="' + bg + '"><td>' + (i + 1) + '</td><td>' + e.debt_id + '</td>' +
        '<td>' + (e.default_probability * 100).toFixed(2) + '%</td><td>' + e.risk_score.toFixed(0) + '</td>' +
        '<td><span class="badge bg-' + badgeBg + '">' + e.risk_label + '</span></td></tr>';
    }).join('') +
    '</tbody></table>' :
    '<p class="text-muted">No data</p>';

  // --- Tab: SHAP (lazy load) ---
  $('#shap-content').innerHTML =
    '<div class="text-center py-4">' +
    '<button class="btn btn-primary" onclick="loadShap()">Compute SHAP Analysis</button>' +
    '<p class="text-muted mt-2 small">点击后将在服务器端执行 SHAP 分析（约需 5-30 秒）</p>' +
    '</div>';
}

// ========================================================================
// SHAP 可解释性分析（按需加载）
// ────────────────────────────────────────────────────────────────────────
// loadShap() — 用户点击按钮后触发 POST /api/shap，显示加载动画，
//              成功时调用 renderShap() 渲染结果，失败时显示错误信息
// renderShap(shap) — 渲染三部分：
//   a) 全局 SHAP 特征重要性：CSS进度条展示每个特征的 mean(|SHAP|)
//   b) 单债项解释：Accordion（手风琴）组件，每项展开显示
//      base_value + 各特征的 SHAP 值及风险方向（推高风险/降低风险）
//   c) SHAP 可视化图表：summary_plot、dependence_plot 等PNG图片
// ========================================================================

async function loadShap() {
  var container = $('#shap-content');
  container.innerHTML = '<div class="text-center py-5"><div class="spinner-border text-primary"></div><p class="mt-2">SHAP analyzing... please wait</p></div>';

  try {
    var resp = await apiPost('/api/shap', { top_n: 10 });
    if (!resp.success) {
      container.innerHTML = '<div class="alert alert-danger">' + (resp.error || 'SHAP analysis failed') + '</div>';
      return;
    }
    renderShap(resp.shap);
  } catch (e) {
    container.innerHTML = '<div class="alert alert-danger">SHAP request failed: ' + e.message + '</div>';
  }
}

// ==================== SHAP 可解释性渲染 ====================
function renderShap(shap) {
  if (!shap) {
    $('#shap-content').innerHTML = '<p class="text-muted text-center py-5">SHAP 分析未启用或计算失败（请用 start.ps1 重启并确认控制台输出 shap OK）</p>';
    return;
  }

  var imp = shap.feature_importance || {};
  var explanations = shap.individual_explanations || [];
  var sortedFeat = Object.entries(imp).sort(function(a, b) { return b[1] - a[1]; });

  var html = '<div class="row"><div class="col-md-6"><h6>SHAP 全局特征重要性</h6>';

  // Bar chart using CSS
  if (sortedFeat.length) {
    var maxVal = sortedFeat[0][1];
    html += '<div class="mb-3">';
    sortedFeat.forEach(function(entry) {
      var name = entry[0], val = entry[1];
      var pct = val != null ? (val / maxVal * 100).toFixed(0) : '0';
      html += '<div class="mb-1"><small>' + name + ' (' + num(val, 4) + ')</small>' +
        '<div class="progress" style="height:8px"><div class="progress-bar bg-info" style="width:' + pct + '%"></div></div></div>';
    });
    html += '</div>';
  } else {
    html += '<p class="text-muted">No SHAP data</p>';
  }
  html += '</div>';

  // Individual explanations
  html += '<div class="col-md-6"><h6>单债项 SHAP 解释（高风险 Top ' + explanations.length + '）</h6>';
  if (explanations.length) {
    html += '<div class="accordion" id="shap-accordion">';
    explanations.forEach(function(ex, i) {
      var debtId = ex.debt_id || 'N/A';
      var prob = ex.default_probability != null ? (ex.default_probability * 100).toFixed(2) : '-';
      var base = ex.base_value != null ? ex.base_value.toFixed(4) : '-';
      html += '<div class="accordion-item">' +
        '<h2 class="accordion-header"><button class="accordion-button ' + (i > 0 ? 'collapsed' : '') + '" data-bs-toggle="collapse" data-bs-target="#shap-' + i + '">' +
        '#' + ex.rank + ' ' + debtId + ' (违约概率: ' + prob + '%)</button></h2>' +
        '<div id="shap-' + i + '" class="accordion-collapse collapse ' + (i === 0 ? 'show' : '') + '" data-bs-parent="#shap-accordion"><div class="accordion-body">' +
        '<small class="text-muted">Base value: ' + base + '</small>' +
        '<table class="table table-sm mt-2"><thead><tr><th>Feature</th><th>SHAP</th><th>Direction</th></tr></thead><tbody>';

      (ex.top_contributions || []).forEach(function(c) {
        var shapVal = c.shap_value != null ? c.shap_value.toFixed(4) : '-';
        var dirIcon = c.direction === 'increases_risk' ? '🔴 +' : '🟢 ';
        var dirClass = c.direction === 'increases_risk' ? 'text-danger' : 'text-success';
        html += '<tr><td>' + c.feature + '</td>' +
          '<td class="' + dirClass + '">' + dirIcon + shapVal + '</td>' +
          '<td><small>' + (c.direction === 'increases_risk' ? '推高风险' : '降低风险') + '</small></td></tr>';
      });
      html += '</tbody></table></div></div></div>';
    });
    html += '</div>';
  } else {
    html += '<p class="text-muted">No individual explanations</p>';
  }
  html += '</div></div>';

  // SHAP charts
  if (shap.chart_paths) {
    html += '<div class="row mt-3"><div class="col-12"><h6>SHAP 可视化图表</h6><div class="row" id="shap-charts-grid">';
    Object.entries(shap.chart_paths).forEach(function(entry) {
      var name = entry[0], path = entry[1];
      html += '<div class="col-md-6 mb-3"><img src="' + path.replace(/\\/g, '/').replace(/.*\/output\//, '/api/charts/') + '" class="img-fluid rounded" alt="' + name + '"></div>';
    });
    html += '</div></div></div>';
  }

  $('#shap-content').innerHTML = html;
}

// ========================================================================
// 辅助渲染函数
// ========================================================================
// renderLevelBars(levels) — 渲染五级风险等级分布进度条
//   极低风险(绿) / 低风险(浅绿) / 中风险(黄) / 高风险(橙) / 极高风险(红)
// interpretAuc(auc) — AUC 值转文字评级：≥0.9优秀 / ≥0.8良好 / ≥0.7一般 /
//                     ≥0.6较弱 / <0.6差
// downloadData() / downloadReport() — 触发 CSV 文件下载
// ========================================================================

function renderLevelBars(levels) {
  var colors = { '极低风险': '#4CAF50', '低风险': '#8BC34A', '中风险': '#FFC107', '高风险': '#FF9800', '极高风险': '#F44336' };
  var entries = Object.entries(levels);
  if (!entries.length) return '<p class="text-muted">No data</p>';
  var total = entries.reduce(function(s, entry) { return s + (entry[1].count || 0); }, 0) || 1;
  return entries.map(function(entry) {
    var name = entry[0], info = entry[1];
    var pct = ((info.ratio || 0) * 100).toFixed(0);
    return '<div class="mb-1"><small>' + name + '</small>' +
      '<div class="progress" style="height:10px">' +
      '<div class="progress-bar" style="width:' + pct + '%; background:' + (colors[name] || '#999') + '">' + (info.count || 0) + '</div>' +
      '</div></div>';
  }).join('');
}

function interpretAuc(auc) {
  if (auc == null) return '-';
  if (auc >= 0.9) return 'Excellent';
  if (auc >= 0.8) return 'Good';
  if (auc >= 0.7) return 'Fair';
  if (auc >= 0.6) return 'Weak';
  return 'Poor';
}

function downloadData() {
  window.open('/api/data/download', '_blank');
}

function downloadReport() {
  window.open('/api/report/download', '_blank');
}

// ========================================================================
// 文本分析报告加载
// ────────────────────────────────────────────────────────────────────────
// GET /api/report/text → 获取约1000字结构化Markdown报告
// → markdownToHtml() 转换为HTML → 渲染到 Tab1 "分析报告"
// 报告包含七个章节：数据概况/特征工程/模型性能/特征贡献度/评分体系/
// 阈值决策/结论与展望
// ========================================================================

function loadTextReport() {
  var container = $('#report-content');
  container.innerHTML = '<div class=\"text-center py-4\"><div class=\"spinner-border text-primary\"></div><p class=\"mt-2 text-muted\">正在生成分析报告...</p></div>';

  fetch('/api/report/text')
    .then(function(r) { return r.json(); })
    .then(function(data) {
      if (!data.success) {
        container.innerHTML = '<div class=\"alert alert-danger\">报告生成失败: ' + (data.error || '未知错误') + '</div>';
        return;
      }
      container.innerHTML = markdownToHtml(data.report);
    })
    .catch(function(e) {
      container.innerHTML = '<div class=\"alert alert-danger\">请求失败: ' + e.message + '</div>';
    });
}

// ========================================================================
// 大模型智能分析
// ────────────────────────────────────────────────────────────────────────
// GET /api/report/llm-analysis → 调用大模型对评估结果深度解读
// 未配置 MAAS_API_KEY 或调用失败时，后端自动回退内置规则建议
// 返回 { success, source: 'llm'|'fallback', model, analysis }
// → markdownToHtml() 转换为 HTML → 渲染到 Tab "智能分析"
// ========================================================================

function loadLlmAnalysis() {
  var container = $('#llm-content');
  container.innerHTML = '<div class="text-center py-4"><div class="spinner-border text-primary"></div><p class="mt-2 text-muted">正在调用大模型分析...</p></div>';

  fetch('/api/report/llm-analysis')
    .then(function(r) { return r.json(); })
    .then(function(data) {
      if (!data.success) {
        container.innerHTML = '<div class="alert alert-danger">生成失败: ' + (data.error || '未知错误') + '</div>';
        return;
      }
      var badge = data.source === 'llm'
        ? '<div class="alert alert-info small py-1 mb-2">🤖 由大模型「' + (data.model || '') + '」生成</div>'
        : '<div class="alert alert-secondary small py-1 mb-2">⚠️ 未配置大模型，以下为内置规则建议</div>';
      container.innerHTML = badge + markdownToHtml(data.analysis);
    })
    .catch(function(e) {
      container.innerHTML = '<div class="alert alert-danger">请求失败: ' + e.message + '</div>';
    });
}

// ========================================================================
// 计算过程追溯
// ────────────────────────────────────────────────────────────────────────
// GET /api/debug/trace → 获取建模全流程中间计算结果
// → 以Section+表格形式渲染，展示 WOE分箱值、回归系数、评分验算等细节
// 用于教学演示和结果验证
// ========================================================================

function loadTrace() {
  var container = $('#trace-content');
  container.innerHTML = '<div class=\"text-center py-3\"><div class=\"spinner-border spinner-border-sm text-secondary\"></div></div>';

  fetch('/api/debug/trace')
    .then(function(r) { return r.json(); })
    .then(function(data) {
      if (!data.success) {
        container.innerHTML = '<div class=\"alert alert-warning\">' + (data.error || '请先训练模型') + '</div>';
        return;
      }
      var html = '';
      data.sections.forEach(function(sec) {
        html += '<div class=\"trace-section mb-3\">';
        html += '<h6 class=\"trace-title\">' + sec.title + '</h6>';
        html += '<table class=\"table table-sm table-borderless trace-table\">';
        sec.rows.forEach(function(row) {
          html += '<tr><td class=\"trace-label\">' + row[0] + '</td><td class=\"trace-value\">' + row[1] + '</td></tr>';
        });
        html += '</table></div>';
      });
      container.innerHTML = html;
    })
    .catch(function(e) {
      container.innerHTML = '<div class=\"alert alert-danger\">请求失败: ' + e.message + '</div>';
    });
}

// ========================================================================
// Markdown → HTML 简易渲染器
// ────────────────────────────────────────────────────────────────────────
// 将 Markdown 文本转换为 HTML。支持的语法：
//   # / ## / ### / #### → h3 / h4 / h5 / h5 标题
//   **bold** → <strong>
//   --- → <hr>
//   - item → <li>（连续<li>包裹为<ul>）
//   「中文书名号」→ 斜体高亮 <em>
//   █ 字符 → 橙色评分柱
//   双换行 → 段落分隔 <p>，单换行 → <br>
//   &lt; 和 &gt; → blockquote 引用块
// ========================================================================

function markdownToHtml(md) {
  if (!md) return '';
  var html = md
    // Escape HTML
    .replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
    // Headings
    .replace(/^#### (.+)$/gm, '<h5 class=\"mt-3\">$1</h5>')
    .replace(/^### (.+)$/gm, '<h5 class=\"mt-3\">$1</h5>')
    .replace(/^## (.+)$/gm, '<h4 class=\"mt-4 text-primary\">$1</h4>')
    .replace(/^# (.+)$/gm, '<h3 class=\"mt-3 mb-3 text-center\">$1</h3>')
    // Bold
    .replace(/\*\*(.+?)\*\*/g, '<strong>$1</strong>')
    // Separator
    .replace(/^---$/gm, '<hr class=\"my-3\">')
    // Blockquote-like indented lines
    .replace(/^&gt; (.+)$/gm, '<blockquote class=\"blockquote\"><p>$1</p></blockquote>')
    // List items
    .replace(/^- (.+)$/gm, '<li>$1</li>')
    // Wrap consecutive <li> in <ul>
    .replace(/((?:<li>.*<\/li>\n?)+)/g, '<ul class=\"mb-2\">$1</ul>')
    // Bold+Italic markers
    .replace(/「(.+?)」/g, '<em class=\"text-dark fw-semibold\">$1</em>')
    // Score bar characters → styled bars
    .replace(/█+/g, function(m) { return '<span class=\"text-warning\">' + m + '</span>'; })
    // Paragraph breaks
    .replace(/\n\n/g, '</p><p class=\"mb-2\">')
    // Single newline → <br>
    .replace(/\n/g, '<br>');

  // Wrap in paragraph
  html = '<p class=\"mb-2\">' + html + '</p>';

  // Clean up empty paragraphs
  html = html.replace(/<p class="mb-2"><\/p>/g, '');
  html = html.replace(/<p class="mb-2">(\s*<br>\s*)+<\/p>/g, '');

  return '<div class=\"report-text\" style=\"max-width:900px;margin:0 auto;line-height:1.9;font-size:15px\">' + html + '</div>';
}

// ========================================================================
// 页面初始化
// ────────────────────────────────────────────────────────────────────────
// DOMContentLoaded 时调用 GET /api/session 获取当前会话状态：
//   若 has_data=true → 点亮 Step 1
//   若 has_model=true → 点亮 Step 2
// 用于页面刷新后恢复进度指示器状态（会话数据仍驻留在服务器内存中）
// ========================================================================

document.addEventListener('DOMContentLoaded', function() {
  fetch('/api/session').then(function(r) { return r.json(); }).then(function(s) {
    if (s.has_data) setStep(1);
    if (s.has_model) setStep(2);
  }).catch(function() {
    console.log('Server not yet available');
  });
});
