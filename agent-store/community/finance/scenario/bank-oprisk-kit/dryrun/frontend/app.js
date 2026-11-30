/* bank-oprisk-kit 前端逻辑（原生 JS + Bootstrap 5） */
"use strict";

const state = {
  simulated: false,
  analyzed: false,
  simulateSummary: null,
  analyzeSummary: null,
  reportSections: [],
  charts: {},
};

const $ = (sel) => document.querySelector(sel);

/* ---------- 工具函数 ---------- */
function fmtMoney(v) {
  if (v === null || v === undefined || Number.isNaN(v)) return "—";
  return Number(v).toLocaleString("zh-CN", { maximumFractionDigits: 2 }) + " 元";
}
function fmtPct(v) {
  if (v === null || v === undefined) return "—";
  return (Number(v) * 100).toFixed(2) + "%";
}
function showAlert(type, text) {
  $("#alert-area").innerHTML =
    `<div class="alert alert-${type} alert-dismissible fade show py-2">${text}<button type="button" class="btn-close" data-bs-dismiss="alert"></button></div>`;
}
async function api(url, opts) {
  const resp = await fetch(url, opts);
  const data = await resp.json();
  if (!resp.ok || data.success === false) {
    throw new Error(data.error || `请求失败（${resp.status}）`);
  }
  return data;
}
function kvTable(rows) {
  if (!rows || !rows.length) return '<p class="text-muted small mb-0">暂无数据</p>';
  const body = rows
    .map(([k, v]) => `<tr><th class="w-50">${k}</th><td>${v ?? "—"}</td></tr>`)
    .join("");
  return `<table class="table table-sm table-bordered mb-0"><tbody>${body}</tbody></table>`;
}
function dataTable(table) {
  if (!table || !table.columns || !table.rows) return "";
  const head = table.columns.map((c) => `<th>${c}</th>`).join("");
  const body = (table.rows || [])
    .map((row) => `<tr>${row.map((c) => `<td>${c ?? "—"}</td>`).join("")}</tr>`)
    .join("");
  return `<table class="table table-sm table-striped table-bordered mb-0 small"><thead><tr>${head}</tr></thead><tbody>${body}</tbody></table>`;
}

/* ---------- 概览 ---------- */
function renderOverview() {
  const s = state.simulateSummary || {};
  const a = state.analyzeSummary || {};
  const cards = [
    ["损失事件", `${s.n_events ?? "—"} 笔`, "text-bg-primary"],
    ["损失总额", fmtMoney(s.total_loss), "text-bg-primary"],
    ["净损失（损失−追回）", fmtMoney(s.net_loss), "text-bg-info"],
    ["高风险单元", a.rcsa ? `${a.rcsa.n_high_risk_units} 个` : "—", "text-bg-warning"],
    ["KRI 违规指标", a.kri ? `${a.kri.n_breached} 条` : "—", "text-bg-warning"],
    ["BIA 资本", a.bia ? fmtMoney(a.bia.capital) : "—", "text-bg-success"],
    ["新标准法 ORC", a.tsa ? fmtMoney(a.tsa.orc) : "—", "text-bg-success"],
    ["情景非预期损失 UL", a.scenario ? fmtMoney(a.scenario.total_unexpected_loss) : "—", "text-bg-secondary"],
  ];
  $("#overview-cards").innerHTML = cards
    .map(
      ([title, value, cls]) =>
        `<div class="col-6 col-md-3"><div class="card ${cls} text-white h-100"><div class="card-body py-2"><div class="small opacity-75">${title}</div><div class="fs-5 fw-bold">${value}</div></div></div></div>`
    )
    .join("");
  if (state.charts.capital_comparison) $("#chart-capital-overview").src = state.charts.capital_comparison + "?t=" + Date.now();
  if (state.charts.loss_distribution) $("#chart-loss-overview").src = state.charts.loss_distribution + "?t=" + Date.now();
}

/* ---------- 四大工具 ---------- */
function renderTools() {
  const a = state.analyzeSummary;
  if (!a) return;
  // LDC
  $("#tools-ldc").innerHTML = kvTable([
    ["损失事件笔数", `${a.ldc.total_events} 笔`],
    ["损失总额", fmtMoney(a.ldc.total_loss)],
    ["净损失总额", fmtMoney(a.ldc.total_net_loss)],
    ["最大单笔损失", fmtMoney(a.ldc.max_single_loss)],
    ["99.9% 分位严重度", fmtMoney(a.ldc.p999_loss)],
  ]);
  // RCSA
  $("#tools-rcsa").innerHTML = kvTable([
    ["评估记录数", `${a.rcsa.n_records} 条`],
    ["评估单元数", `${a.rcsa.n_units} 个`],
    ["高风险单元数", `${a.rcsa.n_high_risk_units} 个`],
    ["平均残余风险等级", a.rcsa.avg_residual],
  ]);
  // KRI
  const sc = a.kri.status_counts || {};
  $("#tools-kri").innerHTML = kvTable([
    ["指标总数", `${a.kri.n_kris} 条`],
    ["正常 / 预警 / 超限", `${sc["正常"] ?? 0} / ${sc["预警"] ?? 0} / ${sc["超限"] ?? 0}`],
    ["违规指标数", `${a.kri.n_breached} 条`],
  ]);
  // 情景分析
  $("#tools-scenario").innerHTML = kvTable([
    ["情景数量", `${a.scenario.n_scenarios} 条`],
    ["组合预期损失 EL", fmtMoney(a.scenario.total_expected_loss)],
    ["组合在险价值 VaR", fmtMoney(a.scenario.total_var)],
    ["组合非预期损失 UL", fmtMoney(a.scenario.total_unexpected_loss)],
  ]);
}

/* ---------- 监管资本 ---------- */
function renderCapital() {
  const a = state.analyzeSummary;
  if (!a) return;
  $("#capital-bia").innerHTML = kvTable([
    ["计量系数 α", fmtPct(a.bia.alpha)],
    ["正毛收入均值", fmtMoney(a.bia.avg_positive_income)],
    ["操作风险资本 K_BIA", fmtMoney(a.bia.capital)],
  ]);
  $("#capital-tsa").innerHTML = kvTable([
    ["业务指标 BI", fmtMoney(a.tsa.bi)],
    ["BIC（业务指标组成部分）", fmtMoney(a.tsa.bic)],
    ["BIC 分档", a.tsa.bic_bucket],
    ["损失组成部分 LC", fmtMoney(a.tsa.lc)],
    ["内部损失乘数 ILM", Number(a.tsa.ilm).toFixed(4)],
    ["操作风险资本 ORC", fmtMoney(a.tsa.orc)],
  ]);
  if (state.charts.capital_comparison) $("#chart-capital").src = state.charts.capital_comparison + "?t=" + Date.now();
}

/* ---------- 实验扩展 ---------- */
function renderExperimental() {
  const a = state.analyzeSummary;
  if (!a) return;
  const lg = a.logistic || {};
  const top = (lg.top_features || [])
    .map((f) => `<tr><td>${f.name}</td><td>${Number(f.weight).toFixed(4)}</td></tr>`)
    .join("");
  $("#exp-logistic").innerHTML =
    kvTable([
      ["训练集准确率", fmtPct(lg.accuracy)],
      ["重大损失判定阈值", fmtMoney(lg.threshold)],
    ]) +
    `<p class="small text-muted mt-2 mb-1">严重度关联权重 Top（正=更易重大损失）：</p>
     <table class="table table-sm table-striped small mb-0"><thead><tr><th>特征</th><th>权重</th></tr></thead><tbody>${top}</tbody></table>`;
  $("#exp-anomaly").innerHTML = kvTable([
    ["检测方法", (a.anomaly && a.anomaly.method) || "—"],
    ["异常下界 / 上界", a.anomaly ? `${fmtMoney(a.anomaly.lower)} / ${fmtMoney(a.anomaly.upper)}` : "—"],
    ["异常损失事件数", a.anomaly ? `${a.anomaly.n_anomalies} 条` : "—"],
  ]);
}

/* ---------- 计算过程 trace ---------- */
function renderTrace(steps) {
  const wrap = $("#trace-steps");
  wrap.innerHTML = (steps || [])
    .map((s) => {
      const id = `acc-${s.step}`;
      const rows = (s.rows || [])
        .map(([k, v]) => `<tr><th class="w-50">${k}</th><td>${v ?? "—"}</td></tr>`)
        .join("");
      const tables = (s.tables || [])
        .map((t) => `<p class="small fw-bold mt-3 mb-1">${t.caption}</p>${dataTable(t)}`)
        .join("");
      return `<div class="accordion-item">
        <h2 class="accordion-header">
          <button class="accordion-button ${s.step === 1 ? "" : "collapsed"}" data-bs-toggle="collapse" data-bs-target="#${id}">
            <span class="badge bg-secondary me-2">Step ${s.step}</span>${s.title}
          </button>
        </h2>
        <div id="${id}" class="accordion-collapse collapse ${s.step === 1 ? "show" : ""}" data-bs-parent="#trace-steps">
          <div class="accordion-body">
            <table class="table table-sm table-bordered mb-2"><tbody>${rows}</tbody></table>
            ${tables}
          </div>
        </div>
      </div>`;
    })
    .join("");
}

/* ---------- 分析报告 ---------- */
function renderReport(sections) {
  const wrap = $("#report-sections");
  wrap.innerHTML = (sections || [])
    .map((sec) => {
      const rows = (sec.rows || [])
        .map(([k, v]) => `<tr><th class="w-50">${k}</th><td>${v ?? "—"}</td></tr>`)
        .join("");
      const tables = (sec.tables || [])
        .map((t) => `<p class="small fw-bold mt-2 mb-1">${t.caption}</p>${dataTable(t)}`)
        .join("");
      return `<div class="card mb-3">
        <div class="card-header fw-bold">${sec.title}</div>
        <div class="card-body">
          ${rows ? `<table class="table table-sm table-bordered mb-2"><tbody>${rows}</tbody></table>` : ""}
          ${tables}
        </div>
      </div>`;
    })
    .join("");
}

/* ---------- 大模型智能分析 ---------- */
function escapeHtml(s) {
  return String(s)
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;");
}
function mdInline(s) {
  return s.replace(/\*\*(.+?)\*\*/g, "<strong>$1</strong>");
}
function markdownToHtml(md) {
  if (!md) return "";
  const out = [];
  let list = null;
  for (const raw of String(md).split("\n")) {
    const line = escapeHtml(raw);
    let m;
    if ((m = line.match(/^######\s+(.*)$/))) { out.push(`<h6>${mdInline(m[1])}</h6>`); list = null; continue; }
    if ((m = line.match(/^#####\s+(.*)$/))) { out.push(`<h5>${mdInline(m[1])}</h5>`); list = null; continue; }
    if ((m = line.match(/^####\s+(.*)$/))) { out.push(`<h4>${mdInline(m[1])}</h4>`); list = null; continue; }
    if ((m = line.match(/^###\s+(.*)$/))) { out.push(`<h3>${mdInline(m[1])}</h3>`); list = null; continue; }
    if ((m = line.match(/^##\s+(.*)$/))) { out.push(`<h2>${mdInline(m[1])}</h2>`); list = null; continue; }
    if ((m = line.match(/^#\s+(.*)$/))) { out.push(`<h1>${mdInline(m[1])}</h1>`); list = null; continue; }
    if ((m = line.match(/^\s*[-*]\s+(.*)$/))) {
      if (!list) { list = []; out.push(list); }
      list.push(`<li>${mdInline(m[1])}</li>`);
      continue;
    }
    list = null;
    out.push(line ? `<p>${mdInline(line)}</p>` : "");
  }
  return out.map((seg) => (Array.isArray(seg) ? `<ul>${seg.join("")}</ul>` : seg)).join("");
}
async function loadLlmAnalysis() {
  try {
    showAlert("info", "正在生成大模型智能分析…");
    const data = await api("/api/report/llm-analysis");
    $("#llm-meta").innerHTML =
      data.source === "llm"
        ? `来源：大模型 <code>${data.model || "—"}</code> · ${data.word_count} 字`
        : "来源：内置规则建议（未配置大模型，仅供参考）";
    $("#llm-result").innerHTML = markdownToHtml(data.analysis);
    $("#llm-result").classList.remove("text-muted");
    showAlert("success", "智能分析生成完成。");
  } catch (e) {
    showAlert("danger", "智能分析失败：" + e.message);
  }
}

/* ---------- 事件绑定 ---------- */
function readParams() {
  const num = (id) => Number($(id).value);
  return {
    n_events: num("#p-n-events"),
    n_units: num("#p-n-units"),
    n_kris: num("#p-n-kris"),
    n_scenarios: num("#p-n-scenarios"),
    seed: num("#p-seed"),
    confidence_level: num("#p-confidence"),
    n_simulations: num("#p-n-sim"),
  };
}

$("#btn-simulate").addEventListener("click", async () => {
  try {
    showAlert("info", "正在生成模拟数据…");
    const params = readParams();
    const data = await api("/api/simulate", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify(params),
    });
    state.simulated = true;
    state.simulateSummary = data.summary;
    state.analyzed = false;
    $("#btn-analyze").disabled = false;
    renderOverview();
    showAlert("success", "模拟数据生成完成，请点击「运行分析」。");
  } catch (e) {
    showAlert("danger", "生成失败：" + e.message);
  }
});

$("#btn-analyze").addEventListener("click", async () => {
  try {
    showAlert("info", "正在运行计量分析…");
    const data = await api("/api/analyze", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        confidence_level: readParams().confidence_level,
        n_simulations: readParams().n_simulations,
      }),
    });
    state.analyzed = true;
    state.analyzeSummary = data.summary;
    state.reportSections = data.report_sections || [];
    state.charts = data.charts || {};
    $("#btn-llm").disabled = false;
    renderOverview();
    renderTools();
    renderCapital();
    renderExperimental();
    renderReport(state.reportSections);
    const trace = await api("/api/debug/trace");
    renderTrace(trace.steps);
    showAlert("success", `分析完成（耗时 ${data.elapsed_seconds} 秒）。`);
  } catch (e) {
    showAlert("danger", "分析失败：" + e.message);
  }
});

$("#btn-llm").addEventListener("click", loadLlmAnalysis);

$("#btn-reset").addEventListener("click", () => {
  state.simulated = false;
  state.analyzed = false;
  state.simulateSummary = null;
  state.analyzeSummary = null;
  state.reportSections = [];
  state.charts = {};
  $("#btn-analyze").disabled = true;
  $("#btn-llm").disabled = true;
  ["#overview-cards", "#tools-ldc", "#tools-rcsa", "#tools-kri", "#tools-scenario",
   "#capital-bia", "#capital-tsa", "#exp-logistic", "#exp-anomaly", "#trace-steps", "#report-sections"]
    .forEach((sel) => { $(sel).innerHTML = ""; });
  $("#llm-meta").innerHTML = "";
  $("#llm-result").innerHTML = "分析完成后点击「生成智能分析」获取大模型解读（未配置大模型时回退规则建议）。";
  $("#llm-result").classList.add("text-muted");
  ["#chart-capital-overview", "#chart-loss-overview", "#chart-capital"].forEach((sel) => { $(sel).removeAttribute("src"); });
  showAlert("secondary", "已重置。");
});

/* 初始加载：尝试读取会话状态 */
(async function init() {
  try {
    const info = await api("/api/session");
    if (info.has_data) {
      state.simulated = true;
      state.simulateSummary = info.summary;
      $("#btn-analyze").disabled = false;
      renderOverview();
      if (info.analyzed) showAlert("info", "检测到已有会话，可点击「运行分析」重新分析。");
    }
  } catch (e) {
    /* 无会话时静默 */
  }
})();
