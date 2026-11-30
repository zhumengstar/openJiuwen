/**
 * Bank FTP Transfer Pricing — 前端交互脚本
 * ==========================================================
 * 数据流（用户操作驱动的两步流程）:
 *   1. doSimulate()  → POST /api/simulate  生成模拟存贷数据
 *   2. doAnalyze()   → POST /api/analyze   运行完整 FTP 分析闭环
 *      → renderResults() 填充指标卡片 / 图表 / 客户盈利 / 场景 / 报告
 */

'use strict';

// ========================================================================
// DOM 工具函数
// ========================================================================
const $ = (sel) => document.querySelector(sel);
const $$ = (sel) => document.querySelectorAll(sel);

function safe(v, fallback) { return (v != null) ? v : fallback; }

function num(v, decimals) {
  if (v == null) return '-';
  return Number(v).toFixed(decimals);
}

function pct(v, decimals) {
  if (v == null) return '-';
  return (Number(v) * 100).toFixed(decimals) + '%';
}

function setStatus(el, type, text) {
  el.className = 'status-badge status-' + type;
  el.textContent = text;
}

function setStep(n) {
  $$('.step').forEach(function (el) {
    var s = parseInt(el.dataset.step);
    el.classList.toggle('active', s <= n);
    el.classList.toggle('done', s < n);
  });
}

// ========================================================================
// API 通信层（NaN/Infinity → null 容错）
// ========================================================================
async function apiPost(url, body) {
  var resp = await fetch(url, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(body),
  });
  if (!resp.ok) throw new Error('HTTP ' + resp.status);
  var text = await resp.text();
  text = text.replace(/\bNaN\b/g, 'null');
  text = text.replace(/\bInfinity\b/g, 'null');
  text = text.replace(/\b-Infinity\b/g, 'null');
  try {
    return JSON.parse(text);
  } catch (e) {
    console.error('JSON parse failed:', text.substring(0, 300));
    throw new Error('JSON parse error: ' + e.message);
  }
}

// ========================================================================
// 通用表格渲染
// ========================================================================
function renderTable(records, columns) {
  var html = '<thead><tr>' + columns.map(function (c) {
    return '<th>' + (c.label || c.key) + '</th>';
  }).join('') + '</tr></thead><tbody>';
  records.forEach(function (row) {
    html += '<tr>' + columns.map(function (c) {
      var v = row[c.key];
      if (c.key === 'cust_id') v = sanitizeCustId(v);
      if (v == null) return '<td class="text-muted">--</td>';
      if (c.format === 'pct') return '<td>' + pct(v, 2) + '</td>';
      if (c.format === 'money') return '<td>' + Number(v).toLocaleString('zh-CN', { maximumFractionDigits: 0 }) + '</td>';
      if (c.format === 'num') return '<td>' + num(v, 4) + '</td>';
      if (typeof v === 'number') return '<td>' + num(v, 4) + '</td>';
      return '<td>' + v + '</td>';
    }).join('') + '</tr>';
  });
  return html + '</tbody>';
}

// ========================================================================
// Step 1: 生成模拟数据
// ========================================================================
async function doSimulate() {
  var btn = $('#btn-simulate');
  var status = $('#status-sim');
  btn.disabled = true;
  setStatus(status, 'loading', 'Generating...');

  try {
    var resp = await apiPost('/api/simulate', {
      n_customers: parseInt($('#inp-n-customers').value) || 200,
      n_deposits: parseInt($('#inp-n-deposits').value) || 300,
      n_loans: parseInt($('#inp-n-loans').value) || 250,
      seed: parseInt($('#inp-seed').value) || 42,
    });

    if (!resp.success) {
      setStatus(status, 'error', resp.error || '生成失败');
      return;
    }

    var s = resp.summary;
    setStatus(status, 'ok', 'OK: ' + s.n_customers + ' 客户');
    setStep(1);
    $('#btn-analyze').disabled = false;

    var depCols = [
      { key: 'biz_id', label: '业务编号' }, { key: 'cust_id', label: '客户标识' },
      { key: 'deposit_type', label: '存款类型' }, { key: 'principal', label: '本金(元)', format: 'money' },
      { key: 'contract_rate', label: '合同利率', format: 'pct' }, { key: 'customer_risk_level', label: '风险等级' },
    ];
    var loanCols = [
      { key: 'biz_id', label: '业务编号' }, { key: 'cust_id', label: '客户标识' },
      { key: 'loan_type', label: '贷款类型' }, { key: 'principal', label: '本金(元)', format: 'money' },
      { key: 'contract_rate', label: '合同利率', format: 'pct' }, { key: 'repayment_type', label: '还款方式' },
    ];
    $('#tbl-dep').innerHTML = renderTable(resp.deposit_preview, depCols);
    $('#tbl-loan').innerHTML = renderTable(resp.loan_preview, loanCols);
    $('#sim-preview').style.display = '';
    $('#sim-summary-text').textContent =
      '客户 ' + s.n_customers + ' | 存款 ' + s.n_deposits + ' 笔 | 贷款 ' + s.n_loans + ' 笔';
  } catch (e) {
    setStatus(status, 'error', 'Network error: ' + e.message);
    console.error(e);
  } finally {
    btn.disabled = false;
  }
}

// ========================================================================
// Step 2: 运行完整 FTP 分析
// ========================================================================
async function doAnalyze() {
  var btn = $('#btn-analyze');
  var status = $('#status-analyze');
  btn.disabled = true;
  setStatus(status, 'loading', 'Analyzing...');

  try {
    var resp = await apiPost('/api/analyze', {
      capital_ratio: parseFloat($('#inp-capital-ratio').value) || 0.10,
      capital_cost_rate: parseFloat($('#inp-capital-cost').value) || 0.10,
      rate_up_bps: parseFloat($('#inp-up-bps').value) || 50,
      rate_down_bps: parseFloat($('#inp-down-bps').value) || -50,
    });

    if (!resp.success) {
      setStatus(status, 'error', resp.error || '分析失败');
      return;
    }

    setStatus(status, 'ok', 'OK - 分析完成');
    setStep(3);
    renderResults(resp);
  } catch (e) {
    setStatus(status, 'error', 'Analysis failed: ' + e.message);
    console.error(e);
  } finally {
    btn.disabled = false;
  }
}

// ========================================================================
// Step 3: 渲染结果
// ========================================================================
function renderResults(r) {
  var p = r.pricing || {};
  var cp = r.customer_profit || {};
  var mc = r.method_comparison || {};
  var sc = r.scenarios || {};

  $('#section-results').style.display = '';

  // --- 指标卡片 ---
  var cards = [
    { label: '存款平均利差', value: pct(safe(p.deposit && p.deposit.avg_margin), 2), color: '#2196F3' },
    { label: '贷款平均利差', value: pct(safe(p.loan && p.loan.avg_margin), 2), color: '#FF9800' },
    { label: '高价值客户', value: safe(cp.n_high_value, '-'), color: '#4CAF50' },
    { label: '亏损客户', value: safe(cp.n_loss, '-'), color: '#db4437' },
    { label: '客户合计 EVA(万)', value: cp.total_eva != null ? (cp.total_eva / 10000).toFixed(0) : '-', color: '#9C27B0' },
    { label: '升息翻转客户', value: safe(sc.up && sc.up.transition_count, '-'), color: '#795548' },
  ];
  $('#metrics-cards').innerHTML = cards.map(function (c) {
    return '<div class="col-md-2"><div class="metric-card">' +
      '<div class="metric-value" style="color:' + c.color + '">' + c.value + '</div>' +
      '<div class="metric-label">' + c.label + '</div></div></div>';
  }).join('');

  // --- 图表 ---
  var charts = r.charts || {};
  var chartDefs = [
    { key: 'yield_curve', label: 'FTP 收益率曲线（基准/升息/降息）' },
    { key: 'profit_distribution', label: '客户 EVA 盈利分布' },
    { key: 'top_customers', label: 'Top 高价值 / 亏损客户排名' },
  ];
  $('#charts-grid').innerHTML = chartDefs.map(function (c) {
    return charts[c.key]
      ? '<div class="col-md-6 mb-3"><div class="chart-card">' +
        '<h6 class="chart-title">' + c.label + '</h6>' +
        '<img src="/api/charts/' + c.key + '" class="img-fluid rounded" alt="' + c.key + '" loading="lazy">' +
        '</div></div>'
      : '';
  }).join('');

  // --- 现金流拆分法对比说明 ---
  if (mc && mc.amortizing_count > 0) {
    var diffText = mc.cashflow_vs_match_ftp_bps != null
      ? '价差均值 ' + (mc.cashflow_vs_match_ftp_bps > 0 ? '+' : '') + mc.cashflow_vs_match_ftp_bps + ' bps'
      : '';
    $('#charts-grid').insertAdjacentHTML('beforeend',
      '<div class="col-12"><div class="alert alert-info small mb-0">' +
      '💡 现金流拆分法 vs 期限匹配法：' + mc.amortizing_count + ' 笔分期还本贷款，' + diffText +
      '（上倾曲线下，现金流拆分加权平均期限更短、FTP 更低）</div></div>');
  }

  // --- 客户盈利表 ---
  var custCols = [
    { key: 'cust_id', label: '客户标识' }, { key: 'customer_class', label: '分类' },
    { key: 'net_income', label: '净收益(元)', format: 'money' },
    { key: 'eva', label: 'EVA(元)', format: 'money' },
    { key: 'avg_margin', label: '平均利差', format: 'pct' },
  ];
  $('#top-customers-table').innerHTML =
    '<h6 class="text-success">Top 10 高价值客户</h6>' +
    '<table class="table table-sm table-hover">' + renderTable(cp.top_customers || [], custCols) + '</table>';
  $('#loss-customers-table').innerHTML =
    '<h6 class="text-danger">Top 10 亏损客户</h6>' +
    '<table class="table table-sm table-hover">' + renderTable(cp.loss_customers || [], custCols) + '</table>';

  // --- 场景模拟表 ---
  var scenCols = [
    { key: 'cust_id', label: '客户标识' }, { key: 'base_eva', label: '基准 EVA(元)', format: 'money' },
    { key: 'scenario_eva', label: '场景 EVA(元)', format: 'money' },
    { key: 'eva_change', label: 'EVA 变动(元)', format: 'money' },
    { key: 'direction', label: '方向' },
  ];
  var scenNames = ['up', 'down'];
  var scenLabels = { up: '升息', down: '降息' };
  $('#scenario-tables').innerHTML = scenNames.map(function (name) {
    var s = sc[name] || {};
    var trans = s.transitions || [];
    return '<div class="col-md-6">' +
      '<h6>' + scenLabels[name] + ' (' + (s.bps > 0 ? '+' : '') + s.bps + ' bps) — 盈亏翻转 ' +
      (s.transition_count || 0) + ' 户</h6>' +
      '<div class="table-responsive" style="max-height:400px">' +
      (trans.length
        ? '<table class="table table-sm table-hover">' + renderTable(trans, scenCols) + '</table>'
        : '<p class="text-muted">无盈亏翻转客户</p>') +
      '</div></div>';
  }).join('');

  // --- 批量情景仿真（利率 × 风险等级）---
  renderBatchScenarios(r.batch_scenarios || []);

  // --- 分析报告（结构化表格 + 解读）---
  $('#report-content').innerHTML = renderReportSections(r.report_sections || []);

  // --- 计算中间过程 ---
  fetchTrace();
}

// ========================================================================
// 结构化表格报告渲染
// ========================================================================
function renderReportSections(sections) {
  // 渲染结构化表格报告。sections 由后端 build_report_sections 生成，结构：
  //   [{ title, analysis, tables: [{ title, header: [], rows: [[]] }] }, ...]
  // 逐章节输出「章节标题 + 解读段落 + 若干表格」，比 Markdown 更易读。
  if (!sections || !sections.length) {
    return '<p class="text-muted text-center py-5">暂无报告内容</p>';
  }
  return sections.map(function (sec) {
    var out = '<div class="report-section mb-4">';
    out += '<h5 class="report-sec-title">' + esc(sec.title) + '</h5>';
    if (sec.analysis) {
      out += '<div class="report-analysis">' + sec.analysis.split('\n').filter(Boolean).map(function (p) {
        return '<p>' + esc(p) + '</p>';
      }).join('') + '</div>';
    }
    (sec.tables || []).forEach(function (t) {
      out += '<div class="report-table-wrap mb-3">';
      if (t.title) out += '<div class="report-table-title">' + esc(t.title) + '</div>';
      out += '<table class="table table-sm table-bordered report-table"><thead><tr>';
      (t.header || []).forEach(function (h) { out += '<th>' + esc(h) + '</th>'; });
      out += '</tr></thead><tbody>';
      (t.rows || []).forEach(function (row) {
        out += '<tr>';
        row.forEach(function (cell) {
          out += '<td>' + esc(String(cell == null ? '--' : cell)) + '</td>';
        });
        out += '</tr>';
      });
      out += '</tbody></table></div>';
    });
    out += '</div>';
    return out;
  }).join('');
}

// ========================================================================
// 计算中间过程渲染
// ========================================================================
async function fetchTrace() {
  // 计算中间过程是独立 GET 接口（/api/debug/trace），从服务端会话读取中间量，
  // 而非 analyze 响应体携带——因为中间验算细节仅教学演示用，不必占用分析主接口。
  try {
    var resp = await fetch('/api/debug/trace');
    if (!resp.ok) throw new Error('HTTP ' + resp.status);
    var data = await resp.json();
    if (data.success) {
      $('#trace-content').innerHTML = renderTrace(data.sections || []);
    }
  } catch (e) {
    console.error('trace fetch failed:', e);
  }
}

function renderTrace(sections) {
  // 渲染计算过程追溯。sections 结构：
  //   [{ title, rows: [["键", "值"], ...] }, ...]
  // 每个 section 是一个「键值对」表格，左列 trace-key 固定宽度、右列可换行。
  if (!sections || !sections.length) {
    return '<p class="text-muted text-center py-5">暂无计算过程数据</p>';
  }
  return sections.map(function (sec) {
    var out = '<div class="trace-section mb-3">';
    out += '<div class="trace-sec-title">' + esc(sec.title) + '</div>';
    out += '<table class="table table-sm trace-table"><tbody>';
    (sec.rows || []).forEach(function (row) {
      out += '<tr><th class="trace-key">' + esc(row[0]) + '</th><td>' + esc(String(row[1] == null ? '--' : row[1])) + '</td></tr>';
    });
    out += '</tbody></table></div>';
    return out;
  }).join('');
}

// HTML 转义
function esc(s) {
  return String(s == null ? '' : s)
    .replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;');
}

// 客户标识脱敏：统一输出 CUST_XXXXXX 格式（纯占位，无真实客户信息）
function sanitizeCustId(id) {
  var s = String(id == null ? '' : id).trim();
  var m = s.match(/^CUST_(\d+)$/i);
  if (m) return 'CUST_' + m[1].padStart(6, '0');
  var n = parseInt(s, 10);
  if (isNaN(n) || n <= 0) return 'CUST_000001';
  return 'CUST_' + String(n).padStart(6, '0');
}

// ========================================================================
// 批量情景仿真（利率 × 客户风险等级）渲染
// ========================================================================
function renderBatchScenarios(batch) {
  // batch 由后端 run_batch_scenarios 生成，每项含：
  //   { name, rate_bps, risk_delta, total_eva, eva_change, top_movers:[{...}] }
  // 渲染「组合 ΔEVA 矩阵」+「最差情景最敏感客户 Top 10」+ 汇总说明。
  if (!batch || !batch.length) {
    $('#batch-content').innerHTML = '<p class="text-muted text-center py-5">暂无批量情景数据</p>';
    return;
  }

  // 网格轴：利率列升序、风险行降序（「上迁」置顶）
  function uniqueSorted(arr, asc) {
    return arr.filter(function (v, i, a) { return a.indexOf(v) === i; })
      .sort(function (a, b) { return asc ? a - b : b - a; });
  }
  var rates = uniqueSorted(batch.map(function (b) { return b.rate_bps; }), true);
  var risks = uniqueSorted(batch.map(function (b) { return b.risk_delta; }), false);

  function rateLabel(b) { return b === 0 ? '0bps' : (b > 0 ? '+' + b + 'bps' : b + 'bps'); }
  function riskLabel(d) { return d > 0 ? '风险上迁' + d + '级' : (d < 0 ? '风险下迁' + (-d) + '级' : '风险不变'); }
  function fmtWan(v) { return v == null ? '—' : (v / 10000).toFixed(1) + ' 万'; }
  function signCls(v) { return v > 0 ? 'batch-pos' : (v < 0 ? 'batch-neg' : ''); }
  function find(rate, risk) {
    for (var i = 0; i < batch.length; i++) {
      if (batch[i].rate_bps === rate && batch[i].risk_delta === risk) return batch[i];
    }
    return null;
  }

  // 定位最优 / 最差情景
  var worst = batch[0], best = batch[0];
  batch.forEach(function (b) {
    if (b.eva_change < worst.eva_change) worst = b;
    if (b.eva_change > best.eva_change) best = b;
  });

  var html = '<div class="batch-section">';

  // 矩阵表
  html += '<h6 class="batch-title">组合 EVA 变动矩阵（ΔEVA，单位：万元；行为风险等级、列为利率）</h6>';
  html += '<div class="table-responsive"><table class="table table-sm table-bordered batch-matrix"><thead><tr>';
  html += '<th>风险 \\ 利率</th>';
  rates.forEach(function (r) { html += '<th>' + esc(rateLabel(r)) + '</th>'; });
  html += '</tr></thead><tbody>';
  risks.forEach(function (d) {
    html += '<tr><th>' + esc(riskLabel(d)) + '</th>';
    rates.forEach(function (r) {
      var b = find(r, d);
      var v = b ? b.eva_change : null;
      html += '<td class="' + signCls(v) + '">' + esc(fmtWan(v)) + '</td>';
    });
    html += '</tr>';
  });
  html += '</tbody></table></div>';

  // 最差情景最敏感客户 Top 10
  html += '<h6 class="batch-title mt-3">最差情景「' + esc(worst.name) + '」最敏感客户 Top 10（按 |ΔEVA|）</h6>';
  html += '<div class="table-responsive"><table class="table table-sm table-hover batch-movers"><thead><tr>';
  ['客户', '分类', '基准 EVA', '情景 EVA', 'ΔEVA'].forEach(function (h) { html += '<th>' + h + '</th>'; });
  html += '</tr></thead><tbody>';
  (worst.top_movers || []).forEach(function (m) {
    html += '<tr><td>' + esc(sanitizeCustId(m.cust_id)) + '</td><td>' + esc(m.customer_class) + '</td>';
    html += '<td>' + esc(fmtWan(m.base_eva)) + '</td><td>' + esc(fmtWan(m.scenario_eva)) + '</td>';
    html += '<td class="' + signCls(m.eva_change) + '">' + esc(fmtWan(m.eva_change)) + '</td></tr>';
  });
  html += '</tbody></table></div>';

  // 汇总说明
  html += '<div class="alert alert-light small mb-0">共 ' + batch.length + ' 组情景：最差「' + esc(worst.name) +
    '」ΔEVA ' + esc(fmtWan(worst.eva_change)) + '，最优「' + esc(best.name) +
    '」ΔEVA ' + esc(fmtWan(best.eva_change)) + '。</div>';

  html += '</div>';
  $('#batch-content').innerHTML = html;
}

// ========================================================================
// 大模型智能分析
// ────────────────────────────────────────────────────────────────────────
// GET /api/report/llm-analysis → 调用大模型对 FTP 定价与客户盈利结果深度解读
// 未配置 MAAS_API_KEY 或调用失败时，后端自动回退内置规则建议
// 返回 { success, source: 'llm'|'fallback', model, analysis }
// → markdownToHtml() 转换为 HTML → 渲染到 Tab "智能分析"
// ========================================================================

function loadLlmAnalysis() {
  var container = $('#llm-content');
  container.innerHTML = '<div class="text-center py-4"><div class="spinner-border text-primary"></div><p class="mt-2 text-muted">正在调用大模型分析...</p></div>';

  fetch('/api/report/llm-analysis')
    .then(function (r) { return r.json(); })
    .then(function (data) {
      if (!data.success) {
        container.innerHTML = '<div class="alert alert-danger">生成失败: ' + (data.error || '未知错误') + '</div>';
        return;
      }
      var badge = data.source === 'llm'
        ? '<div class="alert alert-info small py-1 mb-2">🤖 由大模型「' + (data.model || '') + '」生成</div>'
        : '<div class="alert alert-secondary small py-1 mb-2">⚠️ 未配置大模型，以下为内置规则建议</div>';
      container.innerHTML = badge + markdownToHtml(data.analysis);
    })
    .catch(function (e) {
      container.innerHTML = '<div class="alert alert-danger">请求失败: ' + e.message + '</div>';
    });
}

// ========================================================================
// Markdown → HTML 简易渲染器
// ────────────────────────────────────────────────────────────────────────
// 将 Markdown 文本转换为 HTML。支持的语法：
//   # / ## / ### / #### → 标题
//   **bold** → <strong>
//   --- → <hr>
//   - item → <li>（连续<li>包裹为<ul>）
//   「中文书名号」→ 斜体高亮 <em>
//   双换行 → 段落分隔 <p>，单换行 → <br>
// ========================================================================

function markdownToHtml(md) {
  if (!md) return '';
  var html = md
    // Escape HTML
    .replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
    // Headings
    .replace(/^#### (.+)$/gm, '<h5 class="mt-3">$1</h5>')
    .replace(/^### (.+)$/gm, '<h5 class="mt-3">$1</h5>')
    .replace(/^## (.+)$/gm, '<h4 class="mt-4 text-primary">$1</h4>')
    .replace(/^# (.+)$/gm, '<h3 class="mt-3 mb-3 text-center">$1</h3>')
    // Bold
    .replace(/\*\*(.+?)\*\*/g, '<strong>$1</strong>')
    // Separator
    .replace(/^---$/gm, '<hr class="my-3">')
    // List items
    .replace(/^- (.+)$/gm, '<li>$1</li>')
    // Wrap consecutive <li> in <ul>
    .replace(/((?:<li>.*<\/li>\n?)+)/g, '<ul class="mb-2">$1</ul>')
    // Chinese book title marks → emphasis
    .replace(/「(.+?)」/g, '<em class="text-dark fw-semibold">$1</em>')
    // Paragraph breaks
    .replace(/\n\n/g, '</p><p class="mb-2">')
    // Single newline → <br>
    .replace(/\n/g, '<br>');

  html = '<p class="mb-2">' + html + '</p>';

  // Clean up empty paragraphs
  html = html.replace(/<p class="mb-2"><\/p>/g, '');
  html = html.replace(/<p class="mb-2">(\s*<br>\s*)+<\/p>/g, '');

  return '<div class="report-text" style="max-width:900px;margin:0 auto;line-height:1.9;font-size:15px">' + html + '</div>';
}

// ========================================================================
// 下载
// ========================================================================
function downloadData() {
  window.open('/api/data/download', '_blank');
}

function downloadReport() {
  window.open('/api/report/download', '_blank');
}

// ========================================================================
// 页面初始化
// ========================================================================
document.addEventListener('DOMContentLoaded', function () {
  fetch('/api/session').then(function (r) { return r.json(); }).then(function (s) {
    if (s.has_data) setStep(1);
    if (s.has_result) setStep(3);
  }).catch(function () {
    console.log('Server not yet available');
  });
});
