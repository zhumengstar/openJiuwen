/**
 * Entity Risk Logistic Model — 前端交互脚本
 *
 * 数据流:
 *   1. doSimulate()  → POST /api/simulate  → 生成模拟数据 → 展示预览表格
 *   2. doTrain()     → POST /api/train      → 特征工程+训练+评估+评分 → 渲染结果
 *   3. renderResults() → 填充5个Tab: 报告/摘要/图表/特征/高风险主体
 *   4. loadTextReport() → GET /api/report/text → 生成1000+字分析报告
 *
 * 容错设计:
 *   - 所有 API 响应先经 NaN→null 正则替换再 JSON.parse
 *   - safe()/num() 对所有渲染变量做空值兜底
 *   - ES5 兼容语法（无 class/const 解构），确保浏览器兼容性
 */
'use strict';

// ==================== DOM 工具 ====================
const $ = (sel) => document.querySelector(sel);
const $$ = (sel) => document.querySelectorAll(sel);

function safe(v, fallback) { return (v != null) ? v : fallback; }
function num(v, decimals) {
  if (v == null) return '-';
  return Number(v).toFixed(decimals);
}

function setStatus(el, type, text) {
  el.className = 'status-badge status-' + type;
  el.textContent = text;
}

function setStep(n) {
  $$('.step').forEach(function(el) {
    var s = parseInt(el.dataset.step);
    el.classList.toggle('active', s <= n);
    el.classList.toggle('done', s < n);
  });
}

// ==================== API ====================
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
    console.error('JSON parse failed even after NaN cleanup. Raw text (first 300 chars):', text.substring(0, 300));
    throw new Error('JSON parse error: ' + e.message);
  }
}

// ==================== Step 1 ====================
async function doSimulate() {
  var btn = $('#btn-simulate');
  var status = $('#status-sim');
  btn.disabled = true;
  setStatus(status, 'loading', 'Generating...');

  try {
    var resp = await apiPost('/api/simulate', {
      n_samples: parseInt($('#inp-n-samples').value) || 5000,
      risk_ratio: parseFloat($('#inp-risk-ratio').value) || 0.15,
      seed: parseInt($('#inp-seed').value) || 42,
    });

    if (!resp.success) {
      setStatus(status, 'error', resp.error);
      return;
    }

    setStatus(status, 'ok', 'OK: ' + resp.summary.total_samples + ' samples');
    setStep(1);
    $('#btn-train').disabled = false;

    // Preview table
    var preview = resp.data_preview.slice(0, 10);
    var cols = ['entity_id', 'asset_liability_ratio', 'net_profit_growth', 'negative_announcements', 'equity_pledge_ratio', 'is_risk'];
    var html = '<thead><tr>' + cols.map(function(c) { return '<th>' + c + '</th>'; }).join('') + '</tr></thead><tbody>';
    preview.forEach(function(row) {
      html += '<tr>' + cols.map(function(c) {
        var v = row[c];
        if (c === 'is_risk') return '<td><span class="badge bg-' + (v === 1 ? 'danger' : 'success') + '">' + (v === 1 ? 'Risk' : 'Normal') + '</span></td>';
        if (typeof v === 'number') return '<td>' + v.toFixed(4) + '</td>';
        return '<td>' + v + '</td>';
      }).join('') + '</tr>';
    });
    html += '</tbody>';
    $('#tbl-preview').innerHTML = html;
    $('#sim-preview').style.display = '';
    $('#sim-summary-text').textContent =
      'Total: ' + resp.summary.total_samples + ' | Risk: ' + resp.summary.risk_count + ' (' + (resp.summary.risk_ratio * 100).toFixed(1) + '%) | Features: ' + resp.summary.n_features;

  } catch (e) {
    setStatus(status, 'error', 'Network error: ' + e.message);
    console.error(e);
  } finally {
    btn.disabled = false;
  }
}

// ==================== Step 2 ====================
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
      penalty: $('#inp-penalty').value,
      C: parseFloat($('#inp-C').value) || 1.0,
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

// ==================== Step 3: Render ====================
function renderResults(r) {
  var ev = r.evaluation || {};
  var sc = r.scoring || {};
  var tm = r.train_metrics || {};
  var cal = r.calibration || {};
  var fe = r.feature_engineering || {};
  var riskLevels = r.risk_levels || {};
  var imp = r.feature_importance || {};
  var coef = r.coefficients || {};
  var topRisk = r.top_risk_entities || [];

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
        '<tr><td>Penalty</td><td>' + safe(tm.penalty, '-').toUpperCase() + ' (C=' + safe(tm.C, '-') + ')</td></tr>' +
        '<tr><td>Train Accuracy</td><td>' + num(tm.train_accuracy, 4) + '</td></tr>' +
        '<tr><td>Intercept</td><td>' + num(r.intercept, 4) + '</td></tr>' +
        '<tr><td>Calibration</td><td>' + (cal.calibrated ? cal.method : 'None') + '</td></tr>' +
        '<tr><td>Brier (before/after)</td><td>' + num(cal.brier_score_before, 4) + ' / ' + num(cal.brier_score_after, 4) + '</td></tr>' +
        '<tr><td>ECE (before/after)</td><td>' + num(cal.ece_before, 4) + ' / ' + num(cal.ece_after, 4) + '</td></tr>' +
        '<tr><td>Base Score</td><td>' + safe(sc.base_score, '-') + '</td></tr>' +
        '<tr><td>Optimal Threshold</td><td>' + num(sc.optimal_threshold, 4) + '</td></tr>' +
      '</table>' +
      '<h6 class="mt-3">Risk Level Distribution</h6>' +
      '<div>' + renderLevelBars(riskLevels) + '</div>' +
    '</div>' +
    '</div>' +
    '<div class="row mt-2"><div class="col-12">' +
      '<h6>Confusion Matrix</h6>' +
      '<table class="table table-sm table-bordered" style="width:auto">' +
        '<tr><td></td><th>Pred Normal</th><th>Pred Risk</th></tr>' +
        '<tr><th>Actual Normal</th><td class="bg-success bg-opacity-10">TN=' + safe(ev.confusion_matrix?.tn, 0) + '</td><td class="bg-danger bg-opacity-10">FP=' + safe(ev.confusion_matrix?.fp, 0) + '</td></tr>' +
        '<tr><th>Actual Risk</th><td class="bg-danger bg-opacity-10">FN=' + safe(ev.confusion_matrix?.fn, 0) + '</td><td class="bg-success bg-opacity-10">TP=' + safe(ev.confusion_matrix?.tp, 0) + '</td></tr>' +
      '</table>' +
    '</div></div>';

  // --- Tab: Charts ---
  var chartNames = ['roc_curve', 'ks_curve', 'risk_distribution', 'risk_level_pie', 'score_distribution', 'confusion_matrix', 'woe_bins', 'coefficients'];
  var chartLabels = {
    'roc_curve': 'ROC Curve', 'ks_curve': 'KS Curve', 'risk_distribution': 'Risk Distribution',
    'risk_level_pie': 'Risk Level Pie', 'score_distribution': 'Score Distribution', 'confusion_matrix': 'Confusion Matrix',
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
    '<table class="table table-sm table-hover"><thead><tr><th>#</th><th>Entity ID</th><th>Default Prob</th><th>Risk Score</th><th>Risk Level</th></tr></thead><tbody>' +
    topRisk.map(function(e, i) {
      var bg = e.risk_level >= 4 ? 'table-danger' : 'table-warning';
      var badgeBg = e.risk_level <= 2 ? 'success' : (e.risk_level === 3 ? 'warning' : 'danger');
      return '<tr class="' + bg + '"><td>' + (i + 1) + '</td><td>' + e.entity_id + '</td>' +
        '<td>' + (e.default_probability * 100).toFixed(2) + '%</td><td>' + e.risk_score.toFixed(0) + '</td>' +
        '<td><span class="badge bg-' + badgeBg + '">' + e.risk_label + '</span></td></tr>';
    }).join('') +
    '</tbody></table>' :
    '<p class="text-muted">No data</p>';
}

// ==================== Helpers ====================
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

// ==================== 分析报告 ====================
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

// ==================== 大模型智能分析 ====================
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

// ==================== Markdown → HTML 渲染器 ====================
// 将后端生成的 Markdown 格式报告转为带样式的 HTML
// 支持的语法: #标题 / **粗体** / -列表 / ---分割线 / « » 特征名高亮 / █ 进度条
// ==================== 计算追溯 ====================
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

// ==================== Markdown → HTML 渲染器 ====================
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

// ==================== Init ====================
document.addEventListener('DOMContentLoaded', function() {
  fetch('/api/session').then(function(r) { return r.json(); }).then(function(s) {
    if (s.has_data) setStep(1);
    if (s.has_model) setStep(2);
  }).catch(function() {
    console.log('Server not yet available');
  });
});
